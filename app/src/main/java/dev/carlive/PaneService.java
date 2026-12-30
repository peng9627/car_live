package dev.carlive;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class PaneService extends IPanes.Stub {
    static final int PROTOCOL_VERSION = 5;
    private static final int PANEL_COUNT = 2;
    private static final int DESKTOP_SLOT = 2;
    private static final int DISPLAY_COUNT = 3;
    private final VirtualDisplay[] displays = new VirtualDisplay[DISPLAY_COUNT];
    private final Context context;
    private final int owner;
    private final ComponentName[] activeComponents = new ComponentName[PANEL_COUNT];
    private final PowerManager.WakeLock[] displayLocks = new PowerManager.WakeLock[DISPLAY_COUNT];
    private final boolean[] ownPowerGroup = new boolean[DISPLAY_COUNT];
    private final boolean[] alwaysUnlocked = new boolean[DISPLAY_COUNT];
    private final long[] lastForceWake = new long[DISPLAY_COUNT];
    private final long[] lastPowerRecovery = new long[DISPLAY_COUNT];
    private final long[] lastGlobalWake = new long[DISPLAY_COUNT];
    private static final long POWER_RECOVERY_INTERVAL = 1500L;
    private static final long GLOBAL_WAKE_INTERVAL = 5000L;
    private static final int WAKE_REASON_APPLICATION = 2;
    private static final int GO_TO_SLEEP_REASON_APPLICATION = 0;
    private Handler powerHandler;
    private DisplayManager powerManager;
    private DisplayManager.DisplayListener powerListener;
    private boolean powerWatchStarted;
    private Object input;
    private Method inject, displayId;
    private volatile int capabilities = 0;
    private volatile String capabilityMessage = "尚未检测副屏能力";

    static final int CAP_DISPLAY = 1, CAP_INPUT = 2, CAP_TASK = 4, CAP_LAUNCH = 8;
    private static final int WINDOWING_MODE_FULLSCREEN = 1;
    private static final int WINDOWING_MODE_FREEFORM = 5;
    private static final int RESIZE_MODE_USER_FORCED = 3;
    private static final int RESIZE_MODE_FORCE_RESIZEABLE = 4;
    private static final int INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH = 2;
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 << 9;
    private record TaskEntry(int id, String packageName) { }

    static {
        try {
            HiddenApiBypass.setHiddenApiExemptions("");
        } catch (Throwable ignored) { }
    }

    public PaneService(Context context) {
        this.context = context;
        owner = context.getApplicationInfo().uid;
    }

    private void checkCaller() {
        if (Binder.getCallingUid() != owner) throw new SecurityException("只接受行屏应用调用");
    }

    private DisplayManager manager() throws ReflectiveOperationException {
        Context shell = new ContextWrapper(context) {
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return getPackageName(); }
        };
        return DisplayManager.class.getConstructor(Context.class).newInstance(shell);
    }

    private Handler powerHandler() {
        if (powerHandler == null) {
            Looper looper = Looper.getMainLooper();
            if (looper == null) throw new IllegalStateException("缺少主线程 Looper");
            powerHandler = new Handler(looper);
        }
        return powerHandler;
    }

    private final Runnable powerGuard = new Runnable() {
        @Override public void run() {
            ensureDisplayLocks();
            if (hasDisplays()) powerHandler().postDelayed(this, 1000L);
        }
    };

    private boolean hasDisplays() {
        synchronized (this) {
            for (VirtualDisplay display : displays) {
                if (display != null) return true;
            }
        }
        return false;
    }

    private void watchDisplayPower() {
        if (!powerWatchStarted) {
            try {
                if (powerManager == null) powerManager = manager();
                DisplayManager.DisplayListener listener = new DisplayManager.DisplayListener() {
                    @Override public void onDisplayAdded(int displayId) { }
                    @Override public void onDisplayRemoved(int displayId) { }
                    @Override public void onDisplayChanged(int displayId) {
                        refreshDisplayPower(displayId);
                    }
                };
                powerManager.registerDisplayListener(listener, powerHandler());
                powerListener = listener;
                powerWatchStarted = true;
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                android.util.Log.d("CarLive", "副屏电源监听不可用: "
                        + unavailable.getClass().getSimpleName());
            }
        }
        Handler handler = powerHandler();
        handler.removeCallbacks(powerGuard);
        handler.postDelayed(powerGuard, 1000L);
        ensureDisplayLocks();
    }

    private synchronized void ensureDisplayLocks() {
        VirtualDisplay[] snapshot;
        synchronized (this) {
            snapshot = displays.clone();
        }
        for (int slot = 0; slot < snapshot.length; slot++) {
            VirtualDisplay display = snapshot[slot];
            if (display != null && ownPowerGroup[slot]) {
                int displayId = display.getDisplay().getDisplayId();
                boolean awake = displayState(displayId) == Display.STATE_ON;
                holdDisplayAwake(slot, displayId, !awake);
                if (!awake && displayState(displayId) != Display.STATE_ON) {
                    recoverDisplayPower(slot, displayId);
                }
            }
        }
    }

    private synchronized void refreshDisplayPower(int displayId) {
        VirtualDisplay[] snapshot;
        synchronized (this) {
            snapshot = displays.clone();
        }
        for (int slot = 0; slot < snapshot.length; slot++) {
            VirtualDisplay display = snapshot[slot];
            if (display != null && display.getDisplay().getDisplayId() == displayId) {
                applyDisplayPowerPolicy(slot, displayId, -1);
            }
        }
    }

    private int[] readDisplayInfo(int displayId) {
        try {
            Object global = Class.forName("android.hardware.display.DisplayManagerGlobal")
                    .getMethod("getInstance").invoke(null);
            Object info = global.getClass().getMethod("getDisplayInfo", int.class)
                    .invoke(global, displayId);
            if (info == null) return null;
            int groupId = -1;
            int flags = -1;
            try { groupId = info.getClass().getField("displayGroupId").getInt(info); }
            catch (NoSuchFieldException ignored) { }
            try { flags = info.getClass().getField("flags").getInt(info); }
            catch (NoSuchFieldException ignored) { }
            return new int[]{groupId, flags};
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "读取副屏电源信息失败: "
                    + unavailable.getClass().getSimpleName());
            return null;
        }
    }

    private void applyDisplayPowerPolicy(int slot, int displayId, int extra) {
        int[] info = readDisplayInfo(displayId);
        boolean grouped = extra >= 0
                ? (extra & FLAG_OWN_DISPLAY_GROUP) != 0
                : ownPowerGroup[slot];
        if (info != null && info[0] >= 0) grouped = info[0] != 0;
        ownPowerGroup[slot] = grouped;

        boolean unlocked = extra >= 0
                ? (extra & FLAG_ALWAYS_UNLOCKED) != 0
                : alwaysUnlocked[slot];
        if (info != null && info[1] >= 0) {
            unlocked = (info[1] & DISPLAY_FLAG_ALWAYS_UNLOCKED) != 0;
        }
        alwaysUnlocked[slot] = unlocked;

        android.util.Log.i("CarLive", "副屏电源策略 slot=" + slot + " display=" + displayId
                + " ownGroup=" + grouped + " alwaysUnlocked=" + unlocked);

        if (grouped) {
            boolean awake = displayState(displayId) == Display.STATE_ON;
            holdDisplayAwake(slot, displayId, !awake);
            if (!awake && displayState(displayId) != Display.STATE_ON) {
                recoverDisplayPower(slot, displayId);
            }
        } else {
            releaseDisplayLock(slot);
        }
        capabilityMessage = displayCapabilityMessage();
    }

    private void holdDisplayAwake(int slot, int displayId, boolean forceWake) {
        if (Build.VERSION.SDK_INT < 34) return;
        PowerManager.WakeLock existing = displayLocks[slot];
        long now = SystemClock.elapsedRealtime();
        if (forceWake && now - lastForceWake[slot] < POWER_RECOVERY_INTERVAL) {
            forceWake = false;
        }
        if (existing != null && existing.isHeld() && !forceWake) return;
        PowerManager.WakeLock created = null;
        try {
            PowerManager power = context.getSystemService(PowerManager.class);
            if (power == null) throw new IllegalStateException("PowerManager 不可用");
            Method method = PowerManager.class.getMethod("newWakeLock",
                    int.class, String.class, int.class);
            int flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | (forceWake ? PowerManager.ACQUIRE_CAUSES_WAKEUP : 0);
            Object object = method.invoke(power, flags,
                    "CarLive:Panel-" + slot, displayId);
            if (!(object instanceof PowerManager.WakeLock)) {
                throw new IllegalStateException("WakeLock 类型异常");
            }
            created = (PowerManager.WakeLock) object;
            created.setReferenceCounted(false);
            created.acquire(2 * 60 * 1000L);
            if (forceWake) lastForceWake[slot] = now;
        } catch (InvocationTargetException rejected) {
            Throwable cause = rejected.getCause() == null ? rejected : rejected.getCause();
            android.util.Log.w("CarLive", "副屏熄屏保活被系统拒绝: "
                    + cause.getClass().getSimpleName(), cause);
            if (created != null) {
                try { created.release(); } catch (RuntimeException ignored) { }
            }
            return;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.w("CarLive", "副屏熄屏保活不可用: "
                    + unavailable.getClass().getSimpleName(), unavailable);
            if (created != null) {
                try { created.release(); } catch (RuntimeException ignored) { }
            }
            return;
        }
        displayLocks[slot] = created;
        if (existing != null && existing != created) {
            try {
                if (existing.isHeld()) existing.release();
            } catch (RuntimeException ignored) { }
        }
        android.util.Log.i("CarLive", "副屏熄屏保活已启用 slot=" + slot
                + " display=" + displayId + " unlocked=" + alwaysUnlocked[slot]
                + (forceWake ? " forceWake=true" : ""));
    }

    private int displayState(int displayId) {
        try {
            DisplayManager manager = context.getSystemService(DisplayManager.class);
            Display display = manager == null ? null : manager.getDisplay(displayId);
            if (display != null) return display.getState();
        } catch (RuntimeException ignored) { }
        return Display.STATE_UNKNOWN;
    }

    private void recoverDisplayPower(int slot, int displayId) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastPowerRecovery[slot] < POWER_RECOVERY_INTERVAL) return;
        lastPowerRecovery[slot] = now;
        if (tryWakeDisplay(displayId)) return;
        if (tryRequestDisplayPower(displayId)) return;
        if (tryGlobalWakeAndRestorePhone(slot)) return;
        android.util.Log.d("CarLive", "副屏熄屏恢复暂不可用 display=" + displayId);
    }

    private boolean tryWakeDisplay(int displayId) {
        if (Build.VERSION.SDK_INT < 36) return false;
        try {
            PowerManager power = context.getSystemService(PowerManager.class);
            if (power == null) return false;
            Method wakeUp = PowerManager.class.getMethod("wakeUp",
                    long.class, int.class, String.class, int.class);
            wakeUp.invoke(power, SystemClock.uptimeMillis(), WAKE_REASON_APPLICATION,
                    "CarLive:Panel-" + displayId, displayId);
            return true;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "按显示唤醒不可用 display=" + displayId + " "
                    + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private boolean tryRequestDisplayPower(int displayId) {
        try {
            Object global = Class.forName("android.hardware.display.DisplayManagerGlobal")
                    .getMethod("getInstance").invoke(null);
            try {
                Method state = global.getClass().getMethod("requestDisplayPower",
                        int.class, int.class);
                state.invoke(global, displayId, Display.STATE_ON);
                return true;
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                android.util.Log.d("CarLive", "按状态请求副屏电源不可用 "
                        + unavailable.getClass().getSimpleName());
            }
            try {
                Method power = global.getClass().getMethod("requestDisplayPower",
                        int.class, boolean.class);
                power.invoke(global, displayId, true);
                return true;
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                android.util.Log.d("CarLive", "开关式副屏电源请求不可用 "
                        + unavailable.getClass().getSimpleName());
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "无法访问副屏显示服务 display=" + displayId + " "
                    + unavailable.getClass().getSimpleName());
        }
        return false;
    }

    private boolean tryGlobalWakeAndRestorePhone(int slot) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastGlobalWake[slot] < GLOBAL_WAKE_INTERVAL) return false;
        if (displayState(Display.DEFAULT_DISPLAY) == Display.STATE_ON) return false;
        try {
            PowerManager power = context.getSystemService(PowerManager.class);
            if (power == null) return false;
            Method goToSleep = PowerManager.class.getMethod("goToSleep",
                    int.class, long.class, int.class, int.class);
            Method wakeUp = PowerManager.class.getMethod("wakeUp",
                    long.class, int.class, String.class);
            lastGlobalWake[slot] = now;
            wakeUp.invoke(power, SystemClock.uptimeMillis(), WAKE_REASON_APPLICATION,
                    "CarLive:Panel-" + slot);
            goToSleep.invoke(power, Display.DEFAULT_DISPLAY, SystemClock.uptimeMillis(),
                    GO_TO_SLEEP_REASON_APPLICATION, 0);
            return true;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "全局唤醒回退不可用 "
                    + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private void releaseDisplayLock(int slot) {
        PowerManager.WakeLock lock = displayLocks[slot];
        displayLocks[slot] = null;
        if (lock == null) return;
        try {
            if (lock.isHeld()) lock.release();
        } catch (RuntimeException unavailable) {
            android.util.Log.d("CarLive", "释放副屏唤醒锁失败: "
                    + unavailable.getClass().getSimpleName());
        }
    }

    private String displayCapabilityMessage() {
        int active = 0, grouped = 0, locked = 0, unlocked = 0, sleeping = 0;
        for (int slot = 0; slot < displays.length; slot++) {
            if (displays[slot] == null) continue;
            active++;
            if (ownPowerGroup[slot]) grouped++;
            if (alwaysUnlocked[slot]) unlocked++;
            PowerManager.WakeLock lock = displayLocks[slot];
            if (lock != null && lock.isHeld()) locked++;
            if (displayState(displays[slot].getDisplay().getDisplayId()) != Display.STATE_ON) sleeping++;
        }
        if (active == 0) return "虚拟屏可用";
        if (Build.VERSION.SDK_INT < 34) return "副屏可用 · 系统版本不支持熄屏保活";
        if (grouped < active) return "副屏可用 · 未获得独立电源组，熄屏后可能黑屏";
        if (locked < active) return "副屏可用 · 熄屏保活未启用";
        if (sleeping > 0) return "副屏可用 · 正在恢复熄屏后的显示";
        if (unlocked < active) return "副屏可用 · 熄屏保活已启用，锁屏后可能隐藏";
        return "副屏可用 · 熄屏保活已启用";
    }

    private static boolean hasSlot(int slot) { return slot >= 0 && slot < PANEL_COUNT; }

    private void probeCapabilities() {
        int mask = CAP_DISPLAY;
        String detail = "虚拟屏可用";
        try {
            Class<?> inputType = Class.forName(Build.VERSION.SDK_INT >= 34
                    ? "android.hardware.input.InputManagerGlobal" : "android.hardware.input.InputManager");
            input = inputType.getMethod("getInstance").invoke(null);
            displayId = InputEvent.class.getMethod("setDisplayId", int.class);
            inject = inputType.getMethod("injectInputEvent", InputEvent.class, int.class);
            if (input != null) mask |= CAP_INPUT;
            else detail += "，输入注入不可用";
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            detail += "，输入注入不可用";
        }
        try {
            tasks();
            mask |= CAP_TASK;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            detail += "，任务迁移不可用";
        }
        if (new java.io.File("/system/bin/am").canExecute()) mask |= CAP_LAUNCH;
        else detail += "，应用启动不可用";
        capabilities = mask;
        capabilityMessage = detail;
    }

    @Override public synchronized int capabilities() {
        checkCaller();
        if (capabilities == 0) probeCapabilities();
        return capabilities;
    }

    @Override public synchronized String capabilityMessage() {
        checkCaller();
        if (capabilities == 0) probeCapabilities();
        return capabilityMessage;
    }

    @Override public synchronized int attach(int slot, Surface surface, int width, int height, int dpi) {
        checkCaller();
        if (!hasSlot(slot) || surface == null) return -1;
        return attachDisplay(slot, surface, width, height, dpi);
    }

    @Override public synchronized int attachDesktop(Surface surface, int width, int height, int dpi) {
        checkCaller();
        if (surface == null) return -1;
        return attachDisplay(DESKTOP_SLOT, surface, width, height, dpi);
    }

    private int attachDisplay(int slot, Surface surface, int width, int height, int dpi) {
        if (capabilities == 0) probeCapabilities();
        long identity = Binder.clearCallingIdentity();
        try {
            if (width < 120 || height < 120 || width > 4096 || height > 2160 || dpi < 100 || dpi > 480) return -1;
            VirtualDisplay existing = displays[slot];
            if (existing != null) {
                existing.resize(width, height, dpi);
                existing.setSurface(surface);
                int displayId = existing.getDisplay().getDisplayId();
                applyDisplayPowerPolicy(slot, displayId, -1);
                forceDisplayFullscreen(displayId);
                watchDisplayPower();
                return displayId;
            }
            DisplayManager manager = manager();
            // 第三方应用副屏不能声明 PRESENTATION，否则部分应用会另建外屏窗口并丢失控件；
            // 主桌面由 Presentation 承载，需要该标记才能显示。
            int base = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
            if (slot == DESKTOP_SLOT) base |= DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
            // 独立显示组和唤醒锁让电源键只关闭手机默认屏幕；厂商若拒绝标记则逐级回退。
            int touch = 1 << 6, rotates = 1 << 7, trusted = 1 << 10,
                    group = 1 << 11, alwaysUnlocked = 1 << 12, focus = 1 << 14;
            int[] options = {touch | rotates | trusted | group | alwaysUnlocked | focus,
                    touch | rotates | trusted | group | alwaysUnlocked,
                    touch | rotates | trusted | group, touch | rotates | trusted,
                    touch | rotates, touch, 0};
            for (int extra : options) {
                VirtualDisplay created = null;
                try {
                    String name = slot == DESKTOP_SLOT ? "CarLive-desktop" : "CarLive-" + slot;
                    created = manager.createVirtualDisplay(name,
                            width, height, dpi, surface, base | extra);
                    if (created != null) {
                        displays[slot] = created;
                        int displayId = created.getDisplay().getDisplayId();
                        applyDisplayPowerPolicy(slot, displayId, extra);
                        forceDisplayFullscreen(displayId);
                        preferLocalKeyboard(displayId);
                        watchDisplayPower();
                        return displayId;
                    }
                } catch (RuntimeException refused) {
                    if (created != null) {
                        if (displays[slot] == created) displays[slot] = null;
                        try { created.release(); } catch (RuntimeException ignored) { }
                    }
                    capabilityMessage = "创建副屏被系统拒绝 · " + refused.getClass().getSimpleName();
                }
            }
        } catch (Exception failed) {
            capabilityMessage = "副屏创建失败 · " + failed.getClass().getSimpleName();
            android.util.Log.w("CarLive", "副屏创建失败", failed);
            return -1;
        } finally {
            surface.release();
            Binder.restoreCallingIdentity(identity);
        }
        return -1;
    }

    private void preferLocalKeyboard(int display) {
        try {
            Object windows = Class.forName("android.view.WindowManagerGlobal")
                    .getMethod("getWindowManagerService").invoke(null);
            Class.forName("android.view.IWindowManager").getMethod("setDisplayImePolicy", int.class, int.class)
                    .invoke(windows, display, 0);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "副屏键盘策略不可用: " + unavailable.getClass().getSimpleName());
        }
    }

    @Override public synchronized void detach(int slot) {
        checkCaller();
        if (!hasSlot(slot)) return;
        if (displays[slot] != null) displays[slot].setSurface(null);
    }

    @Override public synchronized void detachDesktop() {
        checkCaller();
        releaseDisplay(DESKTOP_SLOT);
    }

    private void releaseDisplay(int slot) {
        releaseDisplayLock(slot);
        if (displays[slot] != null) {
            try { displays[slot].release(); } catch (RuntimeException ignored) { }
        }
        displays[slot] = null;
        ownPowerGroup[slot] = false;
        alwaysUnlocked[slot] = false;
        capabilityMessage = displayCapabilityMessage();
    }

    @Override public synchronized void background(int slot) {
        checkCaller();
        if (!hasSlot(slot) || displays[slot] == null) return;
        long identity = Binder.clearCallingIdentity();
        try {
            pauseActiveMedia();
            Class<?> serviceType = Class.forName("android.app.IActivityTaskManager");
            Object service = tasks();
            int display = displays[slot].getDisplay().getDisplayId();
            List<TaskEntry> entries = findTaskEntries(serviceType, service, display, null);
            if (entries.isEmpty()) {
                android.util.Log.d("CarLive", "没有找到需要后台处理的任务 display=" + display
                        + " active=" + activeComponents[slot]);
            } else {
                for (TaskEntry entry : entries) {
                    suspendTask(serviceType, service, entry, display);
                }
            }
            boolean homeStarted = startHomeOnDisplay(serviceType, service, owner / 100000,
                    "CarLive-background", display);
            if (!homeStarted) homeStarted = startHomeWithAm(display);
            if (!homeStarted) {
                android.util.Log.d("CarLive", "副屏没有可启动的主页 display=" + display);
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "应用任务移到后台失败: "
                    + unavailable.getClass().getSimpleName(), unavailable);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private void pauseActiveMedia() {
        if (dispatchMediaPause()) return;
        try {
            AudioManager audio = audioManager();
            if (audio == null) return;
            long eventTime = SystemClock.uptimeMillis();
            audio.dispatchMediaKeyEvent(new KeyEvent(eventTime, eventTime,
                    KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            audio.dispatchMediaKeyEvent(new KeyEvent(eventTime, eventTime,
                    KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
        } catch (RuntimeException unavailable) {
            android.util.Log.d("CarLive", "切后台时暂停媒体失败: "
                    + unavailable.getClass().getSimpleName(), unavailable);
        }
    }

    private AudioManager audioManager() {
        try {
            Object service = context.getSystemService(Context.AUDIO_SERVICE);
            if (service instanceof AudioManager manager) return manager;
        } catch (RuntimeException unavailable) {
            android.util.Log.d("CarLive", "获取音频服务失败: "
                    + unavailable.getClass().getSimpleName());
        }
        try {
            return AudioManager.class.getConstructor(Context.class).newInstance(context);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "获取音频服务失败: "
                    + unavailable.getClass().getSimpleName(), unavailable);
            return null;
        }
    }

    private boolean dispatchMediaPause() {
        try {
            java.lang.Process dispatch = new ProcessBuilder("/system/bin/cmd", "media_session",
                    "dispatch", "pause").redirectErrorStream(true).start();
            if (!dispatch.waitFor(2, TimeUnit.SECONDS)) {
                dispatch.destroy();
                return false;
            }
            return dispatch.exitValue() == 0;
        } catch (Exception unavailable) {
            android.util.Log.d("CarLive", "系统媒体暂停命令不可用: "
                    + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private List<TaskEntry> findTaskEntries(Class<?> serviceType, Object service, int display,
                                            String keepPackage) throws ReflectiveOperationException {
        List<?> roots;
        try {
            roots = display >= 0
                    ? (List<?>) serviceType.getMethod("getAllRootTaskInfosOnDisplay", int.class)
                    .invoke(service, display)
                    : (List<?>) serviceType.getMethod("getAllRootTaskInfos").invoke(service);
        } catch (NoSuchMethodException unavailable) {
            roots = (List<?>) serviceType.getMethod("getAllRootTaskInfos").invoke(service);
        }
        List<TaskEntry> entries = new ArrayList<>();
        if (roots == null) return entries;
        for (Object root : roots) {
            Class<?> info = root.getClass();
            if (display >= 0 && info.getField("displayId").getInt(root) != display) continue;
            ComponentName top = (ComponentName) info.getField("topActivity").get(root);
            if (top == null) top = (ComponentName) info.getField("baseActivity").get(root);
            if (top == null || context.getPackageName().equals(top.getPackageName())) continue;
            if (keepPackage != null && keepPackage.equals(top.getPackageName())) continue;
            entries.add(new TaskEntry(info.getField("taskId").getInt(root), top.getPackageName()));
        }
        return entries;
    }

    private boolean suspendTask(Class<?> serviceType, Object service, TaskEntry entry, int display)
            throws ReflectiveOperationException {
        if (moveTaskToBack(serviceType, service, entry.id())) {
            android.util.Log.d("CarLive", "任务已移到后台 task=" + entry.id() + " display=" + display);
            return true;
        }
        if (removeTask(serviceType, service, entry.id())) {
            android.util.Log.d("CarLive", "任务已关闭并移除 task=" + entry.id()
                    + " package=" + entry.packageName() + " display=" + display);
            return true;
        }
        if (stopPackage(entry.packageName())) {
            android.util.Log.d("CarLive", "任务已停止 task=" + entry.id()
                    + " package=" + entry.packageName() + " display=" + display);
            return true;
        }
        android.util.Log.d("CarLive", "无法处理副屏任务 task=" + entry.id()
                + " package=" + entry.packageName() + " display=" + display);
        return false;
    }

    private boolean removeTask(Class<?> serviceType, Object service, int taskId)
            throws ReflectiveOperationException {
        for (Method method : serviceType.getMethods()) {
            if (!("removeTask".equals(method.getName()) || "finishAndRemoveTask".equals(method.getName()))) continue;
            Class<?>[] parameters = method.getParameterTypes();
            if (parameters.length == 1 && parameters[0] == int.class) {
                Object result = invokeTaskResult(method, service, taskId);
                if (!(result instanceof Boolean) || (Boolean) result) return true;
            }
            if (parameters.length == 2 && parameters[0] == int.class && parameters[1] == int.class) {
                Object result = invokeTaskResult(method, service, taskId, 0);
                if (!(result instanceof Boolean) || (Boolean) result) return true;
            }
        }
        return false;
    }

    private boolean stopPackage(String packageName) {
        try {
            java.lang.Process stop = new ProcessBuilder("/system/bin/cmd", "activity", "stop-app",
                    "--user", String.valueOf(owner / 100000), packageName)
                    .redirectErrorStream(true).start();
            if (!stop.waitFor(3, TimeUnit.SECONDS)) {
                stop.destroy();
                return false;
            }
            return stop.exitValue() == 0;
        } catch (Exception unavailable) {
            android.util.Log.d("CarLive", "停止旧应用失败: "
                    + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private Integer findAnyTaskId(Class<?> serviceType, Object service, int display)
            throws ReflectiveOperationException {
        List<?> roots;
        try {
            roots = (List<?>) serviceType.getMethod("getAllRootTaskInfosOnDisplay", int.class)
                    .invoke(service, display);
        } catch (NoSuchMethodException unavailable) {
            roots = (List<?>) serviceType.getMethod("getAllRootTaskInfos").invoke(service);
        }
        if (roots == null) return null;
        for (Object root : roots) {
            Class<?> info = root.getClass();
            if (display >= 0 && info.getField("displayId").getInt(root) != display) continue;
            ComponentName top = (ComponentName) info.getField("topActivity").get(root);
            if (top != null && !context.getPackageName().equals(top.getPackageName())) {
                return info.getField("taskId").getInt(root);
            }
        }
        return null;
    }

    private boolean moveTaskToBack(Class<?> serviceType, Object service, int taskId)
            throws ReflectiveOperationException {
        for (Method method : serviceType.getMethods()) {
            if (!"moveTaskToBack".equals(method.getName())) continue;
            Class<?>[] parameters = method.getParameterTypes();
            if (parameters.length == 1 && parameters[0] == int.class) {
                if (invokeTaskMethod(method, service, taskId)) return true;
            }
            if (parameters.length == 2 && parameters[0] == int.class
                    && parameters[1] == boolean.class) {
                if (invokeTaskMethod(method, service, taskId, false)) return true;
            }
            if (parameters.length == 3 && parameters[0] == int.class
                    && parameters[1] == boolean.class) {
                Object third = parameters[2] == boolean.class ? false
                        : parameters[2] == Bundle.class ? null : null;
                if (parameters[2] == boolean.class || parameters[2] == Bundle.class) {
                    if (invokeTaskMethod(method, service, taskId, false, third)) return true;
                }
            }
        }
        for (Method method : serviceType.getMethods()) {
            if (!"moveRootTaskToBack".equals(method.getName())) continue;
            Class<?>[] parameters = method.getParameterTypes();
            if (parameters.length == 1 && parameters[0] == int.class) {
                if (invokeTaskMethod(method, service, taskId)) return true;
            }
            if (parameters.length == 2 && parameters[0] == int.class
                    && parameters[1] == boolean.class) {
                if (invokeTaskMethod(method, service, taskId, false)) return true;
            }
        }
        return false;
    }

    private boolean startHomeOnDisplay(Class<?> serviceType, Object service, int userId,
                                       String reason, int display) throws ReflectiveOperationException {
        for (Method method : serviceType.getMethods()) {
            if (!"startHomeOnDisplay".equals(method.getName())) continue;
            Class<?>[] parameters = method.getParameterTypes();
            if (parameters.length == 5 && parameters[0] == int.class
                    && parameters[1] == String.class && parameters[2] == int.class
                    && parameters[3] == boolean.class && parameters[4] == boolean.class) {
                Object result = invokeTaskResult(method, service, userId, reason, display, false, false);
                return result instanceof Boolean && (Boolean) result;
            }
            if (parameters.length == 4 && parameters[0] == int.class
                    && parameters[1] == String.class && parameters[2] == int.class
                    && parameters[3] == boolean.class) {
                Object result = invokeTaskResult(method, service, userId, reason, display, false);
                return result instanceof Boolean && (Boolean) result;
            }
            if (parameters.length == 3 && parameters[0] == int.class
                    && parameters[1] == String.class && parameters[2] == int.class) {
                Object result = invokeTaskResult(method, service, userId, reason, display);
                return result instanceof Boolean && (Boolean) result;
            }
        }
        return false;
    }

    private boolean startHomeWithAm(int display) {
        try {
            java.lang.Process start = new ProcessBuilder("/system/bin/am", "start",
                    "--user", "current", "--display", String.valueOf(display),
                    "--activity-new-task", "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.HOME")
                    .redirectErrorStream(true).start();
            if (!start.waitFor(4, TimeUnit.SECONDS)) {
                start.destroy();
                return false;
            }
            boolean failed = false;
            try (java.io.BufferedReader result = new java.io.BufferedReader(
                    new java.io.InputStreamReader(start.getInputStream()))) {
                String line;
                while ((line = result.readLine()) != null) {
                    if (line.contains("Error") || line.contains("Exception")
                            || line.contains("unable to resolve")) failed = true;
                }
            }
            return !failed && start.exitValue() == 0;
        } catch (Exception failed) {
            android.util.Log.d("CarLive", "启动副屏主页失败: "
                    + failed.getClass().getSimpleName(), failed);
            return false;
        }
    }

    private boolean invokeTaskMethod(Method method, Object service, Object... arguments)
            throws ReflectiveOperationException {
        try {
            method.invoke(service, arguments);
            return true;
        } catch (InvocationTargetException rejected) {
            Throwable cause = rejected.getCause() == null ? rejected : rejected.getCause();
            android.util.Log.d("CarLive", "任务后台接口拒绝 " + method.getName()
                    + "(" + method.getParameterCount() + "): " + cause.getClass().getSimpleName());
            return false;
        } catch (IllegalArgumentException | IllegalAccessException rejected) {
            android.util.Log.d("CarLive", "任务后台接口参数不匹配 " + method.getName()
                    + "(" + method.getParameterCount() + "): " + rejected.getClass().getSimpleName());
            return false;
        }
    }

    private Object invokeTaskResult(Method method, Object service, Object... arguments)
            throws ReflectiveOperationException {
        try {
            return method.invoke(service, arguments);
        } catch (InvocationTargetException rejected) {
            Throwable cause = rejected.getCause() == null ? rejected : rejected.getCause();
            android.util.Log.d("CarLive", "任务接口拒绝 " + method.getName()
                    + ": " + cause.getClass().getSimpleName());
            return null;
        } catch (IllegalArgumentException | IllegalAccessException rejected) {
            android.util.Log.d("CarLive", "任务接口参数不匹配 " + method.getName()
                    + ": " + rejected.getClass().getSimpleName());
            return null;
        }
    }

    @Override public boolean launch(int slot, String name) {
        checkCaller();
        long identity = Binder.clearCallingIdentity();
        try {
            if (!hasSlot(slot)) return false;
            ComponentName component = ComponentName.unflattenFromString(name);
            int destination;
            Point size = new Point();
            synchronized (this) {
                if (component == null || displays[slot] == null) return false;
                destination = displays[slot].getDisplay().getDisplayId();
                displays[slot].getDisplay().getRealSize(size);
            }
            suspendTasksBeforeLaunch(destination, component.getPackageName());
            pausePreviousMedia(slot, component);
            boolean freshTask = !hasTaskOnDisplay(component, destination)
                    && hasTaskOnDisplay(component, -1);
            if (launchActivity(component, destination, true, freshTask)) {
                normalizeTask(component, destination, size.x, size.y);
                activeComponents[slot] = component;
                return true;
            }
            if (!launchActivity(component, destination, false, freshTask)) return false;
            normalizeTask(component, destination, size.x, size.y);
            activeComponents[slot] = component;
            return true;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private boolean hasTaskOnDisplay(ComponentName component, int display) {
        try {
            Class<?> serviceType = Class.forName("android.app.IActivityTaskManager");
            return findTaskId(serviceType, tasks(), component, display) != null;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "读取副屏任务失败: "
                    + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private void suspendTasksBeforeLaunch(int display, String keepPackage) {
        long identity = Binder.clearCallingIdentity();
        try {
            Class<?> serviceType = Class.forName("android.app.IActivityTaskManager");
            Object service = tasks();
            for (TaskEntry entry : findTaskEntries(serviceType, service, display, keepPackage)) {
                suspendTask(serviceType, service, entry, display);
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "启动新应用前清理旧任务失败: "
                    + unavailable.getClass().getSimpleName(), unavailable);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private void pausePreviousMedia(int slot, ComponentName next) {
        ComponentName previous = activeComponents[slot];
        if (previous == null || next == null
                || previous.getPackageName().equals(next.getPackageName())) return;
        try {
            AudioManager audio = audioManager();
            if (audio == null) return;
            long eventTime = SystemClock.uptimeMillis();
            audio.dispatchMediaKeyEvent(new KeyEvent(eventTime, eventTime,
                    KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            audio.dispatchMediaKeyEvent(new KeyEvent(eventTime, eventTime,
                    KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
        } catch (RuntimeException unavailable) {
            android.util.Log.d("CarLive", "切换应用时暂停媒体失败: "
                    + unavailable.getClass().getSimpleName());
        }
    }

    private void forceDisplayFullscreen(int display) {
        try {
            Object windows = Class.forName("android.view.WindowManagerGlobal")
                    .getMethod("getWindowManagerService").invoke(null);
            Class.forName("android.view.IWindowManager")
                    .getMethod("setWindowingMode", int.class, int.class)
                    .invoke(windows, display, WINDOWING_MODE_FULLSCREEN);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "副屏全屏窗口策略不可用: "
                    + unavailable.getClass().getSimpleName());
        }
    }

    private void normalizeTask(ComponentName component, int display, int width, int height) {
        try {
            Class<?> serviceType = Class.forName("android.app.IActivityTaskManager");
            Object service = tasks();
            for (int attempt = 0; attempt < 60; attempt++) {
                Integer taskId = findTaskId(serviceType, service, component, display);
                if (taskId != null) {
                    try {
                        serviceType.getMethod("setTaskResizeable", int.class, int.class)
                                .invoke(service, taskId, RESIZE_MODE_FORCE_RESIZEABLE);
                    } catch (ReflectiveOperationException | RuntimeException unavailable) {
                        android.util.Log.d("CarLive", "应用不可强制调整大小: "
                                + unavailable.getClass().getSimpleName());
                    }
                    try {
                        if (width > 0 && height > 0) {
                            Rect bounds = new Rect(0, 0, width, height);
                            serviceType.getMethod("resizeTask", int.class, Rect.class, int.class)
                                    .invoke(service, taskId, bounds, RESIZE_MODE_USER_FORCED);
                        }
                    } catch (ReflectiveOperationException | RuntimeException unavailable) {
                        android.util.Log.d("CarLive", "应用窗口尺寸调整不可用: "
                                + unavailable.getClass().getSimpleName());
                    }
                    return;
                }
                SystemClock.sleep(100);
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "读取应用任务失败: "
                    + unavailable.getClass().getSimpleName());
        }
    }

    private Integer findTaskId(Class<?> serviceType, Object service, ComponentName component, int display)
            throws ReflectiveOperationException {
        List<?> roots;
        try {
            if (display >= 0) {
                roots = (List<?>) serviceType.getMethod("getAllRootTaskInfosOnDisplay", int.class)
                        .invoke(service, display);
            } else {
                roots = (List<?>) serviceType.getMethod("getAllRootTaskInfos").invoke(service);
            }
        } catch (NoSuchMethodException unavailable) {
            roots = (List<?>) serviceType.getMethod("getAllRootTaskInfos").invoke(service);
        }
        if (roots == null) return null;
        for (Object root : roots) {
            Class<?> info = root.getClass();
            if (display >= 0 && info.getField("displayId").getInt(root) != display) continue;
            ComponentName top = (ComponentName) info.getField("topActivity").get(root);
            if (top == null) top = (ComponentName) info.getField("baseActivity").get(root);
            if (top != null && component.getPackageName().equals(top.getPackageName())) {
                return info.getField("taskId").getInt(root);
            }
        }
        return null;
    }

    private boolean launchActivity(ComponentName component, int display, boolean freeform,
                                   boolean freshTask) {
        List<String> command = new ArrayList<>();
        command.add("/system/bin/am");
        command.add("start");
        command.add("--user");
        command.add("current");
        command.add("--display");
        command.add(String.valueOf(display));
        if (freeform) {
            command.add("--windowingMode");
            command.add(String.valueOf(WINDOWING_MODE_FREEFORM));
            command.add("--activityType");
            command.add("1");
        }
        if (freshTask) command.add("--activity-multiple-task");
        command.add("-a");
        command.add("android.intent.action.MAIN");
        command.add("-c");
        command.add("android.intent.category.LAUNCHER");
        command.add("-n");
        command.add(component.flattenToString());
        try {
            java.lang.Process start = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!start.waitFor(6, TimeUnit.SECONDS)) {
                start.destroy();
                return false;
            }
            boolean failed = false;
            try (java.io.BufferedReader result = new java.io.BufferedReader(
                    new java.io.InputStreamReader(start.getInputStream()))) {
                String line;
                while ((line = result.readLine()) != null) {
                    if (line.contains("Error") || line.contains("Exception")) failed = true;
                }
            }
            return !failed && start.exitValue() == 0;
        } catch (Exception failed) {
            android.util.Log.w("CarLive", "副屏应用启动失败", failed);
            return false;
        }
    }

    private boolean dispatch(int slot, InputEvent event) {
        if (!hasSlot(slot)) return false;
        if (displays[slot] == null) return false;
        long identity = Binder.clearCallingIdentity();
        try {
            if (inject == null) {
                Class<?> type = Class.forName(Build.VERSION.SDK_INT >= 34
                        ? "android.hardware.input.InputManagerGlobal" : "android.hardware.input.InputManager");
                input = type.getMethod("getInstance").invoke(null);
                displayId = InputEvent.class.getMethod("setDisplayId", int.class);
                inject = type.getMethod("injectInputEvent", InputEvent.class, int.class);
            }
            int destination = displays[slot].getDisplay().getDisplayId();
            if (destination <= 0) return false;
            displayId.invoke(event, destination);
            return Boolean.TRUE.equals(inject.invoke(input, event, INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH));
        } catch (ReflectiveOperationException | RuntimeException refused) {
            android.util.Log.w("CarLive", "副屏输入注入失败: " + refused.getClass().getSimpleName());
            return false;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override public synchronized boolean touch(int slot, MotionEvent motion) {
        checkCaller();
        if (!hasSlot(slot) || motion == null) return false;
        try { return dispatch(slot, motion); } finally { motion.recycle(); }
    }

    @Override public synchronized boolean key(int slot, int code) {
        checkCaller();
        if (!hasSlot(slot)) return false;
        if (code != KeyEvent.KEYCODE_BACK && code != KeyEvent.KEYCODE_PASTE) return false;
        long time = SystemClock.uptimeMillis();
        return dispatch(slot, new KeyEvent(time, time, KeyEvent.ACTION_DOWN, code, 0))
                && dispatch(slot, new KeyEvent(time, time, KeyEvent.ACTION_UP, code, 0));
    }

    private Object tasks() throws ReflectiveOperationException {
        return Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
    }

    @Override public String[] recent() {
        checkCaller();
        return candidates(false);
    }

    @Override public String visibleTask() {
        checkCaller();
        String[] visible = candidates(true);
        return visible.length == 1 ? visible[0] : null;
    }

    private String[] candidates(boolean visibleOnly) {
        long identity = Binder.clearCallingIdentity();
        List<String> candidates = new ArrayList<>();
        try {
            Class<?> type = Class.forName("android.app.IActivityTaskManager");
            List<?> roots = (List<?>) type.getMethod("getAllRootTaskInfos").invoke(tasks());
            for (Object root : roots) {
                Class<?> info = root.getClass();
                if (info.getField("displayId").getInt(root) != 0
                        || info.getField("userId").getInt(root) != owner / 100000
                        || (visibleOnly && !info.getField("visible").getBoolean(root))
                        || info.getField("topActivityType").getInt(root) != 1) continue;
                int[] children = (int[]) info.getField("childTaskIds").get(root);
                if (children != null && children.length > 1) continue;
                ComponentName top = (ComponentName) info.getField("topActivity").get(root);
                if (top != null && !top.getPackageName().equals(context.getPackageName())) {
                    candidates.add(info.getField("taskId").getInt(root) + ":" + top.getPackageName());
                }
            }
        } catch (Exception unavailable) {
            android.util.Log.w("CarLive", "读取任务列表失败: " + unavailable.getClass().getSimpleName());
        }
        finally { Binder.restoreCallingIdentity(identity); }
        return candidates.toArray(new String[0]);
    }

    @Override public synchronized boolean move(int slot, String task) {
        checkCaller();
        if (!hasSlot(slot) || task == null || displays[slot] == null || !Arrays.asList(recent()).contains(task)) return false;
        long identity = Binder.clearCallingIdentity();
        try {
            int id = Integer.parseInt(task.substring(0, task.indexOf(':')));
            Class.forName("android.app.IActivityTaskManager")
                    .getMethod("moveRootTaskToDisplay", int.class, int.class)
                    .invoke(tasks(), id, displays[slot].getDisplay().getDisplayId());
            return true;
        } catch (Exception rejected) {
            android.util.Log.w("CarLive", "任务迁移被拒绝: " + rejected.getClass().getSimpleName());
            return false;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override public synchronized void releaseAll() {
        checkCaller();
        release();
    }

    private void release() {
        if (powerHandler != null) powerHandler.removeCallbacks(powerGuard);
        if (powerManager != null && powerListener != null) {
            try { powerManager.unregisterDisplayListener(powerListener); }
            catch (RuntimeException ignored) { }
        }
        powerListener = null;
        powerWatchStarted = false;
        powerManager = null;
        for (int slot = 0; slot < displays.length; slot++) {
            releaseDisplayLock(slot);
            if (displays[slot] != null) {
                try { displays[slot].release(); } catch (RuntimeException ignored) { }
            }
            displays[slot] = null;
            ownPowerGroup[slot] = false;
            alwaysUnlocked[slot] = false;
        }
        capabilityMessage = "虚拟屏可用";
    }

    @Override public synchronized void destroy() {
        int caller = Binder.getCallingUid();
        if (caller != owner && caller != Process.myUid() && caller != 0 && caller != Process.SHELL_UID) return;
        release();
        System.exit(0);
    }
}
