package dev.carlive;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class WirelessPairingService extends Service {
    static final String ACTION_PAIR_AND_START = "dev.carlive.action.PAIR_AND_START";
    static final String EXTRA_PAIR_PORT = "pair_port";
    static final String EXTRA_CONNECT_PORT = "connect_port";
    static final String EXTRA_PAIR_CODE = "pairing_code";
    static final String EXTRA_RESULT_AT = "wireless_result_at";
    static final String CHANNEL_ID = "wireless_pairing";
    static final int PAIRING_NOTIFICATION_ID = 42;
    static final int RESULT_NOTIFICATION_ID = 43;
    private static final String TAG = "CarLiveWireless";

    static final class Result {
        final boolean success;
        final String message;
        final long at;

        Result(boolean success, String message) {
            this.success = success;
            this.message = message;
            this.at = SystemClock.elapsedRealtime();
        }
    }

    private static volatile Result lastResult;
    private static volatile boolean active;
    private final Handler main = new Handler(Looper.getMainLooper());
    // Only accessed on the main thread. Duplicate notification replies share one operation.
    private int pendingStartId;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "CarLive-pairing");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean destroyed;

    static Result lastResult() {
        return lastResult;
    }

    static boolean isActive() {
        return active;
    }

    enum NoticeAccess {
        ALLOWED, NEED_PERMISSION, APP_DISABLED, CHANNEL_DISABLED, UNAVAILABLE;

        static NoticeAccess check(boolean permission, boolean appEnabled, Integer importance) {
            if (!permission) return NEED_PERMISSION;
            if (!appEnabled) return APP_DISABLED;
            if (importance == null) return UNAVAILABLE;
            return importance == NotificationManager.IMPORTANCE_NONE ? CHANNEL_DISABLED : ALLOWED;
        }
    }

    static NoticeAccess noticeAccess(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return NoticeAccess.UNAVAILABLE;
        boolean permission = Build.VERSION.SDK_INT < 33
                || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL_ID);
        return NoticeAccess.check(permission, manager.areNotificationsEnabled(),
                channel == null ? null : channel.getImportance());
    }

    static boolean postNotice(Context context, int id, Notification notification) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || noticeAccess(context) != NoticeAccess.ALLOWED) return false;
        try {
            manager.notify(id, notification);
            return true;
        } catch (SecurityException denied) {
            // 用户可能在发现端口后更改通知权限。
            Log.w(TAG, "无法发送配对通知", denied);
            return false;
        }
    }

    static void ensureChannel(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "无线调试配对", NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("在通知栏直接输入系统无线调试的配对码");
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    @Override public void onCreate() {
        super.onCreate();
        ensureChannel(this);
        active = true;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (pendingStartId != 0) {
            pendingStartId = startId;
            startForegroundCompat(buildProgressNotification("正在配对，请稍候…"));
            return START_NOT_STICKY;
        }
        if (intent == null || !ACTION_PAIR_AND_START.equals(intent.getAction())) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        pendingStartId = startId;

        int pairPort = intent.getIntExtra(EXTRA_PAIR_PORT, 0);
        int connectPort = intent.getIntExtra(EXTRA_CONNECT_PORT, 0);
        String code = intent.getStringExtra(EXTRA_PAIR_CODE);
        Bundle remote = RemoteInput.getResultsFromIntent(intent);
        if (remote != null) {
            CharSequence value = remote.getCharSequence(EXTRA_PAIR_CODE);
            if (value != null) code = value.toString();
        }
        if (code != null) code = code.replaceAll("\\s+", "");

        startForegroundCompat(buildProgressNotification("正在验证配对码…"));
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.cancel(RESULT_NOTIFICATION_ID);

        if (pairPort <= 0 || pairPort > 65535) {
            finish(false, "配对端口无效，请在行屏中重新发现配对端口。");
            return START_NOT_STICKY;
        }
        if (code == null || !code.matches("\\d{6}")) {
            finish(false, "请输入系统显示的 6 位配对码。");
            return START_NOT_STICKY;
        }

        final int finalPairPort = pairPort;
        final int finalConnectPort = connectPort;
        final String finalCode = code;
        worker.execute(() -> pairAndStart(finalPairPort, finalConnectPort, finalCode));
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        destroyed = true;
        active = false;
        worker.shutdownNow();
        super.onDestroy();
    }

    private void pairAndStart(int pairPort, int connectPort, String code) {
        boolean pairingStage = true;
        try {
            AdbPairingClient.selfCheck();
            AdbKey key = new AdbKey(getApplicationContext());
            new AdbPairingClient("127.0.0.1", pairPort, code, key).start();
            AdbKey.markPaired(getApplicationContext());
            if (destroyed) return;
            Log.i(TAG, "通知栏配对成功");
            notifyProgress("配对成功，正在启动副屏服务…");

            pairingStage = false;
            int port = connectPort;
            if (port <= 0) port = discoverConnectPort(6_000L);
            if (port <= 0) {
                throw new IOException("配对成功，但没有发现无线调试连接端口。请打开系统无线调试页面，再在行屏中点「已配对，直接启动」。");
            }
            EmbeddedLauncher.start(key, port, () -> destroyed, attempt ->
                    notifyProgress("正在启动副屏服务（" + attempt + "/3）…"));
            if (destroyed) return;
            finish(true, "副屏服务已启动，可以断开 Wi‑Fi 返回行屏。");
        } catch (Throwable failure) {
            if (destroyed) return;
            if (!pairingStage && WirelessErrors.keyRejected(failure)) {
                AdbKey.clearPaired(getApplicationContext());
            }
            Log.w(TAG, "通知栏无线启动失败", failure);
            finish(false, WirelessErrors.message(failure, pairingStage));
        }
    }

    private int discoverConnectPort(long timeoutMillis) {
        final AtomicInteger found = new AtomicInteger();
        final CountDownLatch latch = new CountDownLatch(1);
        AdbMdns mdns = new AdbMdns(this, AdbMdns.TLS_CONNECT, port -> {
            found.set(port);
            if (port > 0) latch.countDown();
        });
        mdns.start();
        try {
            latch.await(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            mdns.stop();
        }
        return found.get();
    }

    private void finish(boolean success, String message) {
        main.post(() -> {
            if (destroyed) return;
            lastResult = new Result(success, message);
            stopForeground(STOP_FOREGROUND_REMOVE);
            try {
                postNotice(this, RESULT_NOTIFICATION_ID, buildResultNotification(lastResult));
            } finally {
                stopSelfResult(pendingStartId);
                pendingStartId = 0;
            }
        });
    }

    private Notification buildProgressNotification(String text) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.transfer)
                .setContentTitle("行屏无线启动")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build();
    }

    private Notification buildResultNotification(Result result) {
        Intent open = new Intent(this, WirelessStartActivity.class)
                .putExtra(EXTRA_RESULT_AT, result.at)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pending = PendingIntent.getActivity(this, 101, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.transfer)
                .setContentTitle(result.success ? "副屏服务已启动" : "无线启动失败")
                .setContentText(result.message)
                .setStyle(new Notification.BigTextStyle().bigText(result.message))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setCategory(result.success ? Notification.CATEGORY_STATUS : Notification.CATEGORY_ERROR)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build();
    }

    private void notifyProgress(String text) {
        if (!destroyed) postNotice(this, PAIRING_NOTIFICATION_ID, buildProgressNotification(text));
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(PAIRING_NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(PAIRING_NOTIFICATION_ID, notification);
        }
    }
}
