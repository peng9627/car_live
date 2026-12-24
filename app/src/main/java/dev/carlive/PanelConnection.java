package dev.carlive;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.RemoteException;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import rikka.shizuku.Shizuku;

final class PanelConnection implements ServiceConnection {
    private final Shizuku.UserServiceArgs args;
    private final Consumer<String> message;
    private final ExecutorService commands = Executors.newSingleThreadExecutor();
    private volatile IPanes remote;
    private boolean requested;

    PanelConnection(Context context, Consumer<String> message) {
        this.message = message;
        args = new Shizuku.UserServiceArgs(new ComponentName(context, PaneService.class))
                .daemon(false).processNameSuffix("panels").version(2);
    }

    static boolean authorized() {
        try {
            return Shizuku.pingBinder() && Shizuku.getVersion() >= 13
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException absent) { return false; }
    }

    void connect() {
        if (requested || !authorized()) return;
        try {
            requested = true;
            Shizuku.bindUserService(args, this);
        } catch (RuntimeException error) {
            requested = false;
            message.accept("无法连接 Shizuku");
        }
    }

    boolean ready() { return remote != null; }

    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
        if (requested) remote = IPanes.Stub.asInterface(binder);
    }

    @Override public void onServiceDisconnected(ComponentName name) {
        if (!requested) return;
        remote = null;
        requested = false;
        message.accept("双屏服务已断开，请检查 Shizuku");
    }

    void attach(int slot, Surface surface, int width, int height, int dpi, String app, String task) {
        IPanes bridge = remote;
        if (bridge == null) {
            message.accept("请先在手机上开启双屏权限");
            return;
        }
        commands.execute(() -> {
            if (remote != bridge || !surface.isValid()) return;
            try {
                if (bridge.attach(slot, surface, width, height, dpi) < 0) {
                    message.accept("手机系统拒绝创建副屏");
                } else if (task != null && !bridge.move(slot, task)) {
                    message.accept("系统不允许移动此任务，请从应用列表打开");
                } else if (task == null && app != null && !bridge.launch(slot, app)) {
                    message.accept("此应用未能在副屏打开");
                }
            } catch (RemoteException | RuntimeException error) {
                message.accept("副屏服务不可用，请重新授权");
            }
        });
    }

    void detach(int slot) {
        IPanes bridge = remote;
        if (bridge != null && !commands.isShutdown()) commands.execute(() -> {
            try { bridge.detach(slot); } catch (RemoteException | RuntimeException ignored) { }
        });
    }

    boolean touch(int slot, MotionEvent event) {
        IPanes bridge = remote;
        if (bridge == null) return false;
        try { return bridge.touch(slot, event); } catch (RemoteException | RuntimeException ignored) { return false; }
    }

    boolean key(int slot, boolean paste) {
        IPanes bridge = remote;
        if (bridge == null) return false;
        try { return bridge.key(slot, paste ? KeyEvent.KEYCODE_PASTE : KeyEvent.KEYCODE_BACK); }
        catch (RemoteException | RuntimeException denied) { return false; }
    }

    String[] recent() {
        IPanes bridge = remote;
        if (bridge != null) {
            try { return bridge.recent(); } catch (RemoteException | RuntimeException ignored) { }
        }
        return new String[0];
    }

    String visibleTask() {
        IPanes bridge = remote;
        if (bridge == null) return null;
        try { return bridge.visibleTask(); }
        catch (RemoteException | RuntimeException unavailable) { return null; }
    }

    void close() {
        boolean wasRequested = requested;
        requested = false;
        IPanes bridge = remote;
        remote = null;
        commands.shutdownNow();
        try {
            if (bridge != null) bridge.releaseAll();
        } catch (RemoteException | RuntimeException ignored) { }
        try {
            if (wasRequested && Shizuku.pingBinder()) Shizuku.unbindUserService(args, this, true);
        } catch (RuntimeException ignored) { }
    }
}
