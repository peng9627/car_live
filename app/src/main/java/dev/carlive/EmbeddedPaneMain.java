package dev.carlive;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.AttributionSource;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import android.os.UserHandle;
import android.util.Log;

import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class EmbeddedPaneMain {
    private static final String TAG = "CarLiveEmbedded";
    private static final String PACKAGE = "dev.carlive";
    private static final String AUTHORITY = "dev.carlive.embedded";

    private static IBinder serviceBinder;
    private static Context appContext;

    private EmbeddedPaneMain() { }

    public static void main(String[] args) {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        try {
            int userId = userId(args);
            appContext = packageContext(userId);
            Class<?> paneClass = appContext.getClassLoader().loadClass("dev.carlive.PaneService");
            Object pane = paneClass.getConstructor(Context.class).newInstance(appContext);
            if (!(pane instanceof IBinder)) {
                throw new IllegalStateException("PaneService 没有实现 IBinder");
            }
            serviceBinder = (IBinder) pane;
            AckLink initial = deliver(userId, true);
            if (initial == null) {
                Log.w(TAG, "暂时无法连接行屏应用，等待行屏打开后重试");
            }
            watchAppProcess(userId, initial);
            Log.i(TAG, "内置副屏服务已启动");
            Looper.loop();
        } catch (Throwable failure) {
            Log.e(TAG, "内置副屏服务启动失败", failure);
            System.exit(1);
        }
    }

    private static AckLink deliver(int userId, boolean retry) {
        int attempts = retry ? 3 : 1;
        for (int attempt = 0; attempt < attempts; attempt++) {
            boolean sent = false;
            try (ExternalProvider connection = ExternalProvider.acquire(userId)) {
                Object provider = connection.provider();
                if (provider == null) throw new IllegalStateException("桥接服务没有返回 provider");
                Bundle extras = new Bundle();
                extras.putBinder(EmbeddedBridgeProvider.EXTRA_BINDER, serviceBinder);
                extras.putInt(EmbeddedBridgeProvider.EXTRA_PROTOCOL, PaneService.PROTOCOL_VERSION);
                sent = true;
                Bundle reply = callProvider(provider, extras);
                if (reply == null || !reply.getBoolean(EmbeddedBridgeProvider.EXTRA_OK, false)) {
                    throw new IllegalStateException("行屏应用没有接受副屏服务");
                }
                IBinder ack = reply.getBinder(EmbeddedBridgeProvider.EXTRA_ACK);
                if (ack == null || !ack.isBinderAlive()) {
                    throw new IllegalStateException("行屏应用没有返回确认通道");
                }
                return new AckLink(ack);
            } catch (Throwable failure) {
                // 应用可能在接收服务后、注册死亡通知前退出。
                if (sent) releaseAfterDisconnect(serviceBinder);
                Log.w(TAG, "交付副屏服务失败，第 " + (attempt + 1) + " 次", failure);
            }
            if (attempt + 1 < attempts) pause(400L);
        }
        return null;
    }

    private static void watchAppProcess(int userId, AckLink initial) {
        Thread watcher = new Thread(() -> {
            // 只有此线程负责释放旧会话与重新交付，延迟到达的死亡通知只影响旧连接。
            AckLink link = initial;
            while (true) {
                if (link != null) {
                    link.awaitDisconnectAndRelease(serviceBinder);
                    link = null;
                    Log.i(TAG, "行屏应用已退出，等待重新打开");
                }
                if (appProcessRunning()) link = deliver(userId, false);
                if (link != null) {
                    Log.i(TAG, "行屏应用已重新打开，内置副屏服务已重新连接");
                } else {
                    pause(1_000L);
                }
            }
        }, "CarLive-app-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void releaseAfterDisconnect(IBinder pane) {
        try {
            // PaneService 由应用的 ClassLoader 加载，直接调用其本进程清理方法。
            pane.getClass().getMethod("releaseAfterDisconnect").invoke(pane);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            Log.w(TAG, "行屏退出后释放副屏失败", failure);
        }
    }

    private static boolean appProcessRunning() {
        try {
            ActivityManager manager = appContext.getSystemService(ActivityManager.class);
            List<ActivityManager.RunningAppProcessInfo> processes = manager == null
                    ? null : manager.getRunningAppProcesses();
            if (processes != null) {
                boolean sawOtherUid = false;
                for (ActivityManager.RunningAppProcessInfo info : processes) {
                    if (info.uid != Process.myUid()) sawOtherUid = true;
                    if (PACKAGE.equals(info.processName) || info.processName.startsWith(PACKAGE + ":")) {
                        return true;
                    }
                }
                if (sawOtherUid) return false;
            }
        } catch (RuntimeException ignored) { }
        return procRunning();
    }

    private static boolean procRunning() {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return false;
        byte[] buffer = new byte[64];
        for (File entry : entries) {
            String name = entry.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            try (FileInputStream input = new FileInputStream(new File(entry, "cmdline"))) {
                int read = input.read(buffer);
                if (read <= 0) continue;
                int end = 0;
                while (end < read && buffer[end] != 0) end++;
                String processName = new String(buffer, 0, end, StandardCharsets.UTF_8);
                if (PACKAGE.equals(processName) || processName.startsWith(PACKAGE + ":")) return true;
            } catch (IOException | SecurityException ignored) { }
        }
        return false;
    }

    // app_process 没有应用进程的 ActivityThread 令牌，需要使用外部 Provider 接口。
    // 获取后即使读取 holder 或交付失败，也通过同一个管理器释放对应用户的引用。
    private record ExternalProvider(Class<?> type, Object manager, int userId, Object holder)
            implements AutoCloseable {
        @SuppressLint("PrivateApi")
        static ExternalProvider acquire(int userId) throws ReflectiveOperationException {
            Class<?> type = Class.forName("android.app.IActivityManager");
            Object manager = ActivityManager.class.getMethod("getService").invoke(null);
            if (!type.isInstance(manager)) throw new IllegalStateException("无法访问 ActivityManager 服务");
            Method acquire = type.getMethod("getContentProviderExternal", String.class, int.class,
                    IBinder.class, String.class);
            Object holder = acquire.invoke(manager, AUTHORITY, userId, null, AUTHORITY);
            if (holder == null) throw new IllegalStateException("无法访问行屏的桥接服务");
            return new ExternalProvider(type, manager, userId, holder);
        }

        Object provider() throws ReflectiveOperationException {
            return holder.getClass().getField("provider").get(holder);
        }

        @Override public void close() {
            try {
                try {
                    type.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                            .invoke(manager, AUTHORITY, null, userId);
                } catch (NoSuchMethodException olderPlatform) {
                    type.getMethod("removeContentProviderExternal", String.class, IBinder.class)
                            .invoke(manager, AUTHORITY, null);
                }
            } catch (ReflectiveOperationException | RuntimeException failure) {
                Log.w(TAG, "释放桥接 ContentProvider 失败", failure);
            }
        }
    }

    // 外部 Provider 的 Binder 调用按 Android 12 前后两种签名适配，失败交由 deliver 重试。
    @SuppressLint("PrivateApi")
    private static Bundle callProvider(Object provider, Bundle extras) throws Exception {
        Class<?> api = Class.forName("android.content.IContentProvider");
        if (Build.VERSION.SDK_INT >= 31) {
            return Api31.call(api, provider, extras);
        }
        Method call = api.getMethod("call", String.class, String.class, String.class,
                String.class, String.class, Bundle.class);
        return (Bundle) call.invoke(provider, null, null, AUTHORITY,
                EmbeddedBridgeProvider.METHOD_INSTALL, null, extras);
    }

    private static final class Api31 {
        private Api31() { }

        @RequiresApi(Build.VERSION_CODES.S)
        static Bundle call(Class<?> api, Object provider, Bundle extras) throws Exception {
            Object source = new AttributionSource.Builder(Process.myUid())
                    .setAttributionTag(null)
                    .setPackageName(null)
                    .build();
            Method call = api.getMethod("call", AttributionSource.class, String.class,
                    String.class, String.class, Bundle.class);
            return (Bundle) call.invoke(provider, source, AUTHORITY,
                    EmbeddedBridgeProvider.METHOD_INSTALL, null, extras);
        }
    }

    // 独立的 app_process 无 Application，无法通过 getApplicationContext 初始化。
    // 缺少系统入口时结束这个辅助进程，手机端仍能使用普通桌面。
    @SuppressLint("PrivateApi")
    private static Context packageContext(int userId) throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        Context system = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        int flags = Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY;
        try {
            Class<?> userHandle = UserHandle.class;
            Object user = userHandle.getMethod("of", int.class).invoke(null, userId);
            Method create = system.getClass().getMethod("createPackageContextAsUser",
                    String.class, int.class, userHandle);
            return (Context) create.invoke(system, PACKAGE, flags, user);
        } catch (ReflectiveOperationException unavailable) {
            Log.w(TAG, "无法创建指定用户上下文，回退到当前上下文", unavailable);
            return system.createPackageContext(PACKAGE, flags);
        }
    }

    private static int userId(String[] args) {
        for (String arg : args) {
            if (!arg.startsWith("--user=")) continue;
            try { return Integer.parseInt(arg.substring(7)); }
            catch (NumberFormatException ignored) { }
        }
        try {
            Object value = ActivityManager.class
                    .getMethod("getCurrentUser").invoke(null);
            if (value instanceof Integer) return (Integer) value;
        } catch (ReflectiveOperationException | RuntimeException ignored) { }
        return 0;
    }

    private static void pause(long millis) {
        try { Thread.sleep(millis); }
        catch (InterruptedException ignored) { }
    }

    static final class AckLink implements IBinder.DeathRecipient {
        private final IBinder binder;
        private boolean dead;

        AckLink(IBinder binder) throws RemoteException {
            this.binder = binder;
            binder.linkToDeath(this, 0);
        }

        void awaitDisconnectAndRelease(IBinder pane) {
            synchronized (this) {
                while (!dead && binder.isBinderAlive()) {
                    try { wait(15_000L); }
                    catch (InterruptedException ignored) { }
                }
            }
            releaseAfterDisconnect(pane);
        }

        @Override public synchronized void binderDied() {
            dead = true;
            notifyAll();
        }
    }
}
