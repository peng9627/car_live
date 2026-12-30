package dev.carlive;

import android.app.ActivityManager;
import android.content.AttributionSource;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class EmbeddedPaneMain {
    private static final String TAG = "CarLiveEmbedded";
    private static final String PACKAGE = "dev.carlive";
    private static final String AUTHORITY = "dev.carlive.embedded";
    private static final Object DELIVERY_LOCK = new Object();

    private static IBinder serviceBinder;
    private static IBinder ackBinder;
    private static AckLink ackLink;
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
            if (!deliver(userId, true)) {
                Log.w(TAG, "暂时无法连接行屏应用，等待行屏打开后重试");
            }
            watchAppProcess(userId);
            Log.i(TAG, "内置副屏服务已启动");
            Looper.loop();
        } catch (Throwable failure) {
            Log.e(TAG, "内置副屏服务启动失败", failure);
            System.exit(1);
        }
    }

    private static boolean deliver(int userId, boolean retry) {
        synchronized (DELIVERY_LOCK) {
            if (ackBinder != null && ackBinder.isBinderAlive()) return true;
            int attempts = retry ? 3 : 1;
            for (int attempt = 0; attempt < attempts; attempt++) {
                boolean acquired = false;
                try {
                    Object manager = activityManager();
                    Object holder = getContentProviderExternal(manager, userId);
                    if (holder == null) throw new IllegalStateException("无法访问行屏的桥接服务");
                    acquired = true;
                    Object provider = provider(holder);
                    if (provider == null) throw new IllegalStateException("桥接服务没有返回 provider");
                    Bundle extras = new Bundle();
                    extras.putBinder(EmbeddedBridgeProvider.EXTRA_BINDER, serviceBinder);
                    extras.putInt(EmbeddedBridgeProvider.EXTRA_PROTOCOL,
                            PaneService.PROTOCOL_VERSION);
                    Bundle reply = callProvider(provider, extras);
                    if (reply == null || !reply.getBoolean(EmbeddedBridgeProvider.EXTRA_OK, false)) {
                        throw new IllegalStateException("行屏应用没有接受副屏服务");
                    }
                    IBinder ack = reply.getBinder(EmbeddedBridgeProvider.EXTRA_ACK);
                    if (ack == null || !ack.isBinderAlive()) {
                        throw new IllegalStateException("行屏应用没有返回确认通道");
                    }
                    AckLink link = new AckLink(ack);
                    try {
                        ack.linkToDeath(link, 0);
                    } catch (RemoteException dead) {
                        throw new IllegalStateException("行屏应用已退出", dead);
                    }
                    AckLink previous = ackLink;
                    ackBinder = ack;
                    ackLink = link;
                    if (previous != null && previous.binder != ack) {
                        try { previous.binder.unlinkToDeath(previous, 0); }
                        catch (RuntimeException ignored) { }
                    }
                    DELIVERY_LOCK.notifyAll();
                    return true;
                } catch (Throwable failure) {
                    Log.w(TAG, "交付副屏服务失败，第 " + (attempt + 1) + " 次", failure);
                } finally {
                    if (acquired) removeContentProviderExternal(userId);
                }
                if (attempt + 1 < attempts) pause(400L);
            }
            return false;
        }
    }

    private static void watchAppProcess(int userId) {
        Thread watcher = new Thread(() -> {
            while (true) {
                synchronized (DELIVERY_LOCK) {
                    while (ackBinder != null && ackBinder.isBinderAlive()) {
                        try { DELIVERY_LOCK.wait(15_000L); }
                        catch (InterruptedException ignored) { }
                    }
                    if (ackBinder != null) {
                        ackBinder = null;
                        ackLink = null;
                    }
                }
                if (appProcessRunning() && deliver(userId, false)) {
                    Log.i(TAG, "行屏应用已重新打开，内置副屏服务已重新连接");
                    continue;
                }
                pause(1_000L);
            }
        }, "CarLive-app-watch");
        watcher.setDaemon(true);
        watcher.start();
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

    private static Object activityManager() throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "activity");
        if (binder == null) throw new IllegalStateException("无法访问 ActivityManager 服务");
        return Class.forName("android.app.IActivityManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static Object getContentProviderExternal(Object manager, int userId) throws Exception {
        Method method = Class.forName("android.app.IActivityManager").getMethod(
                "getContentProviderExternal", String.class, int.class, IBinder.class, String.class);
        return method.invoke(manager, AUTHORITY, userId, null, AUTHORITY);
    }

    private static Object provider(Object holder) throws Exception {
        Field field = Class.forName("android.app.ContentProviderHolder").getField("provider");
        return field.get(holder);
    }

    private static void removeContentProviderExternal(int userId) {
        try {
            Object manager = activityManager();
            Class<?> api = Class.forName("android.app.IActivityManager");
            try {
                Method method = api.getMethod("removeContentProviderExternalAsUser",
                        String.class, IBinder.class, int.class);
                method.invoke(manager, AUTHORITY, null, userId);
            } catch (NoSuchMethodException unavailable) {
                Method method = api.getMethod("removeContentProviderExternal",
                        String.class, IBinder.class);
                method.invoke(manager, AUTHORITY, null);
            }
        } catch (Throwable failure) {
            Log.w(TAG, "释放桥接 ContentProvider 失败", failure);
        }
    }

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

    private static Context packageContext(int userId) throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread;
        try {
            thread = activityThread.getMethod("systemMain").invoke(null);
        } catch (NoSuchMethodException unavailable) {
            thread = activityThread.getDeclaredMethod("systemMain").invoke(null);
        }
        Context system = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        int flags = Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY;
        try {
            Class<?> userHandle = Class.forName("android.os.UserHandle");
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
            Object value = Class.forName("android.app.ActivityManager")
                    .getMethod("getCurrentUser").invoke(null);
            if (value instanceof Integer) return (Integer) value;
        } catch (ReflectiveOperationException | RuntimeException ignored) { }
        return 0;
    }

    private static void pause(long millis) {
        try { Thread.sleep(millis); }
        catch (InterruptedException ignored) { }
    }

    private static final class AckLink implements IBinder.DeathRecipient {
        final IBinder binder;

        AckLink(IBinder binder) {
            this.binder = binder;
        }

        @Override public void binderDied() {
            synchronized (DELIVERY_LOCK) {
                if (ackBinder != binder) return;
                ackBinder = null;
                if (ackLink == this) ackLink = null;
                DELIVERY_LOCK.notifyAll();
            }
            Log.i(TAG, "行屏应用已退出，等待重新打开");
        }
    }
}
