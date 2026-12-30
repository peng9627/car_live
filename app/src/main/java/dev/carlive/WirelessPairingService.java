package dev.carlive;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class WirelessPairingService extends Service {
    static final String ACTION_PAIR_AND_START = "dev.carlive.action.PAIR_AND_START";
    static final String EXTRA_PAIR_PORT = "pair_port";
    static final String EXTRA_CONNECT_PORT = "connect_port";
    static final String EXTRA_PAIR_CODE = "pairing_code";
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
    private final AtomicBoolean busy = new AtomicBoolean();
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
        if (intent == null || !ACTION_PAIR_AND_START.equals(intent.getAction())) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (!busy.compareAndSet(false, true)) {
            startForegroundCompat(buildProgressNotification("正在配对，请稍候…"));
            return START_NOT_STICKY;
        }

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
            finish(startId, false, "配对端口无效，请在行屏中重新发现配对端口。", false);
            return START_NOT_STICKY;
        }
        if (code == null || !code.matches("\\d{6}")) {
            finish(startId, false, "请输入系统显示的 6 位配对码。", false);
            return START_NOT_STICKY;
        }

        final int finalPairPort = pairPort;
        final int finalConnectPort = connectPort;
        final String finalCode = code;
        worker.execute(() -> pairAndStart(startId, finalPairPort, finalConnectPort, finalCode));
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        destroyed = true;
        busy.set(false);
        active = false;
        worker.shutdownNow();
        super.onDestroy();
    }

    private void pairAndStart(int startId, int pairPort, int connectPort, String code) {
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
            startServiceWithKey(key, port);
            if (destroyed) return;
            finish(startId, true, "副屏服务已启动，可以断开 Wi‑Fi 返回行屏。", true);
        } catch (Throwable failure) {
            if (destroyed) return;
            Log.w(TAG, "通知栏无线启动失败", failure);
            finish(startId, false, WirelessErrors.message(failure, pairingStage), false);
        }
    }

    private void startServiceWithKey(AdbKey key, int port) throws Exception {
        Throwable last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (destroyed) return;
            notifyProgress("正在启动副屏服务（" + attempt + "/3）…");
            try (AdbClient adb = new AdbClient("127.0.0.1", port, key)) {
                adb.connect();
                adb.shellCommand(EmbeddedLauncher.shellCommand(), null);
            } catch (Throwable failure) {
                last = failure;
                pause(700L);
                continue;
            }

            long deadline = SystemClock.uptimeMillis() + 6_000L;
            while (SystemClock.uptimeMillis() < deadline && !destroyed) {
                if (PanelConnection.embeddedAvailable()) return;
                pause(250L);
            }
            last = new IOException("副屏服务进程已启动，但没有连接到行屏应用");
        }
        if (last instanceof Exception) throw (Exception) last;
        if (last != null) throw new IOException("副屏服务启动失败", last);
        throw new IOException("副屏服务启动失败");
    }

    private int discoverConnectPort(long timeoutMillis) {
        final AtomicInteger found = new AtomicInteger();
        final CountDownLatch latch = new CountDownLatch(1);
        AdbMdns mdns = new AdbMdns(this, AdbMdns.TLS_CONNECT, port -> {
            if (found.compareAndSet(0, port)) latch.countDown();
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

    private void finish(int startId, boolean success, String message, boolean started) {
        busy.set(false);
        lastResult = new Result(success, message);
        main.post(() -> {
            if (destroyed) return;
            stopForeground(STOP_FOREGROUND_REMOVE);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.notify(RESULT_NOTIFICATION_ID, buildResultNotification(message, success));
            }
            stopSelfResult(startId);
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

    private Notification buildResultNotification(String message, boolean success) {
        Intent open = new Intent(this, WirelessStartActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pending = PendingIntent.getActivity(this, 101, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.transfer)
                .setContentTitle(success ? "副屏服务已启动" : "无线启动失败")
                .setContentText(message)
                .setStyle(new Notification.BigTextStyle().bigText(message))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setCategory(success ? Notification.CATEGORY_STATUS : Notification.CATEGORY_ERROR)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build();
    }

    private void notifyProgress(String text) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(PAIRING_NOTIFICATION_ID, buildProgressNotification(text));
        }
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(PAIRING_NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(PAIRING_NOTIFICATION_ID, notification);
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
