package dev.carlive;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class PaneService extends IPanes.Stub {
    private final VirtualDisplay[] displays = new VirtualDisplay[2];
    private final Context context;
    private final int owner;
    private Object input;
    private Method inject, displayId;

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

    @Override public synchronized int attach(int slot, Surface surface, int width, int height, int dpi) {
        checkCaller();
        if (surface == null) return -1;
        long identity = Binder.clearCallingIdentity();
        try {
            if (width < 120 || height < 120 || width > 4096 || height > 2160 || dpi < 100 || dpi > 480) return -1;
            VirtualDisplay existing = displays[slot];
            if (existing != null) {
                existing.resize(width, height, dpi);
                existing.setSurface(surface);
                return existing.getDisplay().getDisplayId();
            }
            DisplayManager manager = manager();
            int base = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
            // AOSP 的独立焦点、显示组与触摸标记在厂商系统上可能被拒绝，依次减少可选标记。
            int touch = 1 << 6, trusted = 1 << 10, group = 1 << 11, focus = 1 << 14;
            int[] options = {touch | trusted | group | focus, touch | trusted | group, touch | trusted, touch, 0};
            for (int extra : options) {
                try {
                    VirtualDisplay created = manager.createVirtualDisplay("CarLive-" + slot,
                            width, height, dpi, surface, base | extra);
                    if (created != null) {
                        displays[slot] = created;
                        preferLocalKeyboard(created.getDisplay().getDisplayId());
                        return created.getDisplay().getDisplayId();
                    }
                } catch (SecurityException | IllegalArgumentException ignored) { }
            }
        } catch (Exception ignored) {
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
        } catch (ReflectiveOperationException | RuntimeException ignored) { }
    }

    @Override public synchronized void detach(int slot) {
        checkCaller();
        if (displays[slot] != null) displays[slot].setSurface(null);
    }

    @Override public boolean launch(int slot, String name) {
        checkCaller();
        ComponentName component = ComponentName.unflattenFromString(name);
        int destination;
        synchronized (this) {
            if (component == null || displays[slot] == null) return false;
            destination = displays[slot].getDisplay().getDisplayId();
        }
        try {
            java.lang.Process start = new ProcessBuilder("/system/bin/am", "start", "--user", "current",
                    "--display", String.valueOf(destination), "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER", "-n", component.flattenToString())
                    .redirectErrorStream(true).start();
            if (!start.waitFor(6, TimeUnit.SECONDS)) {
                start.destroy();
                return false;
            }
            try (java.io.BufferedReader result = new java.io.BufferedReader(
                    new java.io.InputStreamReader(start.getInputStream()))) {
                String line;
                while ((line = result.readLine()) != null) {
                    if (line.contains("Error") || line.contains("Exception")) return false;
                }
            }
            return start.exitValue() == 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean dispatch(int slot, InputEvent event) {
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
            return Boolean.TRUE.equals(inject.invoke(input, event, 0));
        } catch (ReflectiveOperationException | RuntimeException refused) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override public synchronized boolean touch(int slot, MotionEvent motion) {
        checkCaller();
        if (motion == null) return false;
        try { return dispatch(slot, motion); } finally { motion.recycle(); }
    }

    @Override public synchronized boolean key(int slot, int code) {
        checkCaller();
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
        } catch (Exception ignored) { }
        finally { Binder.restoreCallingIdentity(identity); }
        return candidates.toArray(new String[0]);
    }

    @Override public synchronized boolean move(int slot, String task) {
        checkCaller();
        if (displays[slot] == null || !Arrays.asList(recent()).contains(task)) return false;
        long identity = Binder.clearCallingIdentity();
        try {
            int id = Integer.parseInt(task.substring(0, task.indexOf(':')));
            Class.forName("android.app.IActivityTaskManager")
                    .getMethod("moveRootTaskToDisplay", int.class, int.class)
                    .invoke(tasks(), id, displays[slot].getDisplay().getDisplayId());
            return true;
        } catch (Exception rejected) {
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
        for (int slot = 0; slot < displays.length; slot++) {
            if (displays[slot] != null) displays[slot].release();
            displays[slot] = null;
        }
    }

    @Override public synchronized void destroy() {
        int caller = Binder.getCallingUid();
        if (caller != owner && caller != Process.myUid() && caller != 0) return;
        release();
        System.exit(0);
    }
}
