package dev.carlive;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class PanelCommandsTest {
    private final PanelCommands commands = new PanelCommands();
    private final CountDownLatch unblock = new CountDownLatch(1);
    private final List<String> seen = new ArrayList<>();
    private final Object bridge = new Object();
    private final PanelCommands.Move left = move(bridge, 0, 20, 0, -1);

    private static PanelCommands.Move move(Object bridge, int slot, long down, int first, int second) {
        return new PanelCommands.Move(bridge, slot, down, 0, 4098, first, second, 0, 0);
    }

    private final class Event extends PanelCommands.Touch {
        final String label;
        final AtomicInteger recycled = new AtomicInteger();
        Event(String label, PanelCommands.Move key, boolean ending) {
            super(key, ending);
            this.label = label;
        }
        @Override void dispatch() { seen.add(label); }
        @Override void recycle() { recycled.incrementAndGet(); }
    }

    @Before public void blockWorker() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        commands.execute(() -> {
            started.countDown();
            try { unblock.await(); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
    }

    @After public void close() { commands.close(); }

    private void drain() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        commands.execute(done::countDown);
        unblock.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    @Test public void largeBurstKeepsLatestMoveBetweenDownAndUpAndRecyclesEachExactlyOnce() throws Exception {
        List<Event> burst = new ArrayList<>();
        burst.add(new Event("down", null, false));
        for (int i = 0; i < 1000; i++) burst.add(new Event("move" + i, left, false));
        burst.add(new Event("up", null, true));
        burst.forEach(commands::execute);
        assertEquals(1, burst.get(1).recycled.get());
        assertEquals(0, burst.get(1000).recycled.get());
        drain();
        assertEquals(List.of("down", "move999", "up"), seen);
        for (Event event : burst) assertEquals(1, event.recycled.get());
    }

    @Test public void commandsGesturesTargetsAndPointerOrderSeparateMoveSequences() throws Exception {
        commands.execute(new Event("a", left, false));
        commands.execute(() -> seen.add("attach"));
        commands.execute(new Event("b", left, false));
        commands.execute(new Event("right", move(bridge, 1, 20, 0, -1), false));
        commands.execute(new Event("next", move(bridge, 1, 30, 0, -1), false));
        commands.execute(new Event("bridge", move(new Object(), 1, 30, 0, -1), false));
        commands.execute(new Event("secondDown", null, false));
        commands.execute(new Event("both", move(bridge, 1, 30, 0, 1), false));
        commands.execute(new Event("flipped", move(bridge, 1, 30, 1, 0), false));
        commands.execute(new Event("secondUp", null, true));
        commands.execute(new Event("cancel", null, true));
        drain();
        assertEquals(List.of("a", "attach", "b", "right", "next", "bridge", "secondDown",
                "both", "flipped", "secondUp", "cancel"), seen);
    }

    @Test public void shutdownReleasesPendingAndRejectedEvents() {
        Event pending = new Event("pending", left, false);
        Event rejected = new Event("rejected", left, false);
        commands.execute(pending);
        commands.close();
        assertThrows(RejectedExecutionException.class, () -> commands.execute(rejected));
        assertEquals(1, pending.recycled.get());
        assertEquals(1, rejected.recycled.get());
        assertTrue(seen.isEmpty());
    }

    @Test public void backlogReservesRoomForPointerEndAndCancellation() throws Exception {
        int accepted = 0;
        for (int i = 0; i < 512; i++) {
            try { commands.execute(() -> { }); }
            catch (RejectedExecutionException full) { break; }
            accepted++;
        }
        assertTrue(accepted > 0 && accepted < 512);
        Event rejected = new Event("rejected", left, false);
        assertThrows(RejectedExecutionException.class, () -> commands.execute(rejected));
        assertEquals(1, rejected.recycled.get());
        commands.execute(new Event("pointerUp", null, true));
        commands.execute(new Event("cancel", null, true));
        CountDownLatch done = new CountDownLatch(1);
        commands.execute(new PanelCommands.Touch(null, true) {
            @Override void dispatch() { }
            @Override void recycle() { done.countDown(); }
        });
        unblock.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("pointerUp", "cancel"), seen);
    }
}
