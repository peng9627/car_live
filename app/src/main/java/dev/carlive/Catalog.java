package dev.carlive;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;

import java.util.ArrayList;
import java.util.List;

final class Catalog {
    private static volatile Catalog cached;
    private static volatile Context cachedContext;
    static final String LEFT = "left", RIGHT = "right";
    static final String RATIO = "ratio", DENSITY = "dpi", NORMALIZED = "normalized";
    static final String PCM = "pcm", MIRROR = "mirror", ALT_KEYS = "alt_keys";
    final SharedPreferences prefs;
    final List<Entry> items = new ArrayList<>();
    record Entry(String component, String label, Drawable icon) {
        String pkg() { return component.substring(0, component.indexOf('/')); }
    }

    Catalog(Context context) {
        prefs = context.getSharedPreferences("dashboard", Context.MODE_PRIVATE);
        PackageManager manager = context.getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = manager.queryIntentActivities(intent, 0);
        apps.sort(new ResolveInfo.DisplayNameComparator(manager));
        for (ResolveInfo app : apps) {
            if (!app.activityInfo.exported || app.activityInfo.packageName.equals(context.getPackageName())) continue;
            String name = new ComponentName(app.activityInfo.packageName, app.activityInfo.name).flattenToString();
            items.add(new Entry(name, app.loadLabel(manager).toString(), app.loadIcon(manager)));
        }
    }

    static Catalog shared(Context context) {
        Context app = context.getApplicationContext();
        Catalog current = cached;
        if (current != null && cachedContext == app) return current;
        synchronized (Catalog.class) {
            if (cached == null || cachedContext != app) {
                cached = new Catalog(app);
                cachedContext = app;
            }
            return cached;
        }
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
