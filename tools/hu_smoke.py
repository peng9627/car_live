"""停车调试用的有线 CarLife 接收器。仅连接明确指定且已授权的 Android 设备。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
import contextlib
import os
from pathlib import Path
import shutil
import socket
import struct
import subprocess
import time


def varint(value):
    output = bytearray()
    while value >= 128:
        output.append(value & 127 | 128)
        value >>= 7
    output.append(value)
    return bytes(output)


def fields(*values):
    return b"".join(varint(index << 3) + varint(value)
                    for index, value in enumerate(values, start=1))


def send(channel, message, payload=b""):
    channel.sendall(struct.pack(">HHI", len(payload), 0, message) + payload)


def read_exact(channel, size):
    if not 0 <= size <= 4194304:
        raise ValueError("报文长度无效")
    data = bytearray()
    while len(data) < size:
        try:
            block = channel.recv(size - len(data))
        except socket.timeout as error:
            raise TimeoutError("等待手机数据超时") from error
        if not block:
            raise EOFError("手机已断开")
        data.extend(block)
    return bytes(data)


def wait_reply(channel, expected, expected_body):
    for _ in range(20):
        size, _, message = struct.unpack(">HHI", read_exact(channel, 8))
        body = read_exact(channel, size)
        if message == expected:
            if body != expected_body:
                raise ValueError(f"协商应答不匹配 {message:#x}")
            return
    raise RuntimeError("未收到预期的协商应答")


def check_pcm(media):
    total = 0
    initialized = False
    while True:
        size, _, message = struct.unpack(">III", read_exact(media, 12))
        payload = read_exact(media, size)
        if message == 0x30001:
            if initialized or payload != fields(48000, 2, 16):
                raise ValueError("音频格式不符或重复初始化")
            initialized = True
        elif message == 0x30006:
            if not initialized or not size or size % 4:
                raise ValueError("PCM 未初始化或未按双声道对齐")
            total += size
        elif message == 0x30002:
            if total == 0:
                raise ValueError("仅收到音频控制消息")
            return total


def capture(video, seconds, on_first_frame=None):
    frames = bytearray()
    end = time.monotonic() + seconds
    count = 0
    while time.monotonic() < end or not count:
        size, _, message = struct.unpack(">III", read_exact(video, 12))
        frame = read_exact(video, size)
        if message == 0x20001 and frame:
            frames.extend(frame)
            count += 1
            if count == 1 and on_first_frame:
                on_first_frame()
                end = time.monotonic() + seconds
        if time.monotonic() > end + 10 and not count:
            raise TimeoutError("仅收到心跳，未收到视频")
        if len(frames) > 50000000:
            raise ValueError("视频过大")
    return frames, count


def inspect(data, width, height, destination):
    common = ["ffmpeg", "-v", "error", "-f", "h264", "-i", "pipe:0"]
    info = subprocess.run(["ffprobe", "-v", "error", "-f", "h264", "-i", "pipe:0",
                           "-show_entries", "stream=width,height", "-of", "csv=p=0"],
                          input=data, check=True, capture_output=True)
    if info.stdout.strip() != f"{width},{height}".encode():
        raise ValueError(f"解码尺寸不符 {info.stdout!r}")
    thumb = subprocess.run(common + ["-vf", "scale=64:36,format=gray", "-f", "rawvideo", "pipe:1"],
                           check=True, capture_output=True, input=data)
    if thumb.stderr:
        raise ValueError(thumb.stderr.decode(errors="replace")[:300])
    last = thumb.stdout[-64 * 36:]
    if len(last) != 64 * 36 or max(last) - min(last) < 30:
        raise ValueError("视频为空或近乎纯色")
    if destination:
        subprocess.run(common + ["-update", "1", "-n", str(destination)], input=data, check=True)
    return last


def run(args):
    sdk = Path(os.getenv("ANDROID_HOME", Path.home() / "Library/Android/sdk"))
    bridge = [shutil.which("adb") or str(sdk / "platform-tools/adb"), "-s", args.serial]
    with contextlib.ExitStack() as stack:
        lanes = []
        read_timeout = max(15.0, args.seconds + 10.0)
        for remote in [7240, 8240, 9240, 9241, 9242, 9340]:
            port = subprocess.check_output(bridge + ["forward", "tcp:0", f"tcp:{remote}"], text=True).strip()
            stack.callback(subprocess.run, bridge + ["forward", "--remove", f"tcp:{port}"], check=False)
            connection = socket.create_connection(("127.0.0.1", int(port)), 12)
            connection.settimeout(read_timeout)
            lanes.append(stack.enter_context(connection))
        command, video, media, _, _, control = lanes
        send(command, 0x18001, fields(1, 0))
        wait_reply(command, 0x10002, fields(1))
        send(command, 0x18003, bytes([10, 2]) + b"HU")
        mode = fields(args.width, args.height, 30)
        send(command, 0x18007, mode)
        wait_reply(command, 0x10008, mode)
        if args.pcm:
            worker = stack.enter_context(ThreadPoolExecutor(max_workers=1))
            stack.callback(media.close)
            first_pcm = worker.submit(check_pcm, media)
        send(command, 0x18009)
        print("六通道、版本协商、视频初始化通过", flush=True)
        # 控制与视频命令在不同 TCP 流上，必须收到首帧才能确认已经开始处理输入。
        home = (lambda: send(control, 0x68008, fields(1))) if args.drawer else None
        first, count = capture(video, args.seconds, home)
        send(command, 0x1800A)
        if args.pcm:
            initial_bytes = first_pcm.result(timeout=12)
            second_pcm = worker.submit(check_pcm, media)
        time.sleep(.2)
        send(command, 0x18009)
        send(command, 0x1800B)
        def touch():
            horizontal, vertical = args.tap or (args.width // 24, args.height // 2)
            if not (0 <= horizontal < args.width and 0 <= vertical < args.height):
                raise ValueError("点击位置超出车机画布")
            for action in (0, 1):
                send(control, 0x68001, fields(action, horizontal, vertical))
                time.sleep(.1)
        second, count_after = capture(video, args.seconds, touch if args.drawer or args.tap else None)
        send(command, 0x1800A)
        if args.pcm:
            resumed_bytes = second_pcm.result(timeout=12)
            print(f"媒体通道 48 kHz / 立体声 / 16 位，暂停前 {initial_bytes} 字节，恢复后 {resumed_bytes} 字节")
        if args.output:
            args.output.mkdir(parents=True, exist_ok=True)
        before = inspect(first, args.width, args.height, args.output / "before.png" if args.output else None)
        after = inspect(second, args.width, args.height, args.output / "after.png" if args.output else None)
        delta = sum(abs(one - two) for one, two in zip(before, after)) / len(before)
        print(f"实际 H.264 解码 {args.width}×{args.height}，暂停前 {count} 帧，恢复后 {count_after} 帧，灰度变化 {delta:.2f}")
        if args.drawer and delta < 3:
            raise RuntimeError("触控后画面未明显变化")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="adb devices 中的设备名")
    parser.add_argument("--width", type=int, default=1280)
    parser.add_argument("--height", type=int, default=720)
    parser.add_argument("--seconds", type=float, default=2)
    parser.add_argument("--output", type=Path, help="可选，将解码后的首尾画面写入新目录")
    parser.add_argument("--drawer", action="store_true", help="独立桌面下先返回主页，再模拟车机点击应用抽屉")
    parser.add_argument("--pcm", action="store_true", help="检查媒体通道的初始化、PCM 帧及暂停恢复，不保存音频")
    parser.add_argument("--tap", nargs=2, type=int, metavar=("X", "Y"), help="在指定车机像素坐标单击一次")
    run(parser.parse_args())
