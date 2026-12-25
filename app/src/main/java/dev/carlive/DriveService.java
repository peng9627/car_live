package dev.carlive;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Presentation;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbManager;
import android.media.AudioManager;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Toast;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

public final class DriveService extends Service implements CarSession.Host, VideoPipe.Sink {
    static final String CAPTURE = "capture", STOP = "dev.carlive.STOP";
    static final String ALLOW_INPUT = "allow_input";
    private static final String USB_STATE = "android.hardware.usb.action.USB_STATE";
    static DriveService current;
    static String lastResult = "";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CarSession session = new CarSession(this, Build.VERSION.SDK_INT);
    private final Controls controls = new Controls(this, main);
    private final AtomicLong sent = new AtomicLong();
    private static final int VIRTUAL_DISPLAY_FLAG_CAN_SHOW_WITH_INSECURE_KEYGUARD = 1 << 5;
    private static final int VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private volatile long lastFrameAt;
    private long disconnectedAt;
    private volatile VideoPipe pipe;
    private volatile Cable cable;
    private Surface preview;
    private Presentation presentation;
    private VirtualDisplay display;
    private MediaProjection projection;
    private ParcelFileDescriptor descriptor;
    private PowerManager.WakeLock wake;
    private UsbAudio audio;
    private int savedMusicVolume = -1;
    private boolean savedMusicMuted;
    private boolean musicMutedByService;
    private boolean stopping;
    private int touches;
    private volatile String state = "准备中", transport = "USB", audioState = "系统音频";
    private volatile int capturedWidth, capturedHeight;
    private int virtualWidth = 1280, virtualHeight = 720, virtualDensity;
    Catalog catalog;
    PanelConnection panels;
    Dashboard board;
    boolean mirror, allowInput;
    private boolean usbDetached;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            finish("投屏已停止");
            return START_NOT_STICKY;
        }
        if (stopping) return START_NOT_STICKY;
        if (current != null) {
            lastResult = "投屏已在运行";
            return START_NOT_STICKY;
        }
        Intent consent = intent.getParcelableExtra(CAPTURE);
        mirror = intent.getBooleanExtra(Catalog.MIRROR, false);
        allowInput = mirror && intent.getBooleanExtra(ALLOW_INPUT, false);
        boolean pcm = intent.getBooleanExtra(Catalog.PCM, false);
        lastResult = "";
        capturedWidth = 0;
        capturedHeight = 0;
        try {
            foreground(consent != null);
            current = this;
            catalog = Catalog.shared(this);
            if (consent != null) {
                projection = getSystemService(MediaProjectionManager.class)
                        .getMediaProjection(Activity.RESULT_OK, consent);
                if (projection == null) throw new SecurityException("缺少系统共享授权");
                projection.registerCallback(projectionCallback, main);
            }
            if (mirror && projection == null) throw new SecurityException("请先授权手机直投");
            if (!mirror) {
                panels = new PanelConnection(this, text -> main.post(() -> notice(text)));
                panels.connect();
            }
            if (!configure(1280, 720, 30)) throw new IOException("无法建立初始显示，请检查视频编码能力");
            if (pcm && projection != null) startAudio();
            acquireWakeLock();
            IntentFilter filter = new IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED);
            filter.addAction(USB_STATE);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(detached, filter, RECEIVER_NOT_EXPORTED);
            else registerReceiver(detached, filter);
            connectUsb();
            disconnectedAt = SystemClock.elapsedRealtime();
            main.post(pulse);
        } catch (IOException problem) {
            finish(problem.getMessage());
        } catch (RuntimeException denied) {
            finish("投屏未启动，请检查系统授权 · " + denied.getClass().getSimpleName());
        }
        return START_NOT_STICKY;
    }

    private void foreground(boolean capture) {
        String channel = "display";
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(channel, "有线投屏", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, DriveService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, channel)
                .setContentTitle(mirror ? "行屏 · 正在共享手机屏幕" : "行屏 · 独立桌面运行中")
                .setContentText("点按查看车机连接和预览").setSmallIcon(R.drawable.mark)
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "停止投屏", stop).build()).build();
        int types = Build.VERSION.SDK_INT >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0;
        if (capture) types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        startForeground(7, notification, types);
    }

    private void startAudio() {
        try {
            audio = new UsbAudio(this, projection, (data, timestamp) -> {
                if (session.active()) main.post(() -> {
                    if (audio != null && !stopping) session.audio(data, timestamp);
                });
            }, () -> main.post(() -> {
                if (!stopping && audio != null) audioUnavailable();
            }));
            muteLocalPlayback();
            audioState = musicMutedByService ? "USB PCM · 手机媒体静音" : "USB PCM · 本机媒体未静音";
        } catch (RuntimeException rejected) {
            audioUnavailable();
        }
    }

    private void audioUnavailable() {
        stopAudio();
        audioState = "USB 采集失败 · 使用系统音频";
        if (!mirror && projection != null) {
            projection.unregisterCallback(projectionCallback);
            projection.stop();
            projection = null;
            capturedWidth = 0;
            capturedHeight = 0;
            foreground(false);
        }
    }

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override public void onCapturedContentResize(int width, int height) {
            if (stopping) return;
            if (width <= 0 || height <= 0) {
                capturedWidth = 0;
                capturedHeight = 0;
                return;
            }
            capturedWidth = width;
            capturedHeight = height;
        }

        @Override public void onStop() {
            if (stopping) return;
            capturedWidth = 0;
            capturedHeight = 0;
            if (mirror) finish("系统已停止屏幕共享");
            else {
                stopAudio();
                projection = null;
                audioState = "采集已停止 · 使用系统音频";
            }
        }
    };

    private final BroadcastReceiver detached = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (USB_STATE.equals(intent.getAction())) {
                if (descriptor != null || !intent.hasExtra("connected")) return;
                usbDetached = !intent.getBooleanExtra("connected", false)
                        && !"ranchu".equals(Build.HARDWARE) && !"goldfish".equals(Build.HARDWARE);
                if (usbDetached) {
                    if (cable != null) cable.suspend();
                    state = "等待 USB 数据线";
                } else if (!session.active()) state = "等待车机连接";
                return;
            }
            if (descriptor != null && UsbManager.ACTION_USB_ACCESSORY_DETACHED.equals(intent.getAction())) {
                finish("USB 配件已拔出");
            }
        }
    };

    static UsbAccessory accessory(Context context) {
        UsbAccessory[] ports = context.getSystemService(UsbManager.class).getAccessoryList();
        if (ports != null) for (UsbAccessory port : ports) {
            if ("CarLife".equalsIgnoreCase(port.getModel()) && "Baidu".equalsIgnoreCase(port.getManufacturer())) return port;
        }
        return null;
    }

    void connectUsb() throws IOException {
        UsbAccessory port = accessory(this);
        if (descriptor != null || (cable != null && port == null)) return;
        if (port != null) {
            UsbManager manager = getSystemService(UsbManager.class);
            if (!manager.hasPermission(port)) throw new IOException("请在 USB 配件提示里选择行屏并授权");
            descriptor = manager.openAccessory(port);
            if (descriptor == null) throw new IOException("USB 配件正被其他应用占用");
            usbDetached = false;
        }
        if (cable != null) cable.close();
        session.reset();
        transport = descriptor != null ? "USB AOA" : "USB ADB";
        state = "等待车机连接";
        LinkEvents callbacks = new LinkEvents();
        cable = callbacks.attached = new Cable(callbacks);
        try {
            cable.start(descriptor == null ? null : descriptor.getFileDescriptor());
        } catch (IOException | RuntimeException failed) {
            try { cable.close(); } catch (RuntimeException ignored) { }
            cable = null;
            if (descriptor != null) {
                try { descriptor.close(); } catch (IOException ignored) { }
                descriptor = null;
            }
            throw failed;
        }
    }

    private final class LinkEvents implements Cable.Listener {
        private Cable attached;

        @Override public void opened(int channel) {
            Cable owner = attached;
            main.post(() -> {
                if (owner != cable || stopping || usbDetached) return;
                if (channel == Wire.CMD) state = "已接通 · 等待协议版本";
                if (channel == Wire.VIDEO) syncFrame();
                if (channel == Wire.MEDIA) session.stopAudio();
            });
        }

        @Override public void receive(Wire.Packet packet, int generation) {
            Cable owner = attached;
            if (owner == null || (packet.channel() != Wire.CMD && packet.channel() != Wire.TOUCH)) return;
            main.post(() -> {
                if (owner != cable || !owner.current(generation) || stopping) return;
                if (usbDetached) {
                    owner.reset(generation, "请接入 USB 数据线");
                    return;
                }
                try { session.receive(packet); }
                catch (IOException invalid) { owner.reset(generation, invalid.getMessage()); }
            });
        }

        @Override public void disconnected(String reason) {
            Cable owner = attached;
            main.post(() -> {
                if (owner != cable || stopping) return;
                controls.reset();
                session.reset();
                disconnectedAt = SystemClock.elapsedRealtime();
                if (descriptor != null || mirror) finish(reason);
                else if (usbDetached) state = "等待 USB 数据线";
                else state = reason + " · 等待重连";
            });
        }
    }

    private final Runnable pulse = new Runnable() {
        @Override public void run() {
            if (stopping) return;
            long now = SystemClock.elapsedRealtime();
            session.tick(now);
            if (session.active()) {
                disconnectedAt = 0;
                if (cable.needSync() || now - lastFrameAt >= 750) syncFrame();
            } else if (disconnectedAt == 0) {
                disconnectedAt = now;
            } else if (now - disconnectedAt > 10 * 60 * 1000L) {
                finish("等待连接超时，已停止投屏");
                return;
            }
            if (wake != null && !wake.isHeld()) acquireWakeLock();
            if (panels != null && !panels.ready()) panels.connect();
            main.postDelayed(this, 1000);
        }
    };

    @SuppressLint("WrongConstant")
    @Override public boolean configure(int width, int height, int fps) {
        if (width <= 0 || height <= 0 || fps <= 0) return false;
        VideoPipe previous = pipe;
        if (previous != null && previous.width == width && previous.height == height && previous.fps == fps) return true;
        VideoPipe next = null;
        VirtualDisplay oldDisplay = display;
        VirtualDisplay created = null;
        Presentation nextPresentation = null;
        Dashboard nextBoard = null;
        boolean resized = false;
        boolean rebound = false;
        int oldWidth = virtualWidth, oldHeight = virtualHeight, oldDensity = virtualDensity;
        try {
            next = new VideoPipe(width, height, fps, this);
            int density = mirror ? getResources().getDisplayMetrics().densityDpi : Math.max(120, height / 4);
            if (oldDisplay == null) {
                if (mirror) {
                    if (projection == null) throw new IllegalStateException("缺少系统共享授权");
                    created = projection.createVirtualDisplay("行屏 · 直投", width, height, density,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, main);
                } else {
                    int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                            | VIRTUAL_DISPLAY_FLAG_CAN_SHOW_WITH_INSECURE_KEYGUARD
                            | VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED;
                    try {
                        created = getSystemService(DisplayManager.class).createVirtualDisplay("行屏 · 桌面",
                                width, height, density, next.surface, flags);
                    } catch (SecurityException | IllegalArgumentException rejected) {
                        android.util.Log.w("CarLive", "虚拟屏锁屏标记被系统拒绝，回退基础标记", rejected);
                        created = getSystemService(DisplayManager.class).createVirtualDisplay("行屏 · 桌面",
                                width, height, density, next.surface,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION);
                    }
                }
                if (created == null) throw new IllegalStateException("虚拟屏不可用");
                if (!mirror) {
                    nextPresentation = new Presentation(this, created.getDisplay(),
                            android.R.style.Theme_Material_NoActionBar_Fullscreen);
                    Window window = nextPresentation.getWindow();
                    if (window != null) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    }
                    nextBoard = new Dashboard(nextPresentation.getContext(), catalog, panels, this::mediaKey);
                    nextPresentation.setContentView(nextBoard);
                    nextPresentation.show();
                }
            } else {
                oldDisplay.resize(width, height, density);
                resized = true;
                oldDisplay.setSurface(next.surface);
                rebound = true;
            }
            if (!mirror) next.preview(preview);
            display = oldDisplay != null ? oldDisplay : created;
            presentation = nextPresentation != null ? nextPresentation : presentation;
            board = nextBoard != null ? nextBoard : board;
            virtualWidth = width;
            virtualHeight = height;
            virtualDensity = density;
            pipe = next;
            if (previous != null) {
                try { previous.close(); } catch (RuntimeException ignored) { }
            }
            controls.reset();
            return true;
        } catch (IOException | RuntimeException unavailable) {
            boolean restored = false;
            if (oldDisplay != null && resized && oldWidth > 0 && oldHeight > 0) {
                try {
                    oldDisplay.resize(oldWidth, oldHeight, oldDensity > 0 ? oldDensity
                            : Math.max(120, oldHeight / 4));
                    restored = true;
                } catch (RuntimeException rollbackFailed) {
                    android.util.Log.w("CarLive", "显示回滚失败", rollbackFailed);
                }
            }
            if (oldDisplay != null && previous != null && (restored || rebound)) {
                try {
                    oldDisplay.setSurface(previous.surface);
                } catch (RuntimeException rollbackFailed) {
                    android.util.Log.w("CarLive", "显示输出回滚失败", rollbackFailed);
                }
            }
            if (nextPresentation != null) {
                try { nextPresentation.dismiss(); } catch (RuntimeException ignored) { }
            }
            if (created != null) {
                try { created.release(); } catch (RuntimeException ignored) { }
            }
            if (next != null) next.close();
            android.util.Log.w("CarLive", "无法建立视频输出 " + width + "×" + height, unavailable);
            return false;
        }
    }

    int width() { return pipe == null ? virtualWidth : pipe.width; }
    int height() { return pipe == null ? virtualHeight : pipe.height; }
    String state() { return state; }
    String details() {
        String channels = descriptor != null ? "配件通道" : cable == null ? "" : cable.channels();
        Cable link = cable;
        String metrics = link == null ? "" : "  ·  队列 " + link.queued() + "  ·  丢帧 " + link.droppedVideo()
                + "  ·  发送错误 " + link.sendFailures();
        String capture = mirror && capturedWidth > 0 ? "  ·  手机采集 " + capturedWidth + "×" + capturedHeight : "";
        return transport + "  ·  " + width() + " × " + height() + "  ·  " + audioState + capture
                + "\n" + channels + session.version() + "  ·  已排队 " + sent.get() + " 帧  ·  触控 " + touches + metrics;
    }

    void preview(Surface target) {
        preview = target;
        if (pipe != null && !mirror) {
            pipe.preview(target);
            if (target != null && board != null) board.invalidate();
        }
    }

    @Override public void write(Wire.Packet packet) {
        Cable link = cable;
        if (link != null && link.send(packet) && packet.id() == 0x20001) sent.incrementAndGet();
    }

    @Override public void status(String message) { state = message; }
    @Override public void syncFrame() {
        if (pipe != null) pipe.sync();
        // 部分编码器静止几秒后停止补帧，单独请求关键帧不能触发新的输入。
        if (board != null) board.invalidate();
    }

    @Override public void frame(VideoPipe source, byte[] data, long timeUs) {
        if (source == pipe && session.active()) {
            lastFrameAt = SystemClock.elapsedRealtime();
            session.video(data, (int) (timeUs / 1000L));
        }
    }

    @Override public void error(VideoPipe source, String reason) {
        main.post(() -> { if (source == pipe) finish(reason); });
    }

    @Override public void touch(int action, int firstX, int firstY, int secondX, int secondY) {
        if ((action & 255) == 0 || (action & 255) >= 10) touches++;
        controls.fromCar(action, firstX, firstY, secondX, secondY);
    }

    void route(MotionEvent event) {
        if (stopping) return;
        if (board != null && board.getWidth() > 0) {
            board.dispatchTouchEvent(event);
        } else if (allowInput && session.active() && MirrorGestures.connected != null) {
            Point phone = new Point();
            if (capturedWidth > 0 && capturedHeight > 0) {
                phone.set(capturedWidth, capturedHeight);
            } else {
                getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(phone);
            }
            MirrorGestures.connected.gesture(event, Geometry.mirror(event.getX(), event.getY(),
                    width(), height(), phone.x, phone.y));
        }
    }

    @Override public void button(int code) {
        boolean alternate = catalog.enabled(Catalog.ALT_KEYS);
        switch (code) {
            case 1, 30 -> { if (board != null) board.home(); }
            case 14 -> {
                if (alternate) mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
                else if (board != null) board.back();
                else if (allowInput && MirrorGestures.connected != null
                        && !getSystemService(KeyguardManager.class).isKeyguardLocked()) MirrorGestures.connected.performGlobalAction(
                        android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
            }
            case 9, 11 -> { if (board != null) board.shortcut(code == 11 ? 0 : 1); }
            case 15, 88, 223 -> mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
            case 16, 87, 222 -> mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
            case 31, 126 -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
            case 32, 127 -> mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
            case 79, 85 -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
            default -> { }
        }
    }

    void mediaKey(int code) {
        AudioManager manager = getSystemService(AudioManager.class);
        manager.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        manager.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
    }

    void notice(String text) {
        if (stopping) return;
        if (board != null) board.notice(text);
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private void stopAudio() {
        session.stopAudio();
        if (audio != null) audio.close();
        audio = null;
        restoreLocalPlayback();
    }

    private void acquireWakeLock() {
        if (wake == null) {
            wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "CarLive:Display");
            wake.setReferenceCounted(false);
        }
        if (!wake.isHeld()) wake.acquire();
    }

    private void muteLocalPlayback() {
        if (musicMutedByService) return;
        AudioManager manager = getSystemService(AudioManager.class);
        if (manager == null) return;
        savedMusicVolume = manager.getStreamVolume(AudioManager.STREAM_MUSIC);
        savedMusicMuted = manager.isStreamMute(AudioManager.STREAM_MUSIC);
        if (savedMusicMuted || savedMusicVolume <= 0) return;
        try {
            manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
            if (manager.getStreamVolume(AudioManager.STREAM_MUSIC) > 0) {
                manager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
            }
            musicMutedByService = manager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0;
        } catch (RuntimeException rejected) {
            android.util.Log.w("CarLive", "手机媒体静音失败", rejected);
            savedMusicVolume = -1;
        }
    }

    private void restoreLocalPlayback() {
        if (!musicMutedByService) {
            savedMusicVolume = -1;
            return;
        }
        AudioManager manager = getSystemService(AudioManager.class);
        try {
            if (manager != null) {
                if (!savedMusicMuted) {
                    manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
                    if (savedMusicVolume >= 0) manager.setStreamVolume(AudioManager.STREAM_MUSIC,
                            savedMusicVolume, 0);
                }
            }
        } catch (RuntimeException rejected) {
            android.util.Log.w("CarLive", "恢复手机媒体音量失败", rejected);
        } finally {
            musicMutedByService = false;
            savedMusicVolume = -1;
            savedMusicMuted = false;
        }
    }

    void finish(String result) {
        if (stopping) return;
        lastResult = result == null ? "连接已结束" : result;
        stopping = true;
        capturedWidth = 0;
        capturedHeight = 0;
        stopSelf();
    }

    @Override public void onDestroy() {
        stopping = true;
        capturedWidth = 0;
        capturedHeight = 0;
        current = null;
        main.removeCallbacksAndMessages(null);
        try { unregisterReceiver(detached); } catch (IllegalArgumentException ignored) { }
        stopAudio();
        session.reset();
        if (cable != null) cable.close();
        cable = null;
        if (descriptor != null) {
            try { descriptor.close(); } catch (IOException ignored) { }
        }
        if (presentation != null) presentation.dismiss();
        if (panels != null) panels.close();
        if (display != null) display.release();
        if (pipe != null) pipe.close();
        pipe = null;
        if (projection != null) {
            projection.unregisterCallback(projectionCallback);
            projection.stop();
        }
        if (wake != null && wake.isHeld()) wake.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
