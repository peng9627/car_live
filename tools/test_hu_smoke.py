import socket
import struct
import unittest
from concurrent.futures import ThreadPoolExecutor
from types import SimpleNamespace
from unittest.mock import Mock, patch

if __package__:
    from . import hu_smoke as smoke
else:
    import hu_smoke as smoke


class SmokeTest(unittest.TestCase):
    def taps(self, width, height, drawer, tap=None):
        args = SimpleNamespace(width=width, height=height, drawer=drawer, tap=tap)
        with patch.object(smoke, "send") as send, patch.object(smoke.time, "sleep"):
            smoke.touch(None, args)
        return [call.args[2] for call in send.call_args_list]

    def test_handle_then_apps_across_sizes(self):
        for width, height, handle, button in [(800, 480, 13, 54), (1280, 720, 20, 82),
                                              (1920, 720, 20, 82)]:
            self.assertEqual(self.taps(width, height, True),
                             [smoke.fields(action, x, height // 2)
                              for x in (handle, button) for action in (0, 1)])

    def test_manual_tap_has_no_implicit_gesture(self):
        self.assertEqual(self.taps(1280, 720, False, [317, 40]),
                         [smoke.fields(action, 317, 40) for action in (0, 1)])

    def test_panel_and_notification_are_not_the_drawer(self):
        before = bytes(195 if i % 64 >= 44 and i >= 64 * 24 else 20 for i in range(64 * 36))
        after = bytearray(255 if i % 64 < 16 or i >= 64 * 27 else v for i, v in enumerate(before))
        with self.assertRaises(RuntimeError):
            smoke.check_drawer(before, after)

    def test_home_to_drawer_must_have_the_correct_direction(self):
        before = bytes(195 if i % 64 >= 44 and i >= 64 * 24 else 20 for i in range(64 * 36))
        after = bytearray([20]) * len(before)
        after[2 * 64 + 31] = 85
        smoke.check_drawer(before, after)
        with self.assertRaises(RuntimeError):
            smoke.check_drawer(after, before)
        after[2 * 64 + 31] = 20
        with self.assertRaises(RuntimeError):
            smoke.check_drawer(before, after)

    def test_pause_rejects_continuous_stream(self):
        with patch.object(smoke.select, "select", return_value=([1], [], [])), \
                patch.object(smoke.time, "monotonic", side_effect=[0, 4]):
            with self.assertRaises(RuntimeError):
                smoke.wait_paused(None)

    def test_resume_waits_for_decoder_headers(self):
        reader, writer = socket.socketpair()
        with reader, writer:
            reader.settimeout(1)
            key = b"\x00\x00\x00\x01\x67"
            for frame in (b"\x00\x00\x01\x41", key):
                writer.sendall(struct.pack(">III", len(frame), 0, 0x20001) + frame)
            ready = Mock()
            self.assertEqual(smoke.capture(reader, 0, ready), (key, 1))
            ready.assert_called_once_with()

    def test_failure_stops_pcm_reader(self):
        reader, writer = socket.socketpair()
        with reader, writer, ThreadPoolExecutor(max_workers=1) as worker:
            reader.settimeout(2)
            task = worker.submit(smoke.check_pcm, reader)
            smoke.interrupt_pcm(reader)
            with self.assertRaises(EOFError):
                task.result(timeout=1)


if __name__ == "__main__":
    unittest.main()
