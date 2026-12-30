package dev.carlive;

import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;

import java.util.concurrent.CopyOnWriteArrayList;

final class EmbeddedBridge {
    interface Listener {
        void changed();
    }

    private static final Object LOCK = new Object();
    private static final Binder ACK = new Binder();
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static IBinder currentBinder;
    private static IPanes current;
    private static IBinder.DeathRecipient currentDeath;
    private static boolean outdated;

    private EmbeddedBridge() { }

    static Binder ack() {
        return ACK;
    }

    static boolean install(IBinder binder, int protocolVersion) {
        if (binder == null || !binder.isBinderAlive()) return false;
        IPanes next = IPanes.Stub.asInterface(binder);
        if (next == null) return false;

        if (protocolVersion < PaneService.PROTOCOL_VERSION) {
            boolean changed = false;
            synchronized (LOCK) {
                if (currentBinder == null && !outdated) {
                    outdated = true;
                    changed = true;
                }
            }
            if (changed) notifyChanged();
            return true;
        }

        synchronized (LOCK) {
            if (currentBinder == binder) return true;
        }

        IBinder.DeathRecipient death = () -> {
            synchronized (LOCK) {
                if (currentBinder != binder) return;
                currentBinder = null;
                current = null;
                currentDeath = null;
            }
            notifyChanged();
        };
        try {
            binder.linkToDeath(death, 0);
        } catch (RemoteException dead) {
            return false;
        }

        IPanes previous;
        IBinder previousBinder;
        IBinder.DeathRecipient previousDeath;
        synchronized (LOCK) {
            previous = current;
            previousBinder = currentBinder;
            previousDeath = currentDeath;
            currentBinder = binder;
            current = next;
            currentDeath = death;
            outdated = false;
        }

        if (previousBinder != null && previousDeath != null) {
            try { previousBinder.unlinkToDeath(previousDeath, 0); }
            catch (RuntimeException ignored) { }
        }
        if (previous != null && previous.asBinder() != binder) {
            Thread retire = new Thread(() -> {
                try { previous.destroy(); }
                catch (RemoteException | RuntimeException ignored) { }
            }, "CarLive-bridge-retire");
            retire.setDaemon(true);
            retire.start();
        }
        notifyChanged();
        return true;
    }

    static IPanes current() {
        IBinder binder;
        IPanes bridge;
        synchronized (LOCK) {
            binder = currentBinder;
            bridge = current;
        }
        if (binder == null || bridge == null || !binder.isBinderAlive()) return null;
        return bridge;
    }

    static IBinder binder() {
        IBinder binder;
        IPanes bridge;
        synchronized (LOCK) {
            binder = currentBinder;
            bridge = current;
        }
        if (binder == null || bridge == null || !binder.isBinderAlive()) return null;
        return binder;
    }

    static boolean available() {
        return current() != null;
    }

    static boolean outdated() {
        synchronized (LOCK) {
            return outdated && currentBinder == null;
        }
    }

    static void addListener(Listener listener) {
        if (listener != null) LISTENERS.addIfAbsent(listener);
    }

    static void removeListener(Listener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    private static void notifyChanged() {
        for (Listener listener : LISTENERS) {
            try { listener.changed(); }
            catch (RuntimeException ignored) { }
        }
    }
}
