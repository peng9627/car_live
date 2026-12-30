package dev.carlive;

import static dev.carlive.Palette.*;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class WirelessStartActivity extends Activity {
    private static final String TAG = "CarLiveWireless";
    private static final int REQUEST_NOTIFICATIONS = 51;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "CarLive-wireless");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean busy = new AtomicBoolean();
    private final AtomicBoolean destroyed = new AtomicBoolean();

    private EditText pairPortInput;
    private EditText connectPortInput;
    private EditText codeInput;
    private TextView status;
    private TextView discoveryStatus;
    private Button pairButton;
    private Button startButton;
    private Button discoverButton;
    private Button notificationButton;
    private AdbMdns pairDiscovery;
    private AdbMdns connectDiscovery;
    private boolean pairPortEdited;
    private boolean connectPortEdited;
    private boolean updatingPairPort;
    private boolean updatingConnectPort;
    private volatile int discoveredPairPort;
    private volatile int discoveredConnectPort;
    private int notificationPort;
    private int notificationConnectPort;
    private boolean openWirelessAfterPermission;
    private long lastResultSeenAt;
    private LinearLayout connectedSection;
    private LinearLayout setupSection;
    private LinearLayout quickStartSection;
    private LinearLayout pairingSection;
    private TextView intro;
    private Button collapsePairingButton;
    private boolean pairingExpanded;
    private final EmbeddedBridge.Listener embeddedListener = () -> main.post(this::refreshState);

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        WirelessPairingService.ensureChannel(this);
        lastResultSeenAt = SystemClock.elapsedRealtime();
        setContentView(buildPage());
        refreshState();
        startDiscovery();
        worker.execute(() -> {
            try {
                AdbPairingClient.selfCheck();
                Log.i(TAG, "本机无线配对加密库可用");
            } catch (Throwable failure) {
                Log.e(TAG, "本机无线配对加密库不可用", failure);
                postStatus("本机无线配对库不可用：" + WirelessErrors.shortMessage(failure), WARN);
            }
        });
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        EmbeddedBridge.addListener(embeddedListener);
        if (notificationButton != null) {
            notificationButton.setText(canNotify() ? "通知栏输入配对码" : "允许通知并在通知栏输入");
        }
        if (openWirelessAfterPermission && canNotify()) {
            openWirelessAfterPermission = false;
            openWirelessSettings();
            postWaitingNotification();
        }
        WirelessPairingService.Result result = WirelessPairingService.lastResult();
        if (result != null && result.at > lastResultSeenAt) {
            lastResultSeenAt = result.at;
            if (result.success) cancelPairingNotification();
            setStatus(result.message, result.success ? ACCENT : WARN);
        }
        refreshState();
    }

    @Override protected void onPause() {
        EmbeddedBridge.removeListener(embeddedListener);
        super.onPause();
    }

    @Override protected void onDestroy() {
        destroyed.set(true);
        EmbeddedBridge.removeListener(embeddedListener);
        if (pairDiscovery != null) pairDiscovery.stop();
        if (connectDiscovery != null) connectDiscovery.stop();
        if (isFinishing() && !WirelessPairingService.isActive()) cancelPairingNotification();
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                                       int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_NOTIFICATIONS) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            notificationButton.setText("通知栏输入配对码");
            if (openWirelessAfterPermission) {
                openWirelessAfterPermission = false;
                openWirelessSettings();
                postWaitingNotification();
            } else {
                showPairingNotification();
            }
        } else {
            openWirelessAfterPermission = false;
            setStatus("未允许通知，无法在系统配对弹窗保持打开时输入配对码。请允许通知后再试。", WARN);
        }
    }

    private View buildPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BASE);
        scroll.setOnApplyWindowInsetsListener((view, bars) -> {
            Insets safe = bars.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });

        LinearLayout page = stack();
        page.setPadding(dp(EDGE), dp(18), dp(EDGE), dp(34));
        scroll.addView(page, new ViewGroup.LayoutParams(MATCH, WRAP));

        LinearLayout header = row(page, 0);
        portion(header, text("副屏服务", TITLE, INK, true), 1, 0);
        TextView badge = text("本机启动", LABEL, ACCENT, true);
        badge.setBackground(tile(PANEL, dp(20)));
        badge.setPadding(dp(12), dp(6), dp(12), dp(6));
        header.addView(badge);

        connectedSection = stack();
        page.addView(connectedSection, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView connectedTitle = text("副屏服务已连接", 18, ACCENT, true);
        connectedTitle.setBackground(tile(PANEL, dp(16)));
        connectedTitle.setPadding(dp(16), dp(14), dp(16), dp(14));
        place(connectedSection, connectedTitle, 16, 0);
        place(connectedSection, text("内置副屏服务正在运行。现在可以断开 Wi‑Fi 和电脑，返回行屏后直接开启投屏。", BODY, INK, false), 10, 0);
        Button backButton = action("返回行屏", this::finish);
        backButton.setTextSize(17);
        styleButton(backButton, ACCENT, DARK);
        place(connectedSection, backButton, 16, 54);
        place(connectedSection, text("手机重启、关闭系统「无线调试」或服务被系统结束后，这里会自动恢复启动入口。", LABEL, MUTED, false), 12, 0);

        setupSection = stack();
        page.addView(setupSection, new LinearLayout.LayoutParams(MATCH, WRAP));

        intro = text("", BODY, INK, false);
        intro.setBackground(tile(PANEL, dp(16)));
        intro.setPadding(dp(16), dp(14), dp(16), dp(14));
        place(setupSection, intro, 16, 0);

        quickStartSection = stack();
        setupSection.addView(quickStartSection, new LinearLayout.LayoutParams(MATCH, WRAP));

        startButton = action("已配对，直接启动", this::startOnly);
        startButton.setTextSize(17);
        styleButton(startButton, ACCENT, DARK);
        place(quickStartSection, startButton, 16, 54);
        place(quickStartSection, text("会自动发现本机无线调试连接端口。如果提示找不到端口，请先打开系统「无线调试」页面再回来。", LABEL, MUTED, false), 8, 0);
        Button expandPairing = action("重新配对（无线调试或密钥已变化）", () -> {
            pairingExpanded = true;
            refreshState();
        });
        place(quickStartSection, expandPairing, 12, 48);

        pairingSection = stack();
        setupSection.addView(pairingSection, new LinearLayout.LayoutParams(MATCH, WRAP));

        collapsePairingButton = action("收起重新配对", () -> {
            pairingExpanded = false;
            refreshState();
        });
        place(pairingSection, collapsePairingButton, 16, 44);

        Button openSettings = action("① 打开系统无线调试", this::openWirelessSettingsWithPermission);
        openSettings.setTextSize(16);
        place(pairingSection, openSettings, 14, 52);
        place(pairingSection, text("Android 的无线调试开关需要临时连接 Wi‑Fi 或热点；进入车内后无需 Wi‑Fi，已经启动的服务不会因断网停止。", LABEL, MUTED, false), 8, 0);

        TextView guide = text("② 保持系统配对弹窗打开 → 下拉通知栏 → 在「行屏无线启动」通知里点「输入配对码」。输入 6 位数字后会在后台完成配对并启动副屏服务，全程无需切回行屏。", BODY, INK, false);
        guide.setBackground(tile(PANEL, dp(16)));
        guide.setPadding(dp(16), dp(14), dp(16), dp(14));
        place(pairingSection, guide, 14, 0);

        notificationButton = action("在通知栏输入配对码", this::notificationAction);
        place(pairingSection, notificationButton, 10, 50);

        heading(pairingSection, "手动输入（备用）");
        place(pairingSection, text("只有在通知栏输入不可用时，才需要在下面手动填写端口和配对码。", LABEL, MUTED, false), 6, 0);
        discoveryStatus = text("正在自动发现本机无线调试端口…", LABEL, MUTED, false);
        place(pairingSection, discoveryStatus, 6, 0);

        place(pairingSection, text("配对端口（来自「使用配对码配对设备」弹窗）", LABEL, MUTED, false), 14, 0);
        pairPortInput = input("例如 37891", InputType.TYPE_CLASS_NUMBER, 5);
        pairPortInput.addTextChangedListener(new SimpleWatcher(() -> {
            if (!updatingPairPort) pairPortEdited = true;
        }));
        place(pairingSection, pairPortInput, 6, 52);

        place(pairingSection, text("连接端口（来自无线调试主页面）", LABEL, MUTED, false), 12, 0);
        connectPortInput = input("例如 42195", InputType.TYPE_CLASS_NUMBER, 5);
        connectPortInput.addTextChangedListener(new SimpleWatcher(() -> {
            if (!updatingConnectPort) connectPortEdited = true;
        }));
        place(pairingSection, connectPortInput, 6, 52);

        place(pairingSection, text("6 位配对码", LABEL, MUTED, false), 12, 0);
        codeInput = input("系统配对弹窗显示的 6 位数字", InputType.TYPE_CLASS_NUMBER, 6);
        codeInput.setTextSize(20);
        codeInput.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
        codeInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        codeInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                pairAndStart();
                return true;
            }
            return false;
        });
        place(pairingSection, codeInput, 6, 56);

        pairButton = action("手动配对并启动", this::pairAndStart);
        pairButton.setTextSize(17);
        styleButton(pairButton, ACCENT, DARK);
        place(pairingSection, pairButton, 18, 54);

        LinearLayout helpers = row(pairingSection, 10);
        discoverButton = action("重新自动发现", this::restartDiscovery);
        Button commandButton = action("电脑命令（备用）", this::showCommand);
        portion(helpers, discoverButton, 1, 48);
        portion(helpers, commandButton, 1, 48);

        place(setupSection, text("首次使用需要配对一次；以后通常点「已配对，直接启动」。Android 重启、关闭无线调试或卸载重装后，需要重新打开无线调试并启动一次。", LABEL, MUTED, false), 14, 0);
        place(setupSection, text("本页只连接手机本机 127.0.0.1，不经过电脑或外网。配对密钥保存在行屏的应用私有存储中。", LABEL, MUTED, false), 8, 0);

        status = text("", BODY, MUTED, false);
        status.setBackground(tile(PANEL, dp(14)));
        status.setPadding(dp(14), dp(12), dp(14), dp(12));
        status.setVisibility(View.GONE);
        place(page, status, 18, 0);

        return scroll;
    }

    private void refreshState() {
        if (destroyed.get() || connectedSection == null || setupSection == null) return;
        boolean connected = PanelConnection.embeddedAvailable();
        connectedSection.setVisibility(connected ? View.VISIBLE : View.GONE);
        setupSection.setVisibility(connected ? View.GONE : View.VISIBLE);
        if (connected) {
            if (!AdbKey.isPaired(this)) AdbKey.markPaired(this);
            if (status != null) status.setVisibility(View.GONE);
            return;
        }

        boolean paired = AdbKey.isPaired(this);
        if (!paired) pairingExpanded = false;
        boolean showQuickStart = paired && !pairingExpanded;
        quickStartSection.setVisibility(showQuickStart ? View.VISIBLE : View.GONE);
        pairingSection.setVisibility(!paired || pairingExpanded ? View.VISIBLE : View.GONE);
        if (collapsePairingButton != null) {
            collapsePairingButton.setVisibility(paired && pairingExpanded ? View.VISIBLE : View.GONE);
        }
        if (intro != null) {
            if (!paired) {
                intro.setText(getString(R.string.wireless_intro_unpaired));
            } else if (pairingExpanded) {
                intro.setText(getString(R.string.wireless_intro_repair));
            } else {
                intro.setText(getString(R.string.wireless_intro_paired));
            }
        }
    }

    private void startDiscovery() {
        pairDiscovery = new AdbMdns(this, AdbMdns.TLS_PAIRING, port -> {
            if (destroyed.get()) return;
            discoveredPairPort = port;
            if (!pairPortEdited) setPort(pairPortInput, port, true);
            updateDiscoveryStatus();
            maybePostPairingNotification();
        });
        connectDiscovery = new AdbMdns(this, AdbMdns.TLS_CONNECT, port -> {
            if (destroyed.get()) return;
            discoveredConnectPort = port;
            if (!connectPortEdited) setPort(connectPortInput, port, false);
            updateDiscoveryStatus();
            if (notificationPort > 0) postPairingNotification(notificationPort);
        });
        pairDiscovery.start();
        connectDiscovery.start();
    }

    private void restartDiscovery() {
        if (busy.get()) return;
        pairPortEdited = false;
        connectPortEdited = false;
        setPort(pairPortInput, 0, true);
        setPort(connectPortInput, 0, false);
        discoveredPairPort = 0;
        discoveredConnectPort = 0;
        cancelPairingNotification();
        if (pairDiscovery != null) pairDiscovery.stop();
        if (connectDiscovery != null) connectDiscovery.stop();
        updateDiscoveryStatus();
        main.postDelayed(() -> {
            if (destroyed.get()) return;
            pairDiscovery = new AdbMdns(this, AdbMdns.TLS_PAIRING, port -> {
                if (destroyed.get()) return;
                discoveredPairPort = port;
                if (!pairPortEdited) setPort(pairPortInput, port, true);
                updateDiscoveryStatus();
                maybePostPairingNotification();
            });
            connectDiscovery = new AdbMdns(this, AdbMdns.TLS_CONNECT, port -> {
                if (destroyed.get()) return;
                discoveredConnectPort = port;
                if (!connectPortEdited) setPort(connectPortInput, port, false);
                updateDiscoveryStatus();
                if (notificationPort > 0) postPairingNotification(notificationPort);
            });
            pairDiscovery.start();
            connectDiscovery.start();
        }, 350L);
    }

    private void updateDiscoveryStatus() {
        if (discoveryStatus == null) return;
        String pair = discoveredPairPort > 0 ? String.valueOf(discoveredPairPort) : "等待中";
        String connect = discoveredConnectPort > 0 ? String.valueOf(discoveredConnectPort) : "等待中";
        discoveryStatus.setText(getString(R.string.wireless_discovery_status, pair, connect));
    }

    private void pairAndStart() {
        int pairPort = parsePort(pairPortInput);
        String code = codeInput.getText().toString().trim();
        int connectPort = parsePort(connectPortInput);
        if (pairPort <= 0) {
            setStatus("请先填写系统配对弹窗里的配对端口，或等待自动发现。", WARN);
            return;
        }
        if (!code.matches("\\d{6}")) {
            setStatus("请输入系统显示的 6 位配对码。", WARN);
            codeInput.requestFocus();
            return;
        }
        if (!beginBusy()) return;
        setStatus("正在连接配对端口并验证配对码…", ACCENT);
        worker.execute(() -> {
            String stage = "pair";
            try {
                AdbPairingClient.selfCheck();
                AdbKey key = new AdbKey(getApplicationContext());
                AdbPairingClient pairing = new AdbPairingClient("127.0.0.1", pairPort, code, key);
                pairing.start();
                AdbKey.markPaired(getApplicationContext());
                postStatus("配对成功，正在启动副屏服务…", ACCENT);
                main.post(this::cancelPairingNotification);

                stage = "start";
                int port = connectPort > 0 ? connectPort : waitForPort(false, 6_000L);
                if (port <= 0) {
                    throw new IOException("配对成功，但还没有发现连接端口。请回到系统无线调试页面查看连接端口，填入后点「已配对，直接启动」。");
                }
                startServiceWithKey(key, port);
                succeeded();
            } catch (Throwable failure) {
                failed(failure, "pair".equals(stage));
            } finally {
                endBusy();
            }
        });
    }

    private void startOnly() {
        if (PanelConnection.embeddedAvailable()) {
            refreshState();
            return;
        }
        int port = parsePort(connectPortInput);
        if (port <= 0) port = discoveredConnectPort;
        final int knownPort = port;
        if (!beginBusy()) return;
        setStatus("正在发现本机无线调试端口…", ACCENT);
        worker.execute(() -> {
            try {
                int connectPort = knownPort > 0 ? knownPort : waitForPort(false, 5_000L);
                if (connectPort <= 0) {
                    throw new IOException("没有发现无线调试连接端口。请确认系统「无线调试」仍然开启；如果已经关闭或密钥失效，请点「重新配对」。");
                }
                postStatus("正在连接本机无线调试…", ACCENT);
                AdbKey key = new AdbKey(getApplicationContext());
                startServiceWithKey(key, connectPort);
                succeeded();
            } catch (Throwable failure) {
                if (WirelessErrors.message(failure, false).contains("拒绝本机无线调试密钥")) {
                    AdbKey.clearPaired(getApplicationContext());
                    main.post(this::refreshState);
                }
                failed(failure, false);
            } finally {
                endBusy();
            }
        });
    }

    private void startServiceWithKey(AdbKey key, int port) throws Exception {
        Throwable last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (destroyed.get()) return;
            postStatus("正在通过本机无线调试启动副屏服务（" + attempt + "/3）…", ACCENT);
            try (AdbClient adb = new AdbClient("127.0.0.1", port, key)) {
                adb.connect();
                adb.shellCommand(EmbeddedLauncher.shellCommand(), null);
            } catch (Throwable failure) {
                last = failure;
                pause(700L);
                continue;
            }

            long deadline = SystemClock.uptimeMillis() + 6_000L;
            while (SystemClock.uptimeMillis() < deadline) {
                if (PanelConnection.embeddedAvailable()) return;
                pause(250L);
            }
            last = new IOException("副屏服务进程已启动，但没有连接到行屏应用");
        }
        if (last instanceof Exception) throw (Exception) last;
        if (last != null) throw new IOException("副屏服务启动失败", last);
        throw new IOException("副屏服务启动失败");
    }

    private int waitForPort(boolean pairing, long timeoutMillis) {
        long deadline = SystemClock.uptimeMillis() + timeoutMillis;
        while (SystemClock.uptimeMillis() < deadline && !destroyed.get()) {
            int port = pairing ? discoveredPairPort : discoveredConnectPort;
            if (port > 0) return port;
            pause(200L);
        }
        return 0;
    }

    private void succeeded() {
        if (destroyed.get()) return;
        main.post(() -> {
            if (destroyed.get()) return;
            cancelPairingNotification();
            setStatus("副屏服务已启动，可以断开 Wi‑Fi 返回行屏。", ACCENT);
            Toast.makeText(this, "副屏服务已启动", Toast.LENGTH_SHORT).show();
            main.postDelayed(() -> {
                if (!destroyed.get() && !isFinishing()) finish();
            }, 900L);
        });
    }

    private void failed(Throwable failure, boolean pairingStage) {
        Log.w(TAG, "无线启动失败", failure);
        postStatus(WirelessErrors.message(failure, pairingStage), WARN);
    }

    private void openWirelessSettingsWithPermission() {
        if (canNotify()) {
            openWirelessSettings();
            postWaitingNotification();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            openWirelessAfterPermission = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
            return;
        }
        openWirelessAfterPermission = true;
        setStatus("请允许行屏发送通知，返回后会自动继续打开无线调试。", WARN);
        Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        try {
            startActivity(settings);
        } catch (RuntimeException failure) {
            openWirelessAfterPermission = false;
            setStatus("请在系统设置中允许行屏发送通知，然后重试。", WARN);
        }
    }

    private void openWirelessSettings() {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        intent.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
        try {
            startActivity(intent);
        } catch (RuntimeException failure) {
            setStatus("无法打开开发者选项，请手动进入「设置 → 开发者选项 → 无线调试」。", WARN);
        }
    }

    private void showCommand() {
        String command = EmbeddedLauncher.command();
        new android.app.AlertDialog.Builder(this)
                .setTitle("电脑 ADB 启动命令（备用）")
                .setMessage(command + "\n\n只有在手机内配对无法使用时才需要这条命令。")
                .setPositiveButton("复制命令", (dialog, which) -> {
                    getSystemService(ClipboardManager.class)
                            .setPrimaryClip(ClipData.newPlainText("行屏启动命令", command));
                    Toast.makeText(this, "命令已复制", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void notificationAction() {
        if (!canNotify()) {
            requestNotificationAccess();
            return;
        }
        showPairingNotification();
    }

    private void maybePostPairingNotification() {
        if (destroyed.get() || !canNotify()) return;
        int port = parsePort(pairPortInput);
        if (port <= 0) port = discoveredPairPort;
        if (port <= 0) return;
        int connectPort = currentConnectPort();
        if (port == notificationPort && connectPort == notificationConnectPort) return;
        postPairingNotification(port);
    }

    private int currentConnectPort() {
        int port = parsePort(connectPortInput);
        return port > 0 ? port : discoveredConnectPort;
    }

    private void showPairingNotification() {
        int port = parsePort(pairPortInput);
        if (port <= 0) port = discoveredPairPort;
        if (port <= 0) {
            setStatus("还没有发现配对端口。请先打开系统「使用配对码配对设备」弹窗，等待配对端口出现。", WARN);
            return;
        }
        postPairingNotification(port);
    }

    private void postWaitingNotification() {
        if (!canNotify()) return;
        Notification notification = new Notification.Builder(this, WirelessPairingService.CHANNEL_ID)
                .setSmallIcon(R.drawable.transfer)
                .setContentTitle("行屏无线启动")
                .setContentText("请打开「使用配对码配对设备」，不要切回行屏")
                .setStyle(new Notification.BigTextStyle().bigText(
                        "在系统无线调试页点「使用配对码配对设备」。配对弹窗出现后不要切回行屏；发现配对端口后，本通知会变为可直接输入配对码。"))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build();
        getSystemService(NotificationManager.class).notify(
                WirelessPairingService.PAIRING_NOTIFICATION_ID, notification);
    }

    private void postPairingNotification(int port) {
        if (!canNotify()) return;
        int connectPort = currentConnectPort();
        notificationPort = port;
        notificationConnectPort = connectPort;
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) pendingFlags |= PendingIntent.FLAG_MUTABLE;

        Intent reply = new Intent(this, WirelessPairingService.class)
                .setAction(WirelessPairingService.ACTION_PAIR_AND_START)
                .putExtra(WirelessPairingService.EXTRA_PAIR_PORT, port)
                .putExtra(WirelessPairingService.EXTRA_CONNECT_PORT, connectPort);
        PendingIntent replyPending = PendingIntent.getForegroundService(
                this, 100 + port, reply, pendingFlags);
        RemoteInput remoteInput = new RemoteInput.Builder(WirelessPairingService.EXTRA_PAIR_CODE)
                .setLabel("输入 6 位配对码")
                .build();
        Notification.Action action = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.transfer), "输入配对码", replyPending)
                .addRemoteInput(remoteInput)
                .build();

        Notification notification = new Notification.Builder(this, WirelessPairingService.CHANNEL_ID)
                .setSmallIcon(R.drawable.transfer)
                .setContentTitle("行屏无线启动")
                .setContentText("配对端口 " + port + " · 点「输入配对码」")
                .setStyle(new Notification.BigTextStyle().bigText(
                        "保持系统配对弹窗打开，点下方「输入配对码」输入 6 位数字，无需切回行屏。配对端口 " + port + "。"))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(action)
                .build();
        getSystemService(NotificationManager.class).notify(
                WirelessPairingService.PAIRING_NOTIFICATION_ID, notification);
    }

    private void cancelPairingNotification() {
        getSystemService(NotificationManager.class).cancel(
                WirelessPairingService.PAIRING_NOTIFICATION_ID);
        notificationPort = 0;
        notificationConnectPort = 0;
    }

    private boolean canNotify() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestNotificationAccess() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
            return;
        }
        Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        try {
            startActivity(settings);
        } catch (RuntimeException failure) {
            setStatus("请在系统设置中允许行屏发送通知。", WARN);
        }
    }

    private boolean beginBusy() {
        if (!busy.compareAndSet(false, true)) return false;
        setBusy(true);
        return true;
    }

    private void endBusy() {
        busy.set(false);
        if (!destroyed.get()) main.post(() -> setBusy(false));
    }

    private void setBusy(boolean value) {
        if (pairButton != null) pairButton.setEnabled(!value);
        if (startButton != null) startButton.setEnabled(!value);
        if (discoverButton != null) discoverButton.setEnabled(!value);
        if (notificationButton != null) notificationButton.setEnabled(!value);
        float alpha = value ? 0.55f : 1f;
        if (pairButton != null) pairButton.setAlpha(alpha);
        if (startButton != null) startButton.setAlpha(alpha);
        if (discoverButton != null) discoverButton.setAlpha(alpha);
        if (notificationButton != null) notificationButton.setAlpha(alpha);
    }

    private void setStatus(String message, int color) {
        if (destroyed.get()) return;
        status.setVisibility(View.VISIBLE);
        status.setText(message);
        status.setTextColor(color);
    }

    private void postStatus(String message, int color) {
        main.post(() -> {
            if (!destroyed.get()) setStatus(message, color);
        });
    }

    private void setPort(EditText field, int port, boolean pairing) {
        if (field == null) return;
        if (pairing) updatingPairPort = true;
        else updatingConnectPort = true;
        field.setText(port > 0 ? String.valueOf(port) : "");
        if (port > 0) field.setSelection(field.getText().length());
        if (pairing) updatingPairPort = false;
        else updatingConnectPort = false;
    }

    private static int parsePort(EditText field) {
        if (field == null) return -1;
        try {
            int value = Integer.parseInt(field.getText().toString().trim());
            return value >= 1 && value <= 65535 ? value : -1;
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    private static void pause(long millis) {
        try { Thread.sleep(millis); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    private int dp(float value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private LinearLayout stack() {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        return group;
    }

    private LinearLayout row(LinearLayout parent, int gap) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        place(parent, row, gap, 0);
        return row;
    }

    private void portion(LinearLayout parent, View child, float weight, int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0,
                height > 0 ? dp(height) : WRAP, weight);
        if (parent.getChildCount() > 0) params.setMarginStart(dp(8));
        parent.addView(child, params);
    }

    private void place(LinearLayout parent, View child, int gap, int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH,
                height > 0 ? dp(height) : WRAP);
        if (gap > 0) params.topMargin = dp(gap);
        parent.addView(child, params);
    }

    private void heading(LinearLayout parent, String caption) {
        place(parent, text(caption, 18, INK, true), 24, 0);
    }

    private TextView text(String caption, int size, int color, boolean strong) {
        TextView label = new TextView(this);
        label.setText(caption);
        label.setTextColor(color);
        label.setTextSize(size);
        label.setLineSpacing(0, 1.15f);
        if (strong) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
    }

    private EditText input(String hint, int inputType, int maxLength) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setHintTextColor(MUTED);
        field.setTextColor(INK);
        field.setTextSize(BODY);
        field.setSingleLine(true);
        field.setInputType(inputType);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(maxLength)});
        field.setBackground(tile(PANEL, dp(14)));
        field.setPadding(dp(15), 0, dp(15), 0);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setSaveEnabled(false);
        return field;
    }

    private Button action(String caption, Runnable work) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setTextSize(BODY);
        button.setSingleLine();
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setGravity(Gravity.CENTER);
        button.setText(caption);
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setStateListAnimator(null);
        button.setOnClickListener(view -> work.run());
        styleButton(button, PANEL, INK);
        return button;
    }

    private void styleButton(Button button, int background, int color) {
        button.setTextColor(color);
        button.setBackground(new RippleDrawable(
                ColorStateList.valueOf(0x44b5dfff), tile(background, dp(14)), null));
    }

    private static final class SimpleWatcher implements TextWatcher {
        private final Runnable changed;

        SimpleWatcher(Runnable changed) {
            this.changed = changed;
        }

        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }

        @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }

        @Override public void afterTextChanged(Editable s) {
            changed.run();
        }
    }
}
