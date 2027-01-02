package dev.carlive;

import org.junit.Test;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;

import dev.carlive.WirelessPairingService.NoticeAccess;

import static org.junit.Assert.*;

public class WirelessLifecycleTest {
    @Test public void resolvesLocalPhoneEvenWhenAnotherDeviceAnnouncedFirst() {
        AdbMdns.ResolveQueue<String> queue = new AdbMdns.ResolveQueue<>();
        assertTrue(queue.offer("other"));
        assertFalse(queue.offer("local"));
        assertFalse(queue.offer("another"));
        assertEquals("local", queue.finish());
        assertEquals("another", queue.finish());
        assertNull(queue.finish());
        assertTrue(queue.offer("new"));
    }

    @Test public void stopDiscardsPendingDiscoveriesBeforeLateCallback() {
        AdbMdns.ResolveQueue<String> queue = new AdbMdns.ResolveQueue<>();
        queue.offer("resolving");
        queue.offer("pending");
        queue.clear();
        assertNull(queue.finish());
    }

    @Test public void onlySelectedAnnouncementCanRevokeItsPort() {
        AdbMdns.Announcements<Object> services = new AdbMdns.Announcements<>();
        Object first = new Object();
        Object second = new Object();
        services.found("one", first);
        services.found("two", second);
        assertTrue(services.select("one", first));
        assertTrue(services.select("two", second));
        assertFalse(services.lost("one"));
        assertTrue(services.lost("two"));
        assertFalse(services.lost("two"));
    }

    @Test public void lateResolveCannotReviveLostOrReplacedService() {
        AdbMdns.Announcements<Object> services = new AdbMdns.Announcements<>();
        Object old = new Object();
        Object replacement = new Object();
        services.found("phone", old);
        assertFalse(services.lost("phone"));
        assertFalse(services.select("phone", old));
        services.found("phone", replacement);
        assertFalse(services.select("phone", old));
        assertTrue(services.select("phone", replacement));
        services.clear();
        assertFalse(services.select("phone", replacement));
        assertFalse(services.lost("phone"));
    }

    @Test public void discoveryLossClearsAutoFillButPreservesManualOverrides() {
        WirelessStartActivity.PortEntry entry = new WirelessStartActivity.PortEntry();
        assertTrue(entry.discover(32001));
        assertTrue(entry.discover(0));
        assertEquals(0, entry.discovered);
        entry.edit(true);
        assertFalse(entry.discover(32002));
        assertFalse(entry.discover(0));
        assertEquals(0, entry.discovered);
        assertTrue(entry.manual);
        entry.edit(false);
        assertTrue(entry.discover(32003));
        assertEquals(32003, entry.discovered);
    }

    @Test public void channelMuteIsDistinctFromAppOrPermissionBlock() {
        assertEquals(NoticeAccess.ALLOWED, NoticeAccess.check(true, true, 4));
        assertEquals(NoticeAccess.CHANNEL_DISABLED, NoticeAccess.check(true, true, 0));
        assertEquals(NoticeAccess.APP_DISABLED, NoticeAccess.check(true, false, 0));
        assertEquals(NoticeAccess.NEED_PERMISSION, NoticeAccess.check(false, false, 0));
        assertEquals(NoticeAccess.UNAVAILABLE, NoticeAccess.check(true, true, null));
    }

    @Test public void onlyTypedKeyRejectionInvalidatesPairedState() {
        assertFalse(WirelessErrors.keyRejected(new IOException("ADB 拒绝本机无线调试密钥")));
        assertFalse(WirelessErrors.keyRejected(new SocketTimeoutException()));
        Throwable wrapped = new IOException("wrapped", new AdbClient.KeyRejectedException());
        assertTrue(WirelessErrors.keyRejected(wrapped));
        assertTrue(WirelessErrors.message(wrapped, false).contains("重新配对"));
    }

    @Test public void failuresExplainWhichPortOrDialogToCheck() {
        Throwable wrapped = new IOException("wrapper", new ConnectException());
        assertTrue(WirelessErrors.message(wrapped, true).contains("配对端口"));
        assertTrue(WirelessErrors.message(wrapped, false).contains("连接端口"));
        assertTrue(WirelessErrors.message(new SocketTimeoutException(), true).contains("配对超时"));
        assertTrue(WirelessErrors.message(new EOFException(), false).contains("已断开"));
        assertTrue(WirelessErrors.message(new ExceptionInInitializerError(
                new UnsatisfiedLinkError()), true).contains("原生库"));
    }

    @Test public void cancelledLaunchDoesNotTryToConnect() throws Exception {
        EmbeddedLauncher.start(null, 0, () -> true, attempt -> fail("unexpected attempt"));
    }

    @Test(timeout = 2000) public void shutdownInterruptsWaitWithoutSpinningUntilTimeout() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedException.class, () -> EmbeddedLauncher.awaitService(() -> false));
        } finally {
            Thread.interrupted();
        }
    }
}
