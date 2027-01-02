package dev.carlive;

import android.os.IBinder;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class EmbeddedPaneLifetimeTest {
    public interface LocalPane extends IBinder {
        void releaseAfterDisconnect();
    }

    private final AtomicInteger releases = new AtomicInteger();
    private final LocalPane pane = (LocalPane) Proxy.newProxyInstance(
            LocalPane.class.getClassLoader(), new Class<?>[]{LocalPane.class}, (proxy, method, args) -> {
                assertEquals("releaseAfterDisconnect", method.getName());
                releases.incrementAndGet();
                return null;
            });

    private static final class App {
        final CountDownLatch observed = new CountDownLatch(1);
        IBinder.DeathRecipient recipient;
        boolean alive = true;
        final IBinder ack = (IBinder) Proxy.newProxyInstance(
                App.class.getClassLoader(), new Class<?>[]{IBinder.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "linkToDeath":
                            recipient = (IBinder.DeathRecipient) args[0];
                            return null;
                        case "isBinderAlive":
                            observed.countDown();
                            return alive;
                        default:
                            throw new AssertionError(method);
                    }
                });
    }

    @Test(timeout = 3000) public void deathBeforeWatcherStartsStillReleasesDisplays() throws Exception {
        App app = new App();
        EmbeddedPaneMain.AckLink link = new EmbeddedPaneMain.AckLink(app.ack);
        app.recipient.binderDied();
        link.awaitDisconnectAndRelease(pane);
        assertEquals(1, releases.get());
    }

    @Test(timeout = 5000) public void pollingAndLateDeathCallbackDoNotReleaseNewSession() throws Exception {
        App first = new App();
        EmbeddedPaneMain.AckLink old = new EmbeddedPaneMain.AckLink(first.ack);
        first.alive = false;
        old.awaitDisconnectAndRelease(pane);
        assertEquals(1, releases.get());

        App next = new App();
        EmbeddedPaneMain.AckLink current = new EmbeddedPaneMain.AckLink(next.ack);
        FutureTask<Void> watcher = new FutureTask<>(() -> {
            current.awaitDisconnectAndRelease(pane);
            return null;
        });
        Thread thread = new Thread(watcher);
        thread.setDaemon(true);
        thread.start();
        try {
            assertTrue(next.observed.await(2, TimeUnit.SECONDS));
            first.recipient.binderDied();
            assertEquals(1, releases.get());
            assertFalse(watcher.isDone());
        } finally {
            next.recipient.binderDied();
        }
        watcher.get(2, TimeUnit.SECONDS);
        assertEquals(2, releases.get());
    }
}
