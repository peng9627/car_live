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
import android.os.Process;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class PaneService extends IPanes.Stub {
    private final VirtualDisplay[] displays = new VirtualDisplay[2];
    private final Context context;
    private final int owner;
    private final ComponentName[] activeComponents = new ComponentName[2];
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
    private record TaskEntry(int id, String packageName) { }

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

    private static boolean hasSlot(int slot) { return slot >= 0 && slot < 2; }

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
        if (capabilities == 0) probeCapabilities();
        long identity = Binder.clearCallingIdentity();
        try {
            if (width < 120 || height < 120 || width > 4096 || height > 2160 || dpi < 100 || dpi > 480) return -1;
            VirtualDisplay existing = displays[slot];
            if (existing != null) {
                existing.resize(width, height, dpi);
                existing.setSurface(surface);
                forceDisplayFullscreen(existing.getDisplay().getDisplayId());
                return existing.getDisplay().getDisplayId();
            }
            DisplayManager manager = manager();
            // 独立桌面不是演示屏。声明 PRESENTATION 会让部分应用另建外屏 Presentation 窗口，
            // 滑动后可能只剩视频层，应用控件和触控焦点会丢失。
            int base = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
            // AOSP 的独立焦点、显示组与触摸标记在厂商系统上可能被拒绝，依次减少可选标记。
            int keyguard = 1 << 5, touch = 1 << 6, rotates = 1 << 7, trusted = 1 << 10,
                    group = 1 << 11, alwaysUnlocked = 1 << 12, focus = 1 << 14;
            int[] options = {keyguard | touch | rotates | trusted | group | alwaysUnlocked | focus,
                    keyguard | touch | rotates | trusted | group | alwaysUnlocked,
                    keyguard | touch | rotates | trusted | group, keyguard | touch | rotates | trusted,
                    keyguard | touch | rotates, keyguard | touch, touch, 0};
            for (int extra : options) {
                try {
                    VirtualDisplay created = manager.createVirtualDisplay("CarLive-" + slot,
                            width, height, dpi, surface, base | extra);
                    if (created != null) {
                        displays[slot] = created;
                        forceDisplayFullscreen(created.getDisplay().getDisplayId());
                        preferLocalKeyboard(created.getDisplay().getDisplayId());
                        return created.getDisplay().getDisplayId();
                    }
                } catch (SecurityException | IllegalArgumentException refused) {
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
        if (launchActivity(component, destination, true)) {
            normalizeTask(component, destination, size.x, size.y);
            activeComponents[slot] = component;
            return true;
        }
        if (!launchActivity(component, destination, false)) return false;
        normalizeTask(component, destination, size.x, size.y);
        activeComponents[slot] = component;
        return true;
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
                if (taskId == null) {
                    taskId = findTaskId(serviceType, service, component, -1);
                    if (taskId != null) {
                        try {
                            serviceType.getMethod("moveRootTaskToDisplay", int.class, int.class)
                                    .invoke(service, taskId, display);
                        } catch (ReflectiveOperationException | RuntimeException unavailable) {
                            android.util.Log.d("CarLive", "应用任务迁移到副屏失败: "
                                    + unavailable.getClass().getSimpleName());
                        }
                    }
                }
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

    private boolean launchActivity(ComponentName component, int display, boolean freeform) {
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
        for (int slot = 0; slot < displays.length; slot++) {
            if (displays[slot] != null) displays[slot].release();
            displays[slot] = null;
        }
    }

    @Override public synchronized void destroy() {
        int caller = Binder.getCallingUid();
        if (caller != owner && caller != Process.myUid() && caller != 0 && caller != Process.SHELL_UID) return;
        release();
        System.exit(0);
    }
}
