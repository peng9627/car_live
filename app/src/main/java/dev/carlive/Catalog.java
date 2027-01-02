package dev.carlive;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class Catalog {
    // 手机界面和投屏服务各自持有强引用，双方都结束后允许目录与监听器一起释放。
    private static WeakReference<Catalog> cached = new WeakReference<>(null);
    static final String LEFT = "left", RIGHT = "right";
    static final String RATIO = "ratio", DENSITY = "dpi", NORMALIZED = "normalized";
    static final String PCM = "pcm", MIRROR = "mirror", ALT_KEYS = "alt_keys";
    final SharedPreferences prefs;
    List<Entry> items = Collections.emptyList();
    record Entry(String component, String label, String sourcePath, int iconId) {
        String pkg() { return component.substring(0, component.indexOf('/')); }
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<Runnable> observers = new LinkedHashSet<>();
    private final CatalogLoader<Entry, BitmapDrawable> loader;
    private Configuration configuration;
    private boolean loading = true;
    private boolean redrawPending;
    private final Runnable redraw = () -> {
        redrawPending = false;
        for (Runnable observer : new ArrayList<>(observers)) observer.run();
    };
    private final Runnable scan;
    private final BroadcastReceiver changes = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (observers.isEmpty()) return;
            String pkg = intent.getData() == null ? null : intent.getData().getSchemeSpecificPart();
            loader.invalidate(entry -> pkg == null || entry.pkg().equals(pkg));
            // 一次应用更新通常有多条广播，合并成一次目录查询。
            scheduleScan(200);
        }
    };

    private Catalog(Context context) {
        app = context;
        prefs = context.getSharedPreferences("dashboard", Context.MODE_PRIVATE);
        ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), job -> new Thread(() -> {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                    job.run();
                }, "CarLive-catalog"));
        worker.allowCoreThreadTimeOut(true);
        // 96 个 128×128 ARGB 图标最多约 6 MiB，不保留所有应用的原始 Drawable。
        loader = new CatalogLoader<>(worker, main::post, this::query, this::loadIcon, next -> {
            if (next != null) items = next;
            loading = false;
            notifyChanged();
        }, this::notifyChanged, 96);
        scan = loader::refresh;
    }

    void observe(Runnable observer) {
        if (!observers.add(observer) || observers.size() != 1) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addDataScheme("package");
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(changes, filter, Context.RECEIVER_NOT_EXPORTED);
        else app.registerReceiver(changes, filter);
        refresh();
    }

    void unobserve(Runnable observer) {
        if (!observers.remove(observer) || !observers.isEmpty()) return;
        app.unregisterReceiver(changes);
        main.removeCallbacks(scan);
        main.removeCallbacks(redraw);
        redrawPending = false;
        loader.invalidate(entry -> true);
    }

    void refresh() {
        Configuration now = app.getResources().getConfiguration();
        if (configuration == null || configuration.densityDpi != now.densityDpi
                || configuration.uiMode != now.uiMode || !configuration.getLocales().equals(now.getLocales())) {
            configuration = new Configuration(now);
            loader.invalidate(entry -> true);
        }
        scheduleScan(0);
    }

    private void scheduleScan(long delay) {
        loading = true;
        main.removeCallbacks(scan);
        main.postDelayed(scan, delay);
    }

    private void notifyChanged() {
        if (redrawPending || observers.isEmpty()) return;
        redrawPending = true;
        main.postDelayed(redraw, 32);
    }

    boolean loading() { return loading && items.isEmpty(); }

    BitmapDrawable icon(Entry entry) { return loader.icon(entry); }

    private List<Entry> query() {
        PackageManager manager = app.getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<Entry> next = new ArrayList<>();
        try {
            for (ResolveInfo info : manager.queryIntentActivities(intent, 0)) {
                if (info.activityInfo == null || !info.activityInfo.exported
                        || app.getPackageName().equals(info.activityInfo.packageName)) continue;
                String name = new ComponentName(info.activityInfo.packageName, info.activityInfo.name).flattenToString();
                String label = info.activityInfo.packageName;
                try {
                    CharSequence value = info.loadLabel(manager);
                    if (value != null) label = value.toString();
                } catch (RuntimeException ignored) { /* 更新或卸载期间名称资源可能已失效。 */ }
                next.add(new Entry(name, label, info.activityInfo.applicationInfo.sourceDir, info.getIconResource()));
            }
        } catch (RuntimeException failure) {
            Log.w("CarLive", "读取可启动应用列表失败", failure);
            return null;
        }
        Collator collator = Collator.getInstance();
        next.sort((a, b) -> {
            int order = collator.compare(a.label, b.label);
            return order != 0 ? order : a.component.compareTo(b.component);
        });
        return next;
    }

    private BitmapDrawable loadIcon(Entry entry) {
        PackageManager manager = app.getPackageManager();
        try {
            Drawable icon = entry.iconId == 0 ? null : manager.getDrawable(entry.pkg(), entry.iconId, null);
            if (icon == null) icon = manager.getActivityIcon(ComponentName.unflattenFromString(entry.component));
            Bitmap bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888);
            icon.setBounds(0, 0, bitmap.getWidth(), bitmap.getHeight());
            icon.draw(new Canvas(bitmap));
            return new BitmapDrawable(app.getResources(), bitmap);
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            return null;
        }
    }

    static synchronized Catalog shared(Context context) {
        Catalog current = cached.get();
        if (current == null) {
            current = new Catalog(context.getApplicationContext());
            cached = new WeakReference<>(current);
        }
        return current;
    }

    Entry selected(int slot) {
        String selected = prefs.getString(slot == 0 ? LEFT : RIGHT, "");
        for (Entry item : items) if (item.component.equals(selected)) return item;
        String[] choices = slot == 0
                ? new String[]{"com.autonavi.minimap", "com.baidu.BaiduMap", "com.google.android.apps.maps"}
                : new String[]{"com.netease.cloudmusic", "com.tencent.qqmusic", "com.google.android.apps.youtube.music"};
        for (String choice : choices) {
            for (Entry item : items) if (item.pkg().equals(choice)) return item;
        }
        return null;
    }

    String title(int slot) {
        Entry item = selected(slot);
        return item == null ? (slot == 0 ? "选择导航" : "选择音乐") : item.label;
    }

    void select(int slot, Entry item) {
        prefs.edit().putString(slot == 0 ? LEFT : RIGHT, item.component).apply();
    }

    int ratio() { return prefs.getInt(RATIO, 60); }
    int dpi() { return prefs.getInt(DENSITY, 200); }
    boolean enabled(String name) { return prefs.getBoolean(name, false); }
}
