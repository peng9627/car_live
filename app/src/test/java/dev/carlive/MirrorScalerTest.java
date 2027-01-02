package dev.carlive;

import org.junit.Test;

import java.io.IOException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class MirrorScalerTest {
    @Test public void timeoutSchedulesCleanupAndCancelsQueuedSetup() {
        FutureTask<Void> setup = new FutureTask<>(() -> {
            fail("过期的初始化任务不能再创建资源");
            return null;
        });
        AtomicInteger aborts = new AtomicInteger();
        IOException error = assertThrows(IOException.class,
                () -> MirrorScaler.awaitSetup(setup, 0, aborts::incrementAndGet));
        assertTrue(error.getCause() instanceof TimeoutException);
        assertEquals(1, aborts.get());
        setup.run();
        assertTrue(setup.isCancelled());
    }

    @Test public void interruptedSetupSchedulesCleanupAndPreservesInterrupt() {
        FutureTask<Void> setup = new FutureTask<>(() -> null);
        AtomicInteger aborts = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            IOException error = assertThrows(IOException.class,
                    () -> MirrorScaler.awaitSetup(setup, 100, aborts::incrementAndGet));
            assertTrue(error.getCause() instanceof InterruptedException);
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1, aborts.get());
        } finally {
            Thread.interrupted();
        }
    }

    @Test public void failedSetupKeepsCauseAndSchedulesCleanup() {
        IOException cause = new IOException("EGL");
        FutureTask<Void> setup = new FutureTask<>(() -> { throw cause; });
        setup.run();
        AtomicInteger aborts = new AtomicInteger();
        IOException error = assertThrows(IOException.class,
                () -> MirrorScaler.awaitSetup(setup, 0, aborts::incrementAndGet));
        assertSame(cause, error.getCause());
        assertEquals(1, aborts.get());
    }

    @Test public void successfulSetupKeepsResourcesUntilClose() throws IOException {
        FutureTask<Void> setup = new FutureTask<>(() -> null);
        setup.run();
        MirrorScaler.awaitSetup(setup, 0, () -> fail("初始化成功后应继续使用资源"));
    }
}
