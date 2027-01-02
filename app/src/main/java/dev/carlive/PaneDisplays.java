package dev.carlive;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;

/** 两块应用副屏及桌面。Binder 线程和电源回调均通过本对象同步。 */
final class PaneDisplays {
    static final int PANEL_COUNT = 2;
    static final int DESKTOP_SLOT = PANEL_COUNT;
    private static final int WINDOWING_MODE_FULLSCREEN = 1;
    private static final int IME_POLICY_LOCAL = 0;
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final int TOUCH = 1 << 6, ROTATES = 1 << 7, TRUSTED = 1 << 10,
            GROUP = 1 << 11, UNLOCKED = 1 << 12, FOCUS = 1 << 14;
    private static final int[] FLAG_OPTIONS = {
            TOUCH | ROTATES | TRUSTED | GROUP | UNLOCKED | FOCUS,
            TOUCH | ROTATES | TRUSTED | GROUP | UNLOCKED,
            TOUCH | ROTATES | TRUSTED | GROUP, TOUCH | ROTATES | TRUSTED,
            TOUCH | ROTATES, TOUCH, 0
    };

    private final VirtualDisplay[] displays = new VirtualDisplay[PANEL_COUNT + 1];
    private final Context context;
    private final PanePower power;
    private DisplayManager displayManager;
    private Handler handler;
    private DisplayManager.DisplayListener listener;
    private String message;

    PaneDisplays(Context context) {
        this.context = context;
        power = new PanePower(context, displays.length);
    }

    synchronized String status(String fallback) {
        return message == null ? fallback : message;
    }

    private DisplayManager manager() throws ReflectiveOperationException {
        if (displayManager != null) return displayManager;
        try {
            Context shell = context.createPackageContext(SHELL_PACKAGE, 0);
            displayManager = shell.getSystemService(DisplayManager.class);
            if (displayManager != null) return displayManager;
        } catch (PackageManager.NameNotFoundException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "获取 shell 显示服务失败: " + unavailable.getClass().getSimpleName());
        }
        // 部分系统无法创建 shell 包的上下文，沿用旧版的显示服务构造方式。
        Context shell = new ContextWrapper(context) {
            @Override public String getPackageName() { return SHELL_PACKAGE; }
            @Override public String getOpPackageName() { return getPackageName(); }
        };
        displayManager = DisplayManager.class.getConstructor(Context.class).newInstance(shell);
        return displayManager;
    }

    private Handler handler() {
        if (handler == null) {
            Looper looper = Looper.getMainLooper();
            if (looper == null) throw new IllegalStateException("缺少主线程 Looper");
            handler = new Handler(looper);
        }
        return handler;
    }

    private final Runnable powerGuard = new Runnable() {
        @Override public void run() {
            synchronized (PaneDisplays.this) {
                // 旧回调若已出队并等待此锁，重连时可能已排入新回调。只保留一轮定时检查。
                handler().removeCallbacks(this);
                if (ensureDisplayLocks()) handler().postDelayed(this, 1000L);
            }
        }
    };

    // 保留虚拟屏以便恢复上次任务，Surface 解绑后不应继续唤醒它。
    static boolean attached(VirtualDisplay display) {
        return display != null && display.getSurface() != null;
    }

    private void watchDisplayPower() {
        if (listener == null) {
            try {
                DisplayManager.DisplayListener observer = new DisplayManager.DisplayListener() {
                    @Override public void onDisplayAdded(int id) { }
                    @Override public void onDisplayRemoved(int id) {
                        synchronized (PaneDisplays.this) {
                            if (listener != this) return;
                            for (int slot = 0; slot < displays.length; slot++) {
                                VirtualDisplay screen = displays[slot];
                                if (screen != null && screen.getDisplay().getDisplayId() == id
                                        && !screen.getDisplay().isValid()) release(slot);
                            }
                        }
                    }
                    @Override public void onDisplayChanged(int id) {
                        synchronized (PaneDisplays.this) {
                            if (listener != this) return;
                            for (int slot = 0; slot < displays.length; slot++) {
                                if (current(slot, id)) {
                                    power.apply(slot, displays[slot].getDisplay());
                                    message = power.status(displays);
                                }
                            }
                        }
                    }
                };
                manager().registerDisplayListener(observer, handler());
                listener = observer;
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                android.util.Log.d("CarLive", "副屏电源监听不可用: "
                        + unavailable.getClass().getSimpleName());
            }
        }
        handler().removeCallbacks(powerGuard);
        handler().postDelayed(powerGuard, 1000L);
        ensureDisplayLocks();
    }

    private boolean ensureDisplayLocks() {
        boolean active = false;
        for (int slot = 0; slot < displays.length; slot++) {
            if (attached(displays[slot])) {
                active = true;
                power.ensureAwake(slot, displays[slot].getDisplay().getDisplayId());
            }
        }
        return active;
    }

    synchronized int displayId(int slot) {
        return attached(displays[slot]) ? displays[slot].getDisplay().getDisplayId() : Display.INVALID_DISPLAY;
    }

    synchronized boolean current(int slot, int display) {
        return display > Display.DEFAULT_DISPLAY && displayId(slot) == display;
    }

    synchronized int measure(int slot, Point size) {
        int id = displayId(slot);
        if (id > Display.DEFAULT_DISPLAY) displays[slot].getDisplay().getRealSize(size);
        return id;
    }

    // 第三方应用副屏声明 PRESENTATION 可能引起重复窗口。独立桌面使用 Presentation，必须保留。
    static int baseFlags(int slot) {
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
        if (slot == DESKTOP_SLOT) flags |= DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
        return flags;
    }

    synchronized int attach(int slot, Surface surface, int width, int height, int dpi) {
        try {
            if (width < 120 || height < 120 || width > 4096 || height > 2160 || dpi < 100 || dpi > 480) return -1;
            VirtualDisplay existing = displays[slot];
            if (existing != null && !existing.getDisplay().isValid()) {
                release(slot);
                existing = null;
            }
            if (existing != null) {
                existing.resize(width, height, dpi);
                existing.setSurface(surface);
                return configure(slot, existing.getDisplay(), false);
            }
            DisplayManager manager = manager();
            String name = slot == DESKTOP_SLOT ? "CarLive-desktop" : "CarLive-" + slot;
            // 厂商系统可能拒绝个别显示标志。逐级减少附加项，保留基本的独立画面。
            for (int extra : FLAG_OPTIONS) {
                try {
                    VirtualDisplay created = manager.createVirtualDisplay(name,
                            width, height, dpi, surface, baseFlags(slot) | extra);
                    if (created == null) continue;
                    displays[slot] = created;
                    return configure(slot, created.getDisplay(), true);
                } catch (RuntimeException refused) {
                    if (displays[slot] != null) release(slot);
                    message = "创建副屏被系统拒绝 · " + refused.getClass().getSimpleName();
                }
            }
        } catch (ReflectiveOperationException | RuntimeException failed) {
            message = "副屏创建失败 · " + failed.getClass().getSimpleName();
            android.util.Log.w("CarLive", "副屏创建失败", failed);
        }
        return Display.INVALID_DISPLAY;
    }

    private int configure(int slot, Display display, boolean created) {
        int id = display.getDisplayId();
        if (id <= Display.DEFAULT_DISPLAY) throw new IllegalStateException("系统未分配副屏");
        power.apply(slot, display);
        applyWindowPolicies(id, created);
        watchDisplayPower();
        message = power.status(displays);
        return id;
    }

    // 启用全屏和本地输入法没有面向普通应用的等价接口。各策略独立失败时保留系统默认值。
    @SuppressLint("PrivateApi")
    private static void applyWindowPolicies(int display, boolean created) {
        try {
            Object windows = Class.forName("android.view.WindowManagerGlobal")
                    .getMethod("getWindowManagerService").invoke(null);
            Class<?> type = Class.forName("android.view.IWindowManager");
            try {
                type.getMethod("setWindowingMode", int.class, int.class)
                        .invoke(windows, display, WINDOWING_MODE_FULLSCREEN);
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                android.util.Log.d("CarLive", "副屏全屏窗口策略不可用: " + unavailable.getClass().getSimpleName());
            }
            if (created) {
                type.getMethod("setDisplayImePolicy", int.class, int.class)
                        .invoke(windows, display, IME_POLICY_LOCAL);
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "副屏窗口策略不可用: " + unavailable.getClass().getSimpleName());
        }
    }

    synchronized void detach(int slot) {
        if (!attached(displays[slot])) return;
        try {
            displays[slot].setSurface(null);
            power.releaseDisplayLock(slot);
            message = power.status(displays);
        } catch (RuntimeException removed) {
            release(slot);
        }
    }

    synchronized void release(int slot) {
        power.reset(slot);
        if (displays[slot] != null) {
            try { displays[slot].release(); } catch (RuntimeException ignored) { }
        }
        displays[slot] = null;
        message = power.status(displays);
    }

    synchronized void releaseAll() {
        if (handler != null) handler.removeCallbacks(powerGuard);
        if (displayManager != null && listener != null) {
            try { displayManager.unregisterDisplayListener(listener); }
            catch (RuntimeException ignored) { }
        }
        listener = null;
        displayManager = null;
        for (int slot = 0; slot < displays.length; slot++) release(slot);
        message = null;
    }
}
