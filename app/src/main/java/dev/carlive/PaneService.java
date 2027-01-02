package dev.carlive;

import android.content.ComponentName;
import android.content.Context;
import android.os.Binder;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.lang.reflect.Method;

/** 副屏的 Binder 边界。调用者校验必须在切换到服务身份前完成。 */
public final class PaneService extends IPanes.Stub {
    // 内置进程和 Shizuku 都可能在覆盖安装后继续运行。修改服务实现时同步更新两者。
    static final int PROTOCOL_VERSION = 7;
    static final int SHIZUKU_VERSION = 12;
    static final int CAP_DISPLAY = 1, CAP_INPUT = 2, CAP_TASK = 4, CAP_LAUNCH = 8;
    private static final int INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH = 2;
    private final int owner;
    private final PaneDisplays displays;
    private final PaneTasks tasks;
    private Object input;
    private Method inject, displayId;
    private int capabilities;
    private String capabilityMessage;

    public PaneService(Context context) {
        owner = context.getApplicationInfo().uid;
        displays = new PaneDisplays(context);
        tasks = new PaneTasks(displays, owner / 100000, context.getPackageName());
    }

    private void checkCaller() {
        if (Binder.getCallingUid() != owner) throw new SecurityException("只接受行屏应用调用");
    }

    private static boolean hasSlot(int slot) {
        return slot >= 0 && slot < PaneDisplays.PANEL_COUNT;
    }

    private boolean ensureInput() throws ReflectiveOperationException {
        if (inject == null || input == null) {
            Class<?> type = Class.forName(Build.VERSION.SDK_INT >= 34
                    ? "android.hardware.input.InputManagerGlobal" : "android.hardware.input.InputManager");
            input = type.getMethod("getInstance").invoke(null);
            displayId = InputEvent.class.getMethod("setDisplayId", int.class);
            inject = type.getMethod("injectInputEvent", InputEvent.class, int.class);
        }
        return input != null;
    }

    private void probeCapabilities() {
        int mask = CAP_DISPLAY;
        String detail = "虚拟屏可用";
        try {
            if (ensureInput()) mask |= CAP_INPUT;
            else detail += "，输入注入不可用";
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            detail += "，输入注入不可用";
        }
        try {
            PaneTaskManager.connect();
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
        return displays.status(capabilityMessage);
    }

    @Override public synchronized int attach(int slot, Surface surface, int width, int height, int dpi) {
        checkCaller();
        if (!hasSlot(slot)) {
            if (surface != null) surface.release();
            return Display.INVALID_DISPLAY;
        }
        return attachDisplay(slot, surface, width, height, dpi);
    }

    @Override public synchronized int attachDesktop(Surface surface, int width, int height, int dpi) {
        checkCaller();
        return attachDisplay(PaneDisplays.DESKTOP_SLOT, surface, width, height, dpi);
    }

    private int attachDisplay(int slot, Surface surface, int width, int height, int dpi) {
        if (surface == null) return Display.INVALID_DISPLAY;
        long identity = Binder.clearCallingIdentity();
        try {
            if (capabilities == 0) probeCapabilities();
            return displays.attach(slot, surface, width, height, dpi);
        } finally {
            Binder.restoreCallingIdentity(identity);
            surface.release();
        }
    }

    @Override public synchronized void detach(int slot) {
        checkCaller();
        if (hasSlot(slot)) displays.detach(slot);
    }

    @Override public synchronized void detachDesktop() {
        checkCaller();
        displays.release(PaneDisplays.DESKTOP_SLOT);
    }

    @Override public void background(int slot) {
        checkCaller();
        if (!hasSlot(slot)) return;
        long identity = Binder.clearCallingIdentity();
        try { tasks.background(slot); }
        finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override public boolean launch(int slot, String name) {
        checkCaller();
        if (!hasSlot(slot) || name == null) return false;
        ComponentName component = ComponentName.unflattenFromString(name);
        if (component == null) return false;
        long identity = Binder.clearCallingIdentity();
        try { return tasks.launch(slot, component); }
        finally { Binder.restoreCallingIdentity(identity); }
    }

    private boolean dispatch(int slot, InputEvent event) {
        int destination = displays.displayId(slot);
        if (destination <= Display.DEFAULT_DISPLAY) return false;
        long identity = Binder.clearCallingIdentity();
        try {
            if (!ensureInput()) return false;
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
        if (motion == null) return false;
        try { return hasSlot(slot) && dispatch(slot, motion); }
        finally { motion.recycle(); }
    }

    @Override public synchronized boolean key(int slot, int code) {
        checkCaller();
        if (!hasSlot(slot)) return false;
        if (code != KeyEvent.KEYCODE_BACK && code != KeyEvent.KEYCODE_PASTE) return false;
        long time = SystemClock.uptimeMillis();
        return dispatch(slot, new KeyEvent(time, time, KeyEvent.ACTION_DOWN, code, 0))
                && dispatch(slot, new KeyEvent(time, time, KeyEvent.ACTION_UP, code, 0));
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
        try { return tasks.candidates(visibleOnly); }
        finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override public synchronized boolean move(int slot, String task) {
        checkCaller();
        if (!hasSlot(slot) || task == null) return false;
        long identity = Binder.clearCallingIdentity();
        try { return tasks.move(slot, task); }
        finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override public synchronized void releaseAll() {
        checkCaller();
        displays.releaseAll();
    }

    // EmbeddedPaneMain 与本类可能由不同 ClassLoader 加载，此方法仅用于同进程回收。
    public synchronized void releaseAfterDisconnect() {
        if (Binder.getCallingUid() != Process.myUid()) throw new SecurityException("仅接受进程内调用");
        displays.releaseAll();
    }

    @Override public synchronized void destroy() {
        int caller = Binder.getCallingUid();
        if (caller != owner && caller != Process.myUid() && caller != 0 && caller != Process.SHELL_UID) return;
        displays.releaseAll();
        System.exit(0);
    }
}
