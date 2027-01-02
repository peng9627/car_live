package dev.carlive;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import rikka.shizuku.Shizuku;

final class PanelConnection implements ServiceConnection {
    interface AttachCallback {
        void done(boolean attached);
    }

    private final Shizuku.UserServiceArgs args;
    private final Consumer<String> message;
    private volatile Runnable onRemoteChanged;
    private final PanelCommands commands = new PanelCommands();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final EmbeddedBridge.Listener embeddedListener = () -> main.post(this::onEmbeddedChanged);
    private volatile IPanes remote;
    private IPanes desktopOwner;
    private int desktopId = -1;
    private volatile boolean embeddedRemote;
    private volatile boolean requested;
    private volatile boolean closed;
    private volatile long retryAt;
    private volatile int failures;
    private final AtomicReference<String> diagnostics = new AtomicReference<>("正在检测副屏能力");
    private volatile long diagnosticsAt;
    private volatile boolean diagnosticsPending;

    PanelConnection(Context context, Consumer<String> message) {
        this.message = message;
        args = new Shizuku.UserServiceArgs(new ComponentName(context, PaneService.class))
                .daemon(false).processNameSuffix("panels").version(PaneService.SHIZUKU_VERSION);
        EmbeddedBridge.addListener(embeddedListener);
    }

    static boolean embeddedAvailable() {
        return EmbeddedBridge.available();
    }

    static boolean embeddedOutdated() {
        return EmbeddedBridge.outdated();
    }

    static boolean authorized() {
        try {
            return Shizuku.pingBinder() && Shizuku.getVersion() >= 13
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException absent) { return false; }
    }

    static boolean available() {
        return embeddedAvailable() || authorized();
    }

    void setOnRemoteChanged(Runnable listener) {
        onRemoteChanged = listener;
    }

    private void notifyRemoteChanged() {
        Runnable listener = onRemoteChanged;
        if (listener == null) return;
        try { listener.run(); }
        catch (RuntimeException ignored) { }
    }

    void connect() {
        if (closed) return;
        if (adoptEmbedded()) return;
        if (embeddedRemote) {
            disconnectEmbedded();
        }
        if (requested || !authorized()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now < retryAt) return;
        try {
            requested = true;
            Shizuku.bindUserService(args, this);
        } catch (RuntimeException error) {
            requested = false;
            failures++;
            retryAt = now + Math.min(30_000L, 1_000L << Math.min(failures, 5));
            message.accept("无法连接 Shizuku");
        }
    }

    boolean ready() {
        IPanes bridge = remote;
        return bridge != null && bridge.asBinder().isBinderAlive();
    }

    boolean embedded() {
        return embeddedRemote && ready();
    }

    private boolean adoptEmbedded() {
        IPanes bridge = EmbeddedBridge.current();
        if (bridge == null) return false;
        if (embeddedRemote && remote == bridge) return true;
        remote = bridge;
        embeddedRemote = true;
        failures = 0;
        retryAt = 0;
        diagnosticsAt = 0;
        diagnostics.set("正在检测副屏能力");
        if (requested) {
            requested = false;
            try {
                if (Shizuku.pingBinder()) Shizuku.unbindUserService(args, this, true);
            } catch (RuntimeException ignored) { }
        }
        notifyRemoteChanged();
        return true;
    }

    private void onEmbeddedChanged() {
        if (closed) return;
        if (adoptEmbedded()) {
            message.accept("内置副屏服务已连接");
        } else if (embeddedRemote) {
            disconnectEmbedded();
        }
    }

    private void disconnectEmbedded() {
        remote = null;
        embeddedRemote = false;
        diagnostics.set("副屏服务未连接");
        notifyRemoteChanged();
        message.accept("内置副屏服务已断开，请在行屏中重新启动副屏服务");
    }

    void refreshDiagnostics() {
        IPanes bridge = remote;
        if (bridge == null || closed || commands.isShutdown()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (diagnosticsPending || now - diagnosticsAt < 3_000L) return;
        diagnosticsPending = true;
        try {
            commands.execute(() -> {
                try {
                    if (remote != bridge || closed) return;
                    int mask = bridge.capabilities();
                    String detail = bridge.capabilityMessage();
                    diagnostics.set((mask & PaneService.CAP_INPUT) == 0 ? detail : detail + " · 可注入触控");
                    diagnosticsAt = android.os.SystemClock.elapsedRealtime();
                } catch (RemoteException | RuntimeException unavailable) {
                    if (remote == bridge) diagnostics.set("副屏服务不可用");
                    diagnosticsAt = android.os.SystemClock.elapsedRealtime();
                } finally {
                    diagnosticsPending = false;
                }
            });
        } catch (RuntimeException rejected) {
            diagnosticsPending = false;
            diagnosticsAt = now;
        }
    }

    String diagnostics() {
        return remote == null ? "副屏服务未连接" : diagnostics.get();
    }

    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
        if (!requested || closed) return;
        if (embeddedRemote) {
            if (ready()) {
                requested = false;
                try {
                    if (Shizuku.pingBinder()) Shizuku.unbindUserService(args, this, true);
                } catch (RuntimeException ignored) { }
                return;
            }
            disconnectEmbedded();
        }
        if (binder == null || !binder.isBinderAlive()) {
            remote = null;
            requested = false;
            retryAt = android.os.SystemClock.elapsedRealtime() + 1_000L;
            diagnostics.set("副屏服务不可用");
            return;
        }
        remote = IPanes.Stub.asInterface(binder);
        embeddedRemote = false;
        failures = 0;
        retryAt = 0;
        diagnosticsAt = 0;
        diagnostics.set("正在检测副屏能力");
        notifyRemoteChanged();
    }

    @Override public void onServiceDisconnected(ComponentName name) {
        disconnectShizuku(1_000L, "双屏服务已断开，请检查 Shizuku");
    }

    @Override public void onNullBinding(ComponentName name) {
        disconnectShizuku(2_000L, "副屏服务暂不可用，正在重试");
    }

    @Override public void onBindingDied(ComponentName name) {
        disconnectShizuku(1_000L, "副屏服务已重启，正在重连");
    }

    private void disconnectShizuku(long delay, String reason) {
        if (closed || embeddedRemote) return;
        boolean changed = remote != null;
        remote = null;
        diagnostics.set("副屏服务未连接");
        requested = false;
        retryAt = android.os.SystemClock.elapsedRealtime() + delay;
        if (changed) notifyRemoteChanged();
        message.accept(reason);
    }

    boolean attach(int slot, Surface surface, int width, int height, int dpi, String app, String task,
                   AttachCallback callback) {
        IPanes bridge = remote;
        if (bridge == null) {
            message.accept("请先在手机上启动副屏服务");
            return false;
        }
        if (closed || commands.isShutdown() || !surface.isValid()) return false;
        try {
            commands.execute(() -> {
                boolean attached = false;
                try {
                    int display;
                    // close() 必须在最后一次创建副屏之后执行 releaseAll()。
                    synchronized (PanelConnection.this) {
                        if (remote != bridge || closed || !surface.isValid()) return;
                        display = bridge.attach(slot, surface, width, height, dpi);
                    }
                    if (display < 0) {
                        message.accept("手机系统拒绝创建副屏");
                        return;
                    }
                    if (remote != bridge || closed || !surface.isValid()) return;
                    // 此后即使调用失败，也无法确定远端是否已经执行，不能自动重放。
                    attached = true;
                    if (task != null && !bridge.move(slot, task)) {
                        message.accept("系统不允许移动此任务，请从应用列表打开");
                    } else if (task == null && app != null && !bridge.launch(slot, app)) {
                        message.accept("此应用未能在副屏打开");
                    }
                } catch (RemoteException | RuntimeException error) {
                    message.accept("副屏服务不可用，请重新启动副屏服务");
                } finally {
                    if (callback != null) callback.done(attached);
                }
            });
            return true;
        } catch (RuntimeException rejected) {
            return false;
        }
    }

    void detach(int slot) {
        if (slot < 0 || slot > 1) return;
        IPanes bridge = remote;
        if (bridge != null && !commands.isShutdown()) {
            try {
                commands.execute(() -> {
                    try {
                        if (remote == bridge && !closed) bridge.detach(slot);
                    } catch (RemoteException | RuntimeException ignored) { }
                });
            } catch (RuntimeException rejected) { }
        }
    }

    synchronized int attachDesktop(Surface surface, int width, int height, int dpi) {
        IPanes bridge = remote;
        if (bridge == null || closed || commands.isShutdown() || !surface.isValid()) return -1;
        try {
            int id = bridge.attachDesktop(surface, width, height, dpi);
            if (id >= 0) {
                desktopId = id;
                desktopOwner = bridge;
            }
            return id;
        } catch (RemoteException | RuntimeException unavailable) {
            return -1;
        }
    }

    // 服务切换时，旧进程的显示可能仍在系统中，不能当作新进程的桌面复用。
    synchronized boolean ownsDesktop(int id) {
        return id >= 0 && desktopId == id && desktopOwner == remote && ready();
    }

    synchronized void detachDesktop() {
        IPanes bridge = desktopOwner;
        desktopOwner = null;
        desktopId = -1;
        if (bridge == null || closed || bridge != remote) return;
        try {
            bridge.detachDesktop();
        } catch (RemoteException | RuntimeException ignored) { }
    }

    void background(int slot) {
        if (slot < 0 || slot > 1) return;
        IPanes bridge = remote;
        if (bridge == null || closed || commands.isShutdown()) return;
        try {
            // 与 attach、launch 和 move 按用户操作顺序执行，防止旧操作把新任务送回后台。
            commands.execute(() -> {
                try {
                    if (remote == bridge && !closed) bridge.background(slot);
                } catch (RemoteException | RuntimeException ignored) { }
            });
        } catch (RuntimeException ignored) { }
    }

    boolean touch(int slot, MotionEvent event) {
        if (slot < 0 || slot > 1) return false;
        IPanes bridge = remote;
        if (bridge == null || closed || commands.isShutdown()) return false;
        int action = event.getActionMasked();
        PanelCommands.Move move = action == MotionEvent.ACTION_MOVE && event.getPointerCount() <= 2
                ? new PanelCommands.Move(bridge, slot, event.getDownTime(), event.getDeviceId(),
                        event.getSource(), event.getPointerId(0),
                        event.getPointerCount() == 2 ? event.getPointerId(1) : -1,
                        event.getButtonState(), event.getMetaState())
                : null;
        boolean ending = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
                || action == MotionEvent.ACTION_CANCEL;
        MotionEvent copy = MotionEvent.obtain(event);
        try {
            commands.execute(new PanelCommands.Touch(move, ending) {
                @Override void dispatch() {
                    try {
                        if (remote == bridge && !closed) bridge.touch(slot, copy);
                    } catch (RemoteException | RuntimeException ignored) { }
                }

                @Override void recycle() { copy.recycle(); }
            });
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    void key(int slot, boolean paste, Consumer<Boolean> callback) {
        if (slot < 0 || slot > 1) {
            if (callback != null) callback.accept(false);
            return;
        }
        IPanes bridge = remote;
        if (bridge == null || closed || commands.isShutdown()) {
            if (callback != null) callback.accept(false);
            return;
        }
        try {
            commands.execute(() -> {
                boolean success = false;
                try {
                    if (remote == bridge && !closed) {
                        success = bridge.key(slot, paste ? KeyEvent.KEYCODE_PASTE : KeyEvent.KEYCODE_BACK);
                    }
                } catch (RemoteException | RuntimeException denied) {
                } finally {
                    if (callback != null) callback.accept(success);
                }
            });
        } catch (RuntimeException rejected) {
            if (callback != null) callback.accept(false);
        }
    }

    void recent(Consumer<String[]> callback) {
        IPanes bridge = remote;
        if (bridge == null || closed || commands.isShutdown()) {
            if (callback != null) callback.accept(new String[0]);
            return;
        }
        try {
            commands.execute(() -> {
                String[] result = new String[0];
                try {
                    if (remote == bridge && !closed) {
                        String[] current = bridge.recent();
                        if (current != null) result = current;
                    }
                } catch (RemoteException | RuntimeException unavailable) {
                } finally {
                    if (callback != null) callback.accept(result);
                }
            });
        } catch (RuntimeException rejected) {
            if (callback != null) callback.accept(new String[0]);
        }
    }

    void visibleTask(Consumer<String> callback) {
        IPanes bridge = remote;
        if (bridge == null || closed || commands.isShutdown()) {
            if (callback != null) callback.accept(null);
            return;
        }
        try {
            commands.execute(() -> {
                String result = null;
                try {
                    if (remote == bridge && !closed) result = bridge.visibleTask();
                } catch (RemoteException | RuntimeException unavailable) {
                } finally {
                    if (callback != null) callback.accept(result);
                }
            });
        } catch (RuntimeException rejected) {
            if (callback != null) callback.accept(null);
        }
    }

    synchronized void close() {
        closed = true;
        EmbeddedBridge.removeListener(embeddedListener);
        boolean wasRequested = requested;
        requested = false;
        IPanes bridge = remote;
        remote = null;
        desktopOwner = null;
        desktopId = -1;
        embeddedRemote = false;
        commands.close();
        try {
            if (bridge != null) bridge.releaseAll();
        } catch (RemoteException | RuntimeException ignored) { }
        try {
            if (wasRequested && Shizuku.pingBinder()) Shizuku.unbindUserService(args, this, true);
        } catch (RuntimeException ignored) { }
    }
}
