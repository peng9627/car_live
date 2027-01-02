package dev.carlive;

import android.annotation.SuppressLint;
import android.app.TaskInfo;
import android.content.ComponentName;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** 仅在副屏服务中使用。普通应用的 ActivityManager 无法管理其他包的根任务。 */
final class PaneTaskManager {
    private static final int RESIZE_MODE_USER_FORCED = 3;
    private static final int RESIZE_MODE_FORCE_RESIZEABLE = 4;
    private static final int ACTIVITY_TYPE_STANDARD = 1;
    private final Class<?> serviceType;
    private final Object service;

    private PaneTaskManager(Class<?> serviceType, Object service) {
        this.serviceType = serviceType;
        this.service = service;
    }

    @SuppressLint("PrivateApi")
    static PaneTaskManager connect() throws ReflectiveOperationException {
        Class<?> type = Class.forName("android.app.IActivityTaskManager");
        Object service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
        if (!type.isInstance(service)) throw new IllegalStateException("任务服务不可用");
        return new PaneTaskManager(type, service);
    }

    // 部分系统只有全局列表。调用方始终再按用户、任务类型和目标显示过滤。
    static List<?> roots(Class<?> type, Object service, int display) throws ReflectiveOperationException {
        if (display >= 0) {
            try {
                return (List<?>) type.getMethod("getAllRootTaskInfosOnDisplay", int.class)
                        .invoke(service, display);
            } catch (NoSuchMethodException unavailable) {
                // 仅在该签名不存在时回退，系统明确拒绝访问时不再尝试。
            }
        }
        return (List<?>) type.getMethod("getAllRootTaskInfos").invoke(service);
    }

    static boolean isStandardTask(Object root, int display, int user) throws ReflectiveOperationException {
        Class<?> info = root.getClass();
        if (display >= 0 && info.getField("displayId").getInt(root) != display) return false;
        if (info.getField("userId").getInt(root) != user
                || info.getField("topActivityType").getInt(root) != ACTIVITY_TYPE_STANDARD) return false;
        try {
            int[] users = (int[]) info.getField("childTaskUserIds").get(root);
            if (users != null) {
                for (int child : users) if (child != user) return false;
            }
        } catch (NoSuchFieldException unavailable) {
            // 旧系统只能核对根任务的用户。
        }
        return true;
    }

    static boolean isPaneTask(Object root, int display, int user) throws ReflectiveOperationException {
        return display > Display.DEFAULT_DISPLAY && isStandardTask(root, display, user);
    }

    private static ComponentName component(TaskInfo task) {
        return task.topActivity != null ? task.topActivity : task.baseActivity;
    }

    List<Integer> backgroundTasks(int display, int user, String ownPackage, String keepPackage)
            throws ReflectiveOperationException {
        List<Integer> ids = new ArrayList<>();
        List<?> roots = roots(serviceType, service, display);
        if (roots == null) return ids;
        for (Object root : roots) {
            if (!(root instanceof TaskInfo task) || !isPaneTask(task, display, user)) continue;
            ComponentName name = component(task);
            if (name == null || ownPackage.equals(name.getPackageName())) continue;
            if (!name.getPackageName().equals(keepPackage)) ids.add(task.taskId);
        }
        return ids;
    }

    Integer findTaskId(ComponentName target, int display, int user) throws ReflectiveOperationException {
        List<?> roots = roots(serviceType, service, display);
        if (roots == null) return null;
        for (Object root : roots) {
            if (!(root instanceof TaskInfo task) || !isStandardTask(task, display, user)) continue;
            ComponentName name = component(task);
            if (name != null && target.getPackageName().equals(name.getPackageName())) return task.taskId;
        }
        return null;
    }

    private static boolean visible(TaskInfo task) throws ReflectiveOperationException {
        if (Build.VERSION.SDK_INT >= 32) return task.isVisible();
        return task.getClass().getField("visible").getBoolean(task);
    }

    String[] candidates(int user, String ownPackage, boolean visibleOnly) throws ReflectiveOperationException {
        List<String> candidates = new ArrayList<>();
        List<?> roots = roots(serviceType, service, -1);
        if (roots == null) return new String[0];
        for (Object root : roots) {
            if (!(root instanceof TaskInfo task) || !isStandardTask(task, Display.DEFAULT_DISPLAY, user)
                    || (visibleOnly && !visible(task))) continue;
            int[] children = (int[]) root.getClass().getField("childTaskIds").get(root);
            if (children != null && children.length > 1) continue;
            ComponentName top = task.topActivity;
            if (top != null && !top.getPackageName().equals(ownPackage)) {
                candidates.add(task.taskId + ":" + top.getPackageName());
            }
        }
        return candidates.toArray(new String[0]);
    }

    void move(int id, int display) throws ReflectiveOperationException {
        serviceType.getMethod("moveRootTaskToDisplay", int.class, int.class).invoke(service, id, display);
    }

    void resize(int taskId, int width, int height) {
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
    }

    boolean moveTaskToBack(int taskId) throws ReflectiveOperationException {
        return moveTaskToBack(serviceType, service, taskId);
    }

    // 系统可能不支持退后台。不能用删除任务或停止整包代替，任务可能来自手机。
    static boolean moveTaskToBack(Class<?> serviceType, Object service, int taskId)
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
                Object third = parameters[2] == boolean.class ? Boolean.FALSE : null;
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

    boolean startHomeOnDisplay(int userId, int display) throws ReflectiveOperationException {
        String reason = "CarLive-background";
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

    private static boolean invokeTaskMethod(Method method, Object service, Object... arguments)
            throws ReflectiveOperationException {
        try {
            Object result = method.invoke(service, arguments);
            return method.getReturnType() == void.class || Boolean.TRUE.equals(result);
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
}
