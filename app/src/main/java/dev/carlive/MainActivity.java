package dev.carlive;

import static dev.carlive.Palette.*;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import rikka.shizuku.Shizuku;

public final class MainActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final int CAPTURE = 10, SOUND = 11, NOTIFY = 12, PRIVILEGE = 13;
    private static final String USB_PERMISSION = "dev.carlive.USB_PERMISSION";
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Catalog catalog;
    private LinearLayout page, scenes;
    private TextView state, stats, heroHint, accessInfo;
    private Button desktop, mirror, primary, left, right, permission, audio, ratio, density, coords, keys;
    private FrameLayout frame;
    private TextureView video;
    private Dashboard artwork;
    private EditText input;
    private Surface surface;
    private DriveService attached;
    private boolean started;
    private boolean collapsed;
    private boolean waitingForUsb;
    private int lastWidth, lastHeight;
    private AlertDialog appPicker;
    private final Runnable catalogChanged = () -> {
        if (artwork.isShown()) artwork.invalidate();
        if (appPicker != null && appPicker.isShowing()) appPicker.getListView().invalidateViews();
    };
    private final Runnable update = new Runnable() {
        @Override public void run() {
            refresh();
            main.postDelayed(this, 650);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        catalog = Catalog.shared(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BASE);
        scroll.setOnApplyWindowInsetsListener((view, bars) -> {
            Insets safe = bars.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });
        page = stack();
        page.setPadding(dp(EDGE), dp(16), dp(EDGE), dp(34));
        scroll.addView(page, new FrameLayout.LayoutParams(MATCH, WRAP));
        setContentView(scroll);
        makeHeader();
        makePreview();
        makeScenes();
        makePreferences();
        waitingForUsb = saved != null && saved.getBoolean(USB_PERMISSION);
        Shizuku.addRequestPermissionResultListener(granted);
        handleUsb(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleUsb(intent);
    }

    private void handleUsb(Intent intent) {
        if (USB_PERMISSION.equals(intent.getAction()) && waitingForUsb) {
            waitingForUsb = false;
            UsbAccessory port = DriveService.accessory(this);
            if (port != null && getSystemService(UsbManager.class).hasPermission(port)) permissionFlow();
            else toast("USB 配件授权未通过");
            return;
        }
        if (!UsbManager.ACTION_USB_ACCESSORY_ATTACHED.equals(intent.getAction())) return;
        UsbAccessory port = DriveService.accessory(this);
        if (port == null) return;
        if (DriveService.current != null) {
            try { DriveService.current.connectUsb(); }
            catch (IOException | RuntimeException error) { toast("USB 配件未接通，请重新授权"); }
        } else DriveService.lastResult = "已发现 CarLife 配件，请开启投屏";
    }

    private int dp(float value) { return Math.round(getResources().getDisplayMetrics().density * value); }

    private LinearLayout stack() {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        return group;
    }

    private void place(LinearLayout parent, View view, int gap, int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, height > 0 ? dp(height) : WRAP);
        params.topMargin = dp(gap);
        parent.addView(view, params);
    }

    private LinearLayout row(LinearLayout parent, int gap) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        place(parent, row, gap, 0);
        return row;
    }

    private void portion(LinearLayout parent, View view, float weight, int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, height > 0 ? dp(height) : WRAP, weight);
        if (parent.getChildCount() > 0) params.setMarginStart(dp(8));
        parent.addView(view, params);
    }

    private TextView text(String caption, int size, int color, boolean strong) {
        TextView label = new TextView(this);
        label.setText(caption);
        label.setTextColor(color);
        label.setTextSize(size);
        label.setLineSpacing(0, 1.12f);
        if (strong) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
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
        style(button, PANEL, INK);
        return button;
    }

    private void style(Button button, int background, int color) {
        String tag = background + "/" + color;
        if (tag.equals(button.getTag())) return;
        button.setTag(tag);
        button.setTextColor(color);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x44b5dfff), tile(background, dp(14)), null));
    }

    private void heading(LinearLayout parent, String title) {
        place(parent, text(title, 18, INK, true), 24, 0);
    }

    private void makeHeader() {
        LinearLayout line = row(page, 0);
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.mark);
        mark.setContentDescription("行屏应用图标");
        line.addView(mark, new LinearLayout.LayoutParams(dp(36), dp(36)));
        portion(line, text("行屏", TITLE, INK, true), 1, 0);
        TextView badge = text("CarLife  /  USB", LABEL, ACCENT, true);
        badge.setBackground(tile(PANEL, dp(20)));
        badge.setPadding(dp(13), dp(6), dp(13), dp(6));
        line.addView(badge);
        state = text("", 24, INK, true);
        place(page, state, 20, 0);
        stats = text("", LABEL, MUTED, false);
        place(page, stats, 5, 0);
    }

    private void makePreview() {
        frame = new FrameLayout(this);
        frame.setBackground(tile(PANEL, dp(ROUND)));
        frame.setClipToOutline(true);
        artwork = new Dashboard(this, catalog, null, null);
        frame.addView(artwork);
        video = new TextureView(this) {
            @Override public boolean onTouchEvent(MotionEvent event) {
                DriveService service = DriveService.current;
                if (service == null || service.mirror) return false;
                int kind = event.getActionMasked();
                boolean active = kind != MotionEvent.ACTION_UP && kind != MotionEvent.ACTION_CANCEL;
                getParent().requestDisallowInterceptTouchEvent(active);
                MotionEvent remote = MotionEvent.obtain(event);
                Matrix transform = new Matrix();
                transform.setScale((float) service.width() / getWidth(), (float) service.height() / getHeight());
                remote.transform(transform);
                try { service.route(remote); }
                finally { remote.recycle(); }
                if (kind == MotionEvent.ACTION_UP) performClick();
                return true;
            }

            @Override public boolean performClick() { super.performClick(); return true; }
        };
        video.setSurfaceTextureListener(this);
        video.setVisibility(View.GONE);
        video.setContentDescription("车载桌面实时预览，可直接触摸");
        frame.addView(video);
        place(page, frame, 16, 188);
        frame.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> sizeFrame());
        heroHint = text("", LABEL, MUTED, false);
        heroHint.setGravity(Gravity.CENTER_VERTICAL);
        heroHint.setOnClickListener(view -> {
            if (attached == null || attached.mirror) return;
            collapsed = !collapsed;
            attached.preview(collapsed ? null : surface);
            refresh();
        });
        place(page, heroHint, 9, 0);
        LinearLayout choices = row(page, 16);
        choices.setPadding(dp(4), dp(4), dp(4), dp(4));
        choices.setBackground(tile(PANEL, dp(16)));
        desktop = action("独立桌面", () -> mode(false));
        mirror = action("手机直投", () -> mode(true));
        portion(choices, desktop, 1, 44);
        portion(choices, mirror, 1, 44);
        primary = action("开启有线投屏", this::toggle);
        primary.setTextSize(17);
        place(page, primary, GAP, 54);
    }

    private void makeScenes() {
        scenes = stack();
        place(page, scenes, 0, 0);
        heading(scenes, "双屏控制");
        accessInfo = text("", LABEL, MUTED, false);
        place(scenes, accessInfo, 6, 0);
        permission = action("启动副屏服务", this::grant);
        place(scenes, permission, 10, 48);
        LinearLayout targets = row(scenes, GAP);
        left = action("", () -> choose(0));
        right = action("", () -> choose(1));
        portion(targets, left, 1, 52);
        portion(targets, right, 1, 52);
        LinearLayout modes = row(scenes, 9);
        portion(modes, action("全屏导航", () -> control(board -> board.shortcut(0))), 1, 48);
        portion(modes, action("双屏打开", () -> control(Dashboard::scene)), 1, 48);
        ratio = action("", () -> {
            catalog.prefs.edit().putInt(Catalog.RATIO, catalog.ratio() == 60 ? 50 : 60).apply();
            reload();
        });
        portion(modes, ratio, .88f, 48);
        LinearLayout more = row(scenes, 9);
        portion(more, action("主页", () -> control(Dashboard::home)), .8f, 48);
        portion(more, action("返回", () -> control(Dashboard::back)), .8f, 48);
        portion(more, action("移到车机", this::transfer), 1.2f, 48);
        LinearLayout typing = row(scenes, GAP);
        input = new EditText(this);
        input.setHint("输入文字到当前分屏");
        input.setHintTextColor(MUTED);
        input.setTextSize(BODY);
        input.setSingleLine();
        input.setBackground(tile(PANEL, dp(14)));
        input.setPadding(dp(16), 0, dp(8), 0);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setSaveEnabled(false);
        portion(typing, input, 2.3f, 50);
        portion(typing, action("粘贴", () -> control(this::paste)), .8f, 50);
        place(scenes, text("先点选车机输入框。粘贴会替换手机剪贴板，部分应用可能拒绝输入。", LABEL, MUTED, false), 8, 0);
    }

    private void makePreferences() {
        heading(page, "连接设置");
        audio = action("", () -> {
            if (DriveService.current != null) { toast("请先停止投屏，再切换音频"); return; }
            flip(Catalog.PCM);
        });
        place(page, audio, 12, 48);
        place(page, text("系统输出可配合车载蓝牙。USB PCM 开始发送时会暂时静音手机媒体，暂停、断线或停止投屏后恢复。部分应用可能禁止采集。", LABEL, MUTED, false), 9, 0);
        LinearLayout options = row(page, 12);
        density = action("", () -> {
            int dpi = catalog.dpi();
            catalog.prefs.edit().putInt(Catalog.DENSITY, dpi == 160 ? 200 : dpi == 200 ? 240 : dpi == 240 ? 280 : 160).apply();
            reload();
        });
        coords = action("", () -> flip(Catalog.NORMALIZED));
        portion(options, density, 1, 48);
        portion(options, coords, 1, 48);
        keys = action("", () -> flip(Catalog.ALT_KEYS));
        place(page, keys, 10, 48);
        place(page, action("手机直投 · 触控辅助设置", () -> new AlertDialog.Builder(this)
                .setTitle("启用直投反控")
                .setMessage("允许可信车机在整屏共享期间对手机执行点击、滑动和返回。服务不读取窗口内容，锁屏时不派发手势。请停车后操作。")
                .setPositiveButton("前往设置", (dialog, which) -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                .setNegativeButton("取消", null).show()), 10, 48);
        place(page, text("需要快捷迁移时，在系统下拉快捷设置里添加「移到车机」。点按后会把手机当前应用移到选中的分屏。", LABEL, MUTED, false), 18, 0);
        place(page, text("停车后接入可信车机的 USB 数据口，开启调试并进入原车 CarLife。调试通道使用本地端口，同机应用也可能连接。结束后请停止投屏，断开不再使用的调试授权。", LABEL, MUTED, false), 12, 0);
    }

    private void flip(String key) {
        catalog.prefs.edit().putBoolean(key, !catalog.enabled(key)).apply();
        refresh();
    }

    private void mode(boolean value) {
        if (DriveService.current != null) { toast("请先停止投屏，再切换模式"); return; }
        catalog.prefs.edit().putBoolean(Catalog.MIRROR, value).apply();
        refresh();
    }

    private void reload() {
        if (attached != null && attached.board != null) attached.board.refresh();
        artwork.invalidate();
        refresh();
    }

    private void control(Consumer<Dashboard> action) {
        if (attached == null || attached.board == null) { toast("请先开启独立桌面"); return; }
        action.accept(attached.board);
    }

    private void paste(Dashboard board) {
        String value = input.getText().toString();
        if (value.isEmpty()) { input.requestFocus(); return; }
        ClipData clip = ClipData.newPlainText("行屏", value);
        if (Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        board.paste(success -> main.post(() -> {
            if (Boolean.TRUE.equals(success)) input.setText("");
            else toast("已复制，请先打开目标应用并点选输入框");
        }));
    }

    private void choose(int slot) {
        List<Catalog.Entry> entries = catalog.items;
        if (entries.isEmpty()) { toast(catalog.loading() ? "正在加载应用…" : "没有可启动的应用"); return; }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1) {
            @Override public View getView(int position, View reused, ViewGroup parent) {
                TextView view = (TextView) super.getView(position, reused, parent);
                // 每次绑定都覆盖旧图标，复用行不会收到上一个应用的异步结果。
                BitmapDrawable cached = catalog.icon(entries.get(position));
                Drawable icon = cached == null ? new ColorDrawable(PANEL)
                        : new BitmapDrawable(getResources(), cached.getBitmap());
                icon.setBounds(0, 0, dp(32), dp(32));
                view.setCompoundDrawablesRelative(icon, null, null, null);
                view.setCompoundDrawablePadding(dp(14));
                return view;
            }
        };
        for (Catalog.Entry item : entries) adapter.add(item.label());
        appPicker = new AlertDialog.Builder(this).setTitle(slot == 0 ? "选择左屏应用" : "选择右屏应用")
                .setAdapter(adapter, (dialog, index) -> {
                    Catalog.Entry selected = entries.get(index);
                    if (!catalog.items.contains(selected)) {
                        toast("应用已变化，请重新选择");
                        return;
                    }
                    catalog.select(slot, selected);
                    reload();
                }).setOnDismissListener(dialog -> {
                    if (dialog == appPicker) appPicker = null;
                }).show();
    }

    private void transfer() {
        if (attached == null || attached.panels == null || !attached.panels.ready()) {
            toast("请先开启独立桌面并启动副屏服务"); return;
        }
        attached.panels.recent(result -> main.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            List<String> names = new ArrayList<>(), tasks = new ArrayList<>();
            for (String task : result) {
                for (Catalog.Entry entry : catalog.items) {
                    if (!task.endsWith(":" + entry.pkg())) continue;
                    names.add(entry.label());
                    tasks.add(task);
                    break;
                }
            }
            if (tasks.isEmpty()) { toast("没有可迁移的普通任务，或系统不支持"); return; }
            new AlertDialog.Builder(this).setTitle("移到当前分屏")
                    .setItems(names.toArray(new String[0]), (dialog, index) -> control(board -> board.move(tasks.get(index))))
                    .setNegativeButton("取消", null).show();
        }));
    }

    private final Shizuku.OnRequestPermissionResultListener granted = (request, result) -> {
        if (request != PRIVILEGE) return;
        if (result == PackageManager.PERMISSION_GRANTED && attached != null && attached.panels != null) attached.panels.connect();
        refresh();
    };

    private void grant() {
        if (PanelConnection.embeddedOutdated()) {
            startActivity(new Intent(this, WirelessStartActivity.class));
            return;
        }
        if (attached != null && attached.panels != null) attached.panels.connect();
        if (attached != null && attached.panels != null && attached.panels.ready()) {
            refresh();
            return;
        }
        if (PanelConnection.embeddedAvailable()) {
            toast("内置副屏服务已就绪，开启独立桌面后会自动连接");
            refresh();
            return;
        }
        if (PanelConnection.authorized()) {
            if (attached != null && attached.panels != null) attached.panels.connect();
            else toast("已获 Shizuku 授权，开启独立桌面后会自动连接");
            refresh();
            return;
        }
        startActivity(new Intent(this, WirelessStartActivity.class));
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean(USB_PERMISSION, waitingForUsb);
    }

    private void toggle() {
        if (DriveService.current != null) { DriveService.current.finish("已停止投屏"); return; }
        UsbAccessory port = DriveService.accessory(this);
        UsbManager manager = getSystemService(UsbManager.class);
        if (port != null && !manager.hasPermission(port)) {
            waitingForUsb = true;
            manager.requestPermission(port, PendingIntent.getActivity(this, 0,
                    new Intent(this, MainActivity.class).setAction(USB_PERMISSION), PendingIntent.FLAG_IMMUTABLE));
            return;
        }
        permissionFlow();
    }

    private void permissionFlow() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !catalog.enabled("askedNotifications")) {
            catalog.prefs.edit().putBoolean("askedNotifications", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFY);
        } else if (catalog.enabled(Catalog.PCM) && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, SOUND);
        } else if (catalog.enabled(Catalog.MIRROR) || catalog.enabled(Catalog.PCM)) {
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            Intent request = Build.VERSION.SDK_INT >= 34
                    ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    : manager.createScreenCaptureIntent();
            startActivityForResult(request, CAPTURE);
        } else startDrive(null);
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code == SOUND && (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED)) {
            toast("未授权音频采集，可切换至系统音频");
            return;
        }
        if (code == NOTIFY || code == SOUND) permissionFlow();
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != CAPTURE) return;
        if (result == RESULT_OK && data != null) startDrive(data);
        else toast("系统共享已取消");
    }

    private void startDrive(Intent consent) {
        if (catalog.enabled(Catalog.MIRROR) && MirrorGestures.connected != null) {
            new AlertDialog.Builder(this).setTitle("本次允许车机反控手机？")
                    .setMessage("反控可以点击、滑动和返回。仅在已接入可信车机时允许，本机其他应用也可能访问调试端口。")
                    .setPositiveButton("允许本次反控", (dialog, which) -> startDrive(consent, true))
                    .setNegativeButton("仅共享画面", (dialog, which) -> startDrive(consent, false))
                    .setNeutralButton("取消", null).show();
            return;
        }
        startDrive(consent, false);
    }

    private void startDrive(Intent consent, boolean allowInput) {
        Intent start = new Intent(this, DriveService.class)
                .putExtra(DriveService.ALLOW_INPUT, allowInput)
                .putExtra(Catalog.MIRROR, catalog.enabled(Catalog.MIRROR)).putExtra(Catalog.PCM, catalog.enabled(Catalog.PCM));
        if (consent != null) start.putExtra(DriveService.CAPTURE, consent);
        startForegroundService(start);
        primary.setEnabled(false);
        main.postDelayed(() -> primary.setEnabled(true), 800);
    }

    private void sizeFrame() {
        int width = frame.getWidth();
        if (width == 0) return;
        int height = Math.round(width * 9f / 16);
        if (attached != null && !attached.mirror && attached.width() > 0) {
            height = Math.max(1, Math.round((float) width * attached.height() / attached.width()));
        }
        if (width == lastWidth && height == lastHeight) return;
        lastWidth = width;
        lastHeight = height;
        ViewGroup.LayoutParams params = frame.getLayoutParams();
        params.height = height;
        frame.setLayoutParams(params);
    }

    private void refresh() {
        DriveService service = DriveService.current;
        boolean running = service != null;
        boolean straight = running ? service.mirror : catalog.enabled(Catalog.MIRROR);
        if (attached != service) {
            if (attached != null) attached.preview(null);
            attached = service;
            if (running && !collapsed && surface != null) service.preview(surface);
        }
        state.setText(running ? service.state() : DriveService.lastResult.isEmpty() ? "准备连接车机" : DriveService.lastResult);
        stats.setText(running ? service.details() : "使用 USB 数据线连接，进入原车 CarLife");
        boolean live = running && !straight;
        video.setVisibility(live && !collapsed ? View.VISIBLE : View.GONE);
        artwork.setVisibility(live ? View.GONE : View.VISIBLE);
        frame.setVisibility(straight || (live && collapsed) ? View.GONE : View.VISIBLE);
        sizeFrame();
        heroHint.setClickable(live);
        heroHint.setFocusable(live);
        heroHint.setMinimumHeight(live ? dp(44) : 0);
        heroHint.setTextColor(live ? ACCENT : MUTED);
        if (straight) {
            if (running) heroHint.setText(service.allowInput && MirrorGestures.connected != null
                    ? "已允许本次反控 · 留意手机通知隐私" : "仅共享画面 · 留意手机通知隐私");
            else heroHint.setText(Build.VERSION.SDK_INT >= 34
                    ? "共享整个手机屏幕，按比例铺满车机画面，超出边缘会裁剪，建议横屏使用；Android 14 及以上按实际采集尺寸映射反控。启用触控辅助后可选择反控。"
                    : "共享整个手机屏幕，按比例铺满车机画面，超出边缘会裁剪，建议横屏使用；当前版本按主屏尺寸估算反控坐标。启用触控辅助后可选择反控。");
        } else {
            heroHint.setText(!live ? "桌面预览 · 手机可独立使用其他应用" :
                    collapsed ? "展开实时预览" : "收起预览   ·   轻触画面可遥控桌面");
        }
        style(desktop, straight ? PANEL : RAISED, straight ? MUTED : ACCENT);
        style(mirror, straight ? RAISED : PANEL, straight ? ACCENT : MUTED);
        desktop.setSelected(!straight);
        mirror.setSelected(straight);
        primary.setText(running ? "停止投屏" : "开启有线投屏");
        style(primary, running ? RAISED : ACCENT, running ? WARN : DARK);
        scenes.setVisibility(straight ? View.GONE : View.VISIBLE);
        boolean embedded = PanelConnection.embeddedAvailable();
        boolean outdated = PanelConnection.embeddedOutdated();
        boolean authorized = PanelConnection.authorized();
        boolean ready = running && service.panels != null && service.panels.ready();
        if (ready) service.panels.refreshDiagnostics();
        String source = ready && service.panels.embedded() ? "内置副屏服务已连接 · " : "Shizuku 副屏服务已连接 · ";
        accessInfo.setText(ready ? source + service.panels.diagnostics() :
                outdated ? "内置副屏服务版本较旧 · 请点「重新启动副屏服务」" :
                embedded ? "内置副屏服务已就绪 · 开启投屏后连接副屏" :
                authorized ? "已获 Shizuku 授权 · 开启投屏后连接副屏" :
                "第三方应用分屏和任务迁移需要先在手机内启动副屏服务");
        permission.setVisibility(!outdated && (embedded || authorized) ? View.GONE : View.VISIBLE);
        permission.setText(outdated ? "重新启动副屏服务" : "启动副屏服务");
        left.setText(getString(R.string.left_slot, catalog.title(0)));
        right.setText(getString(R.string.right_slot, catalog.title(1)));
        ratio.setText(catalog.ratio() == 60 ? "比例 6:4" : "比例 5:5");
        density.setText(getString(R.string.panel_dpi, catalog.dpi()));
        coords.setText(catalog.enabled(Catalog.NORMALIZED) ? "坐标  万分比" : "坐标  像素");
        keys.setText(catalog.enabled(Catalog.ALT_KEYS) ? "方控 14  ·  播放 / 暂停" : "方控 14  ·  返回");
        audio.setText(catalog.enabled(Catalog.PCM) ? "音频  ·  USB PCM" : "音频  ·  系统输出 / 蓝牙");
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        catalog.observe(catalogChanged);
        catalog.refresh();
        if (appPicker != null && appPicker.isShowing()) appPicker.getListView().invalidateViews();
        main.post(update);
        if (attached != null && !collapsed && surface != null) attached.preview(surface);
    }

    @Override protected void onStop() {
        started = false;
        main.removeCallbacks(update);
        catalog.unobserve(catalogChanged);
        if (attached != null) attached.preview(null);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (appPicker != null) appPicker.dismiss();
        Shizuku.removeRequestPermissionResultListener(granted);
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        surface = new Surface(texture);
        if (attached != null && started && !collapsed) attached.preview(surface);
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        if (attached != null) attached.preview(null);
        if (surface != null) surface.release();
        surface = null;
        return true;
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) { }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) { }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
}
