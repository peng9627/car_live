package dev.carlive;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayDeque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;

final class AdbMdns {
    static final String TLS_PAIRING = "_adb-tls-pairing._tcp";
    static final String TLS_CONNECT = "_adb-tls-connect._tcp";
    private static final String TAG = "CarLiveWireless";

    interface Listener {
        // 0 撤销此前的自动发现结果。手工输入的端口不属于发现结果。
        void onPort(int port);
    }

    private final NsdManager manager;
    private final String serviceType;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ResolveQueue<Announcement> pending = new ResolveQueue<>();
    private final Announcements<Announcement> services = new Announcements<>();
    private final NsdManager.DiscoveryListener discoveryListener = new DiscoveryListener();
    private volatile boolean running;
    private boolean registered;

    AdbMdns(Context context, String serviceType, Listener listener) {
        this.manager = context.getSystemService(NsdManager.class);
        this.serviceType = serviceType;
        this.listener = listener;
    }

    synchronized void start() {
        if (running || manager == null) return;
        running = true;
        try {
            manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (RuntimeException failure) {
            running = false;
            Log.w(TAG, "无法开始发现 " + serviceType, failure);
        }
    }

    synchronized void stop() {
        running = false;
        pending.clear();
        services.clear();
        if (!registered) return;
        registered = false;
        try {
            manager.stopServiceDiscovery(discoveryListener);
        } catch (RuntimeException failure) {
            Log.w(TAG, "无法停止发现 " + serviceType, failure);
        }
    }

    private record Announcement(String name, NsdServiceInfo info) { }

    // NSD 可能在 resolve 返回前撤销服务，并用同名服务重新广播另一个端口。
    static final class Announcements<T> {
        private final Map<String, T> live = new HashMap<>();
        private String selected;

        synchronized void found(String name, T request) {
            live.put(name, request);
        }

        synchronized boolean current(String name, T request) {
            return live.get(name) == request;
        }

        synchronized boolean select(String name, T request) {
            if (!current(name, request)) return false;
            selected = name;
            return true;
        }

        synchronized boolean lost(String name) {
            live.remove(name);
            if (!name.equals(selected)) return false;
            selected = null;
            return true;
        }

        synchronized void clear() {
            live.clear();
            selected = null;
        }
    }

    // Several phones can announce the same service type before the first result resolves.
    static final class ResolveQueue<T> {
        private final ArrayDeque<T> requests = new ArrayDeque<>();

        synchronized boolean offer(T request) {
            requests.addLast(request);
            return requests.size() == 1;
        }

        synchronized T finish() {
            requests.pollFirst();
            return requests.peekFirst();
        }

        synchronized void clear() {
            requests.clear();
        }
    }

    private void resolveNext() {
        Announcement next = pending.finish();
        while (next != null && !services.current(next.name(), next)) next = pending.finish();
        if (next != null) resolve(next, 0);
    }

    private void resolve(Announcement request, int retries) {
        if (!running) return;
        if (!services.current(request.name(), request)) {
            resolveNext();
            return;
        }
        try {
            manager.resolveService(request.info(), new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    // Pairing and connection discovery can contend for the same NSD resolver.
                    if (running && errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && retries < 5) {
                        main.postDelayed(() -> resolve(request, retries + 1), 250L);
                        return;
                    }
                    Log.w(TAG, "解析 " + serviceType + " 失败: " + errorCode);
                    resolveNext();
                }

                @Override public void onServiceResolved(NsdServiceInfo serviceInfo) {
                    int port = serviceInfo.getPort();
                    if (running && port > 0 && port <= 65535 && isLocalService(serviceInfo)) {
                        main.post(() -> {
                            if (running && services.select(request.name(), request)) listener.onPort(port);
                        });
                    }
                    resolveNext();
                }
            });
        } catch (RuntimeException failure) {
            Log.w(TAG, "无法解析 " + serviceType, failure);
            main.post(AdbMdns.this::resolveNext);
        }
    }

    private static boolean isLocalService(NsdServiceInfo info) {
        InetAddress host = info.getHost();
        return host != null && isLocalAddress(host);
    }

    private static String serviceKey(NsdServiceInfo info) {
        String name = info.getServiceName();
        if (name == null || name.isEmpty()) return null;
        if (Build.VERSION.SDK_INT >= 33 && info.getNetwork() != null) {
            return info.getNetwork().getNetworkHandle() + "/" + name;
        }
        return name;
    }

    private static boolean isLocalAddress(InetAddress candidate) {
        if (candidate == null) return false;
        if (candidate.isLoopbackAddress()) return true;
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) return false;
            while (interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                Enumeration<InetAddress> addresses = network.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress local = addresses.nextElement();
                    if (local.equals(candidate)) return true;
                }
            }
        } catch (IOException ignored) { }
        return false;
    }

    private final class DiscoveryListener implements NsdManager.DiscoveryListener {
        @Override public void onDiscoveryStarted(String type) {
            synchronized (AdbMdns.this) {
                registered = true;
                // stop() may have run while the initial registration was still pending.
                if (!running) stop();
            }
        }

        @Override public void onStartDiscoveryFailed(String type, int errorCode) {
            running = false;
            Log.w(TAG, "无法发现 " + type + ": " + errorCode);
        }

        @Override public void onDiscoveryStopped(String type) { }

        @Override public void onStopDiscoveryFailed(String type, int errorCode) {
            Log.w(TAG, "停止发现失败 " + type + ": " + errorCode);
        }

        @Override public void onServiceFound(NsdServiceInfo serviceInfo) {
            String name = serviceKey(serviceInfo);
            if (!running || name == null) return;
            Announcement request = new Announcement(name, serviceInfo);
            main.post(() -> {
                if (!running) return;
                services.found(name, request);
                if (pending.offer(request)) resolve(request, 0);
            });
        }

        @Override public void onServiceLost(NsdServiceInfo serviceInfo) {
            String name = serviceKey(serviceInfo);
            if (!running || name == null) return;
            main.post(() -> {
                if (running && services.lost(name)) listener.onPort(0);
            });
        }
    }
}
