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

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final ThreadPoolExecutor commands = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(256), runnable -> {
                Thread thread = new Thread(runnable, "CarLive-panels");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor controls = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32), runnable -> {
                Thread thread = new Thread(runnable, "CarLive-panel-controls");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());
    private final EmbeddedBridge.Listener embeddedListener = this::onEmbeddedChanged;
    private volatile IPanes remote;
    private volatile IBinder remoteBinder;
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
                .daemon(false).processNameSuffix("panels").version(10);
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
            remote = null;
            remoteBinder = null;
            embeddedRemote = false;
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
        IBinder binder = remoteBinder;
        return bridge != null && binder != null && binder.isBinderAlive();
    }

    boolean embedded() {
        return embeddedRemote && ready();
    }

    private boolean adoptEmbedded() {
        IPanes bridge = EmbeddedBridge.current();
        IBinder binder = EmbeddedBridge.binder();
        if (bridge == null || binder == null || !binder.isBinderAlive()) return false;
        if (embeddedRemote && remote == bridge && remoteBinder == binder) return true;
        remote = bridge;
        remoteBinder = binder;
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
            remote = null;
            remoteBinder = null;
            embeddedRemote = false;
            diagnostics.set("副屏服务未连接");
            message.accept("内置副屏服务已断开，请在行屏中重新启动副屏服务");
        }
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
            remote = null;
            remoteBinder = null;
            embeddedRemote = false;
        }
        if (binder == null || !binder.isBinderAlive()) {
            remote = null;
            remoteBinder = null;
            requested = false;
            retryAt = android.os.SystemClock.elapsedRealtime() + 1_000L;
            diagnostics.set("副屏服务不可用");
            return;
        }
        remote = IPanes.Stub.asInterface(binder);
        remoteBinder = binder;
        embeddedRemote = false;
        failures = 0;
        retryAt = 0;
        diagnosticsAt = 0;
        diagnostics.set("正在检测副屏能力");
        notifyRemoteChanged();
    }

    @Override public void onServiceDisconnected(ComponentName name) {
        if (closed) return;
        if (embeddedRemote) {
            requested = false;
            return;
        }
        remote = null;
        remoteBinder = null;
        diagnostics.set("副屏服务未连接");
        requested = false;
        retryAt = android.os.SystemClock.elapsedRealtime() + 1_000L;
        message.accept("双屏服务已断开，请检查 Shizuku");
    }

    @Override public void onNullBinding(ComponentName name) {
        if (closed) return;
        if (embeddedRemote) {
            requested = false;
            return;
        }
        remote = null;
        remoteBinder = null;
        diagnostics.set("副屏服务未连接");
        requested = false;
        retryAt = android.os.SystemClock.elapsedRealtime() + 2_000L;
        message.accept("副屏服务暂不可用，正在重试");
    }

    @Override public void onBindingDied(ComponentName name) {
        if (closed) return;
        if (embeddedRemote) {
            requested = false;
            return;
        }
        remote = null;
        remoteBinder = null;
        diagnostics.set("副屏服务未连接");
        requested = false;
        retryAt = android.os.SystemClock.elapsedRealtime() + 1_000L;
        message.accept("副屏服务已重启，正在重连");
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
                boolean success = false;
                if (remote != bridge || closed || !surface.isValid()) {
                    if (callback != null) callback.done(false);
                    return;
                }
                try {
                    if (bridge.attach(slot, surface, width, height, dpi) < 0) {
                        message.accept("手机系统拒绝创建副屏");
                    } else if (task != null && !bridge.move(slot, task)) {
                        message.accept("系统不允许移动此任务，请从应用列表打开");
                    } else if (task == null && app != null && !bridge.launch(slot, app)) {
                        message.accept("此应用未能在副屏打开");
                    } else {
                        success = true;
                    }
                } catch (RemoteException | RuntimeException error) {
                    message.accept("副屏服务不可用，请重新启动副屏服务");
                } finally {
                    if (callback != null) callback.done(success);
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
                    try { bridge.detach(slot); } catch (RemoteException | RuntimeException ignored) { }
                });
            } catch (RuntimeException rejected) { }
        }
    }

    synchronized int attachDesktop(Surface surface, int width, int height, int dpi) {
        IPanes bridge = remote;
        if (bridge == null || closed || commands.isShutdown() || !surface.isValid()) return -1;
        try {
            return bridge.attachDesktop(surface, width, height, dpi);
        } catch (RemoteException | RuntimeException unavailable) {
            return -1;
        }
    }

    synchronized void detachDesktop() {
        IPanes bridge = remote;
        if (bridge == null || closed) return;
        try {
            bridge.detachDesktop();
        } catch (RemoteException | RuntimeException ignored) { }
    }

    void background(int slot) {
        if (slot < 0 || slot > 1) return;
        IPanes bridge = remote;
        if (bridge == null || closed || controls.isShutdown()) return;
        try {
            controls.execute(() -> {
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
        TouchCommand command = new TouchCommand(bridge, slot, MotionEvent.obtain(event));
        try {
            commands.execute(command);
            return true;
        } catch (RuntimeException unavailable) {
            command.recycle();
            return false;
        }
    }

    private static final class TouchCommand implements Runnable {
        private final IPanes bridge;
        private final int slot;
        private final MotionEvent event;
        private final AtomicBoolean recycled = new AtomicBoolean();

        TouchCommand(IPanes bridge, int slot, MotionEvent event) {
            this.bridge = bridge;
            this.slot = slot;
            this.event = event;
        }

        @Override public void run() {
            try {
                bridge.touch(slot, event);
            } catch (RemoteException | RuntimeException ignored) {
            } finally {
                recycle();
            }
        }

        void recycle() {
            if (recycled.compareAndSet(false, true)) event.recycle();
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
        remoteBinder = null;
        embeddedRemote = false;
        for (Runnable pending : commands.shutdownNow()) {
            if (pending instanceof TouchCommand touch) touch.recycle();
        }
        controls.shutdownNow();
        try {
            if (bridge != null) bridge.releaseAll();
        } catch (RemoteException | RuntimeException ignored) { }
        try {
            if (wasRequested && Shizuku.pingBinder()) Shizuku.unbindUserService(args, this, true);
        } catch (RuntimeException ignored) { }
    }
}
