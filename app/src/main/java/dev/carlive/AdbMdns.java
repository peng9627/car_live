package dev.carlive;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.concurrent.atomic.AtomicBoolean;

final class AdbMdns {
    static final String TLS_PAIRING = "_adb-tls-pairing._tcp";
    static final String TLS_CONNECT = "_adb-tls-connect._tcp";
    private static final String TAG = "CarLiveWireless";

    interface Listener {
        void onPort(int port);
    }

    private final NsdManager manager;
    private final String serviceType;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean resolving = new AtomicBoolean();
    private final NsdManager.DiscoveryListener discoveryListener = new DiscoveryListener();
    private volatile boolean running;
    private volatile boolean registered;

    AdbMdns(Context context, String serviceType, Listener listener) {
        this.manager = context.getSystemService(NsdManager.class);
        this.serviceType = serviceType;
        this.listener = listener;
    }

    void start() {
        if (running || manager == null) return;
        running = true;
        try {
            manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (RuntimeException failure) {
            running = false;
            Log.w(TAG, "无法开始发现 " + serviceType, failure);
        }
    }

    void stop() {
        if (!running) return;
        running = false;
        if (!registered) return;
        try {
            manager.stopServiceDiscovery(discoveryListener);
        } catch (RuntimeException failure) {
            registered = false;
            Log.w(TAG, "无法停止发现 " + serviceType, failure);
        }
    }

    private void found(NsdServiceInfo info) {
        if (!running) return;
        if (!resolving.compareAndSet(false, true)) return;
        try {
            manager.resolveService(info, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    resolving.set(false);
                    Log.w(TAG, "解析 " + serviceType + " 失败: " + errorCode);
                }

                @Override public void onServiceResolved(NsdServiceInfo serviceInfo) {
                    resolving.set(false);
                    if (!running || !isLocalService(serviceInfo)) return;
                    int port = serviceInfo.getPort();
                    if (port <= 0 || port > 65535) return;
                    Log.i(TAG, "发现本机无线调试端口: " + port + " (" + serviceType + ")");
                    main.post(() -> {
                        if (running) listener.onPort(port);
                    });
                }
            });
        } catch (RuntimeException failure) {
            resolving.set(false);
            Log.w(TAG, "无法解析 " + serviceType, failure);
        }
    }

    private static boolean isLocalService(NsdServiceInfo info) {
        InetAddress host = info.getHost();
        return host != null && isLocalAddress(host);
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
            registered = true;
        }

        @Override public void onStartDiscoveryFailed(String type, int errorCode) {
            registered = false;
            running = false;
            Log.w(TAG, "无法发现 " + type + ": " + errorCode);
        }

        @Override public void onDiscoveryStopped(String type) {
            registered = false;
        }

        @Override public void onStopDiscoveryFailed(String type, int errorCode) {
            registered = false;
            Log.w(TAG, "停止发现失败 " + type + ": " + errorCode);
        }

        @Override public void onServiceFound(NsdServiceInfo serviceInfo) {
            found(serviceInfo);
        }

        @Override public void onServiceLost(NsdServiceInfo serviceInfo) { }
    }
}
