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

import dev.carlive.WirelessPairingService.NoticeAccess;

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
    private final Runnable restartScan = this::startDiscovery;
    private AdbMdns pairDiscovery;
    private AdbMdns connectDiscovery;
    private final PortEntry pairEntry = new PortEntry();
    private final PortEntry connectEntry = new PortEntry();
    private int notificationPort;
    private PendingIntent notificationReply;
    private boolean openWirelessAfterPermission;
    private boolean returningFromNoticeSettings;
    private boolean askedForNotifications;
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
                postStatus(WirelessErrors.message(failure, true), WARN);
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
        NoticeAccess access = WirelessPairingService.noticeAccess(this);
        updateNotificationButton(access);
        if (access != NoticeAccess.ALLOWED && notificationPort != 0) cancelPairingNotification();
        if (returningFromNoticeSettings) {
            returningFromNoticeSettings = false;
            afterNotificationRequest(access);
        }
        WirelessPairingService.Result result = WirelessPairingService.lastResult();
        long openedResult = getIntent().getLongExtra(WirelessPairingService.EXTRA_RESULT_AT, -1);
        getIntent().removeExtra(WirelessPairingService.EXTRA_RESULT_AT);
        if (result != null && (result.at > lastResultSeenAt || result.at == openedResult)) {
            lastResultSeenAt = result.at;
            cancelPairingNotification();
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
        main.removeCallbacks(restartScan);
        EmbeddedBridge.removeListener(embeddedListener);
        if (pairDiscovery != null) pairDiscovery.stop();
        if (connectDiscovery != null) connectDiscovery.stop();
        cancelPairingNotification();
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                                       int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_NOTIFICATIONS || destroyed.get()) return;
        NoticeAccess access = WirelessPairingService.noticeAccess(this);
        updateNotificationButton(access);
        afterNotificationRequest(access);
    }

    private void updateNotificationButton(NoticeAccess access) {
        notificationButton.setText(switch (access) {
            case ALLOWED -> "通知栏输入配对码";
            case CHANNEL_DISABLED -> "开启「无线调试配对」通知";
            case UNAVAILABLE -> "通知不可用，请手动输入";
            default -> "允许通知并在通知栏输入";
        });
    }

    private void afterNotificationRequest(NoticeAccess access) {
        boolean openSettings = openWirelessAfterPermission;
        openWirelessAfterPermission = false;
        if (access != NoticeAccess.ALLOWED) {
            setStatus(access == NoticeAccess.CHANNEL_DISABLED
                    ? "「无线调试配对」通知已关闭。请开启该通知类别或改用手动输入。"
                    : "无法发送配对通知，请允许行屏通知或改用手动输入。", WARN);
        }
        if (openSettings) openWirelessSettings();
        else if (access == NoticeAccess.ALLOWED) showPairingNotification();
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
        place(pairingSection, text("通知栏输入不可用时，可在下面填写端口和配对码。重新发现会保留手填端口，清空后恢复自动选择。", LABEL, MUTED, false), 6, 0);
        discoveryStatus = text("正在自动发现本机无线调试端口…", LABEL, MUTED, false);
        place(pairingSection, discoveryStatus, 6, 0);

        place(pairingSection, text("配对端口（来自「使用配对码配对设备」弹窗）", LABEL, MUTED, false), 14, 0);
        pairPortInput = input("例如 37891", InputType.TYPE_CLASS_NUMBER, 5);
        watchPort(pairPortInput, pairEntry);
        place(pairingSection, pairPortInput, 6, 52);

        place(pairingSection, text("连接端口（来自无线调试主页面）", LABEL, MUTED, false), 12, 0);
        connectPortInput = input("例如 42195", InputType.TYPE_CLASS_NUMBER, 5);
        watchPort(connectPortInput, connectEntry);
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
        if (destroyed.get()) return;
        pairDiscovery = new AdbMdns(this, AdbMdns.TLS_PAIRING, port -> {
            if (destroyed.get()) return;
            updatePort(pairPortInput, pairEntry, port);
            updateDiscoveryStatus();
            if (port == 0) cancelPairingNotification();
            else if (!pairEntry.manual && port != notificationPort
                    && !PanelConnection.embeddedAvailable()
                    && (!connectEntry.manual || parsePort(connectPortInput) > 0)) {
                postPairingNotification(port);
            }
        });
        connectDiscovery = new AdbMdns(this, AdbMdns.TLS_CONNECT, port -> {
            if (destroyed.get()) return;
            updatePort(connectPortInput, connectEntry, port);
            updateDiscoveryStatus();
        });
        pairDiscovery.start();
        connectDiscovery.start();
    }

    private void restartDiscovery() {
        if (busy.get()) return;
        cancelPairingNotification();
        if (pairDiscovery != null) pairDiscovery.stop();
        if (connectDiscovery != null) connectDiscovery.stop();
        updatePort(pairPortInput, pairEntry, 0);
        updatePort(connectPortInput, connectEntry, 0);
        updateDiscoveryStatus();
        main.removeCallbacks(restartScan);
        main.postDelayed(restartScan, 350L);
    }

    private void updateDiscoveryStatus() {
        if (discoveryStatus == null) return;
        String pair = pairEntry.discovered > 0 ? String.valueOf(pairEntry.discovered) : "等待中";
        String connect = connectEntry.discovered > 0 ? String.valueOf(connectEntry.discovered) : "等待中";
        discoveryStatus.setText(getString(R.string.wireless_discovery_status, pair, connect));
    }

    private void pairAndStart() {
        int pairPort = currentPairPort();
        String code = codeInput.getText().toString().trim();
        int connectPort = manualConnectPort();
        if (connectPort < 0) return;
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
            boolean pairingStage = true;
            try {
                AdbPairingClient.selfCheck();
                AdbKey key = new AdbKey(getApplicationContext());
                AdbPairingClient pairing = new AdbPairingClient("127.0.0.1", pairPort, code, key);
                pairing.start();
                AdbKey.markPaired(getApplicationContext());
                postStatus("配对成功，正在启动副屏服务…", ACCENT);
                main.post(() -> {
                    if (destroyed.get()) return;
                    cancelPairingNotification();
                    pairingExpanded = false;
                    refreshState();
                });

                pairingStage = false;
                int port = connectPort > 0 ? connectPort : waitForConnectPort(6_000L);
                if (port <= 0) {
                    throw new IOException("配对成功，但还没有发现连接端口。请回到系统无线调试页面查看连接端口，填入后点「已配对，直接启动」。");
                }
                startServiceWithKey(key, port);
                succeeded();
            } catch (Throwable failure) {
                failed(failure, pairingStage);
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
        int knownPort = manualConnectPort();
        if (knownPort < 0) return;
        if (!beginBusy()) return;
        setStatus("正在发现本机无线调试端口…", ACCENT);
        worker.execute(() -> {
            try {
                int connectPort = knownPort > 0 ? knownPort : waitForConnectPort(5_000L);
                if (connectPort <= 0) {
                    throw new IOException("没有发现连接端口。请打开系统「无线调试」页面后重试，或展开「重新配对」手填连接端口，再收起后直接启动。");
                }
                postStatus("正在连接本机无线调试…", ACCENT);
                AdbKey key = new AdbKey(getApplicationContext());
                startServiceWithKey(key, connectPort);
                succeeded();
            } catch (Throwable failure) {
                failed(failure, false);
            } finally {
                endBusy();
            }
        });
    }

    private void startServiceWithKey(AdbKey key, int port) throws Exception {
        EmbeddedLauncher.start(key, port, destroyed::get, attempt ->
                postStatus("正在通过本机无线调试启动副屏服务（" + attempt + "/3）…", ACCENT));
    }

    private int waitForConnectPort(long timeoutMillis) throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + timeoutMillis;
        while (SystemClock.uptimeMillis() < deadline && !destroyed.get()) {
            int port = connectEntry.discovered;
            if (port > 0) return port;
            Thread.sleep(200L);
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
        if (destroyed.get()) return;
        if (!pairingStage && WirelessErrors.keyRejected(failure)) {
            AdbKey.clearPaired(getApplicationContext());
            main.post(this::refreshState);
        }
        Log.w(TAG, "无线启动失败", failure);
        postStatus(WirelessErrors.message(failure, pairingStage), WARN);
    }

    private void openWirelessSettingsWithPermission() {
        if (canNotify()) openWirelessSettings();
        else requestNotificationAccess(true);
    }

    private void openWirelessSettings() {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        intent.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
        try {
            startActivity(intent);
            int port = currentPairPort();
            if (port > 0) postPairingNotification(port);
            else postWaitingNotification();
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
            requestNotificationAccess(false);
            return;
        }
        showPairingNotification();
    }

    private int currentPairPort() {
        return pairEntry.manual ? parsePort(pairPortInput) : pairEntry.discovered;
    }

    // 自动端口可能在配对过程中失效。只对手工指定的连接端口做快照。
    private int manualConnectPort() {
        if (!connectEntry.manual) return 0;
        int port = parsePort(connectPortInput);
        if (port < 0) {
            pairingExpanded = true;
            refreshState();
            setStatus("连接端口应在 1 到 65535 之间，清空可使用自动发现。", WARN);
            connectPortInput.requestFocus();
        }
        return port;
    }

    private void showPairingNotification() {
        int port = currentPairPort();
        if (port <= 0) {
            setStatus(pairEntry.manual ? "配对端口应在 1 到 65535 之间，清空可使用自动发现。"
                    : "还没有发现配对端口。请先打开系统「使用配对码配对设备」弹窗，等待配对端口出现。", WARN);
            return;
        }
        postPairingNotification(port);
    }

    private void postWaitingNotification() {
        if (!canNotify() || busy.get() || WirelessPairingService.isActive()) return;
        clearReply();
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
        WirelessPairingService.postNotice(this, WirelessPairingService.PAIRING_NOTIFICATION_ID, notification);
    }

    private void postPairingNotification(int port) {
        if (!canNotify() || busy.get() || WirelessPairingService.isActive()) return;
        // 连接端口由服务在配对成功后重新发现，避免更新正在输入的通知或沿用旧端口。
        int connectPort = manualConnectPort();
        if (connectPort < 0) return;
        clearReply();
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
        if (WirelessPairingService.postNotice(this,
                WirelessPairingService.PAIRING_NOTIFICATION_ID, notification)) {
            notificationPort = port;
            notificationReply = replyPending;
        } else {
            replyPending.cancel();
        }
    }

    private void cancelPairingNotification() {
        if (!WirelessPairingService.isActive()) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.cancel(WirelessPairingService.PAIRING_NOTIFICATION_ID);
        }
        clearReply();
    }

    private void clearReply() {
        if (notificationReply != null) notificationReply.cancel();
        notificationReply = null;
        notificationPort = 0;
    }

    private boolean canNotify() {
        return WirelessPairingService.noticeAccess(this) == NoticeAccess.ALLOWED;
    }

    private void requestNotificationAccess(boolean openWireless) {
        openWirelessAfterPermission = openWireless;
        NoticeAccess access = WirelessPairingService.noticeAccess(this);
        if (access == NoticeAccess.UNAVAILABLE || access == NoticeAccess.ALLOWED) {
            afterNotificationRequest(access);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && access == NoticeAccess.NEED_PERMISSION && !askedForNotifications) {
            askedForNotifications = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
            return;
        }
        boolean channelDisabled = access == NoticeAccess.CHANNEL_DISABLED;
        Intent settings = new Intent(channelDisabled
                ? Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS : Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        if (channelDisabled) settings.putExtra(Settings.EXTRA_CHANNEL_ID, WirelessPairingService.CHANNEL_ID);
        try {
            returningFromNoticeSettings = true;
            startActivity(settings);
        } catch (RuntimeException failure) {
            returningFromNoticeSettings = false;
            afterNotificationRequest(access);
        }
    }

    private boolean beginBusy() {
        if (WirelessPairingService.isActive()) {
            setStatus("正在处理通知栏配对，请稍候…", ACCENT);
            return false;
        }
        if (!busy.compareAndSet(false, true)) return false;
        cancelPairingNotification();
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

    static final class PortEntry {
        volatile int discovered;
        boolean manual;
        private boolean filling;

        boolean discover(int port) {
            discovered = port;
            return !manual;
        }

        boolean edit(boolean hasText) {
            if (filling) return false;
            manual = hasText;
            return true;
        }
    }

    private void watchPort(EditText field, PortEntry entry) {
        field.addTextChangedListener(new SimpleWatcher(() -> {
            if (entry.edit(field.length() > 0) && notificationPort > 0) cancelPairingNotification();
        }));
    }

    private void updatePort(EditText field, PortEntry entry, int port) {
        if (!entry.discover(port)) return;
        entry.filling = true;
        try {
            field.setText(port > 0 ? String.valueOf(port) : "");
            if (port > 0) field.setSelection(field.length());
        } finally {
            entry.filling = false;
        }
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
