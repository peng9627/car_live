package dev.carlive;

import android.content.ComponentName;
import android.graphics.Point;
import android.os.SystemClock;
import android.view.Display;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 启动和迁移任务，慢操作前重新确认原副屏仍然绑定。 */
final class PaneTasks {
    private static final int WINDOWING_MODE_FREEFORM = 5;
    private final PaneDisplays displays;
    private final int user;
    private final String ownPackage;

    PaneTasks(PaneDisplays displays, int user, String ownPackage) {
        this.displays = displays;
        this.user = user;
        this.ownPackage = ownPackage;
    }

    String[] candidates(boolean visibleOnly) {
        try {
            return PaneTaskManager.connect().candidates(user, ownPackage, visibleOnly);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.w("CarLive", "读取任务列表失败: " + unavailable.getClass().getSimpleName());
            return new String[0];
        }
    }

    boolean move(int slot, String task) {
        int display = displays.displayId(slot);
        if (display <= Display.DEFAULT_DISPLAY) return false;
        try {
            PaneTaskManager manager = PaneTaskManager.connect();
            if (!Arrays.asList(manager.candidates(user, ownPackage, false)).contains(task)) return false;
            int id = Integer.parseInt(task.substring(0, task.indexOf(':')));
            if (!displays.current(slot, display)) return false;
            manager.move(id, display);
            return true;
        } catch (ReflectiveOperationException | RuntimeException rejected) {
            android.util.Log.w("CarLive", "任务迁移被拒绝: " + rejected.getClass().getSimpleName());
            return false;
        }
    }

    void background(int slot) {
        int display = displays.displayId(slot);
        if (display > Display.DEFAULT_DISPLAY) background(slot, display, null);
    }

    private void background(int slot, int display, String keepPackage) {
        try {
            PaneTaskManager manager = PaneTaskManager.connect();
            List<Integer> ids = manager.backgroundTasks(display, user, ownPackage, keepPackage);
            if (ids.isEmpty()) return;
            for (int id : ids) {
                if (!displays.current(slot, display)) return;
                manager.moveTaskToBack(id);
            }
            if (keepPackage != null || !displays.current(slot, display)) return;
            if (!manager.startHomeOnDisplay(user, display) && displays.current(slot, display)
                    && !startActivity(display, null, false, false)) {
                android.util.Log.d("CarLive", "副屏没有可启动的主页 display=" + display);
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "应用任务移到后台失败: "
                    + unavailable.getClass().getSimpleName(), unavailable);
        }
    }

    boolean launch(int slot, ComponentName component) {
        Point size = new Point();
        int display = displays.measure(slot, size);
        if (display <= Display.DEFAULT_DISPLAY) return false;
        background(slot, display, component.getPackageName());
        boolean freshTask = false;
        try {
            PaneTaskManager manager = PaneTaskManager.connect();
            freshTask = manager.findTaskId(component, display, user) == null
                    && manager.findTaskId(component, -1, user) != null;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "读取副屏任务失败: " + unavailable.getClass().getSimpleName());
        }
        if (!displays.current(slot, display)) return false;
        if (!startActivity(display, component, true, freshTask)) {
            if (!displays.current(slot, display)) return false;
            if (!startActivity(display, component, false, freshTask)) return false;
        }
        normalizeTask(slot, component, display, size);
        return true;
    }

    private void normalizeTask(int slot, ComponentName component, int display, Point size) {
        try {
            PaneTaskManager manager = PaneTaskManager.connect();
            for (int attempt = 0; attempt < 60; attempt++) {
                if (!displays.current(slot, display)) return;
                Integer taskId = manager.findTaskId(component, display, user);
                if (taskId != null) {
                    if (displays.current(slot, display)) manager.resize(taskId, size.x, size.y);
                    return;
                }
                SystemClock.sleep(100);
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "读取应用任务失败: " + unavailable.getClass().getSimpleName());
        }
    }

    // 绑定服务所属用户。即使切换了系统前台用户，也不可将旧请求送到另一用户的任务栈。
    static List<String> command(int user, int display, String component, boolean freeform, boolean freshTask) {
        List<String> args = new ArrayList<>(Arrays.asList("/system/bin/am", "start", "--user",
                String.valueOf(user), "--display", String.valueOf(display)));
        if (component == null) args.add("--activity-new-task");
        if (freeform) {
            args.add("--windowingMode");
            args.add(String.valueOf(WINDOWING_MODE_FREEFORM));
            args.add("--activityType");
            args.add("1");
        }
        if (freshTask) args.add("--activity-multiple-task");
        args.add("-a");
        args.add("android.intent.action.MAIN");
        args.add("-c");
        if (component == null) {
            args.add("android.intent.category.HOME");
        } else {
            args.add("android.intent.category.LAUNCHER");
            args.add("-n");
            args.add(component);
        }
        return args;
    }

    private boolean startActivity(int display, ComponentName component, boolean freeform, boolean freshTask) {
        String target = component == null ? null : component.flattenToString();
        Process start = null;
        try {
            start = new ProcessBuilder(command(user, display, target, freeform, freshTask))
                    .redirectErrorStream(true).start();
            if (!start.waitFor(component == null ? 4 : 6, TimeUnit.SECONDS)) return false;
            try (BufferedReader result = new BufferedReader(new InputStreamReader(start.getInputStream()))) {
                String line;
                while ((line = result.readLine()) != null) {
                    if (line.contains("Error") || line.contains("Exception")
                            || line.contains("unable to resolve")) return false;
                }
            }
            return start.exitValue() == 0;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException failed) {
            android.util.Log.w("CarLive", "副屏应用启动失败", failed);
            return false;
        } finally {
            if (start != null && start.isAlive()) start.destroy();
        }
    }
}
