package dev.carlive;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public final class CatalogLoaderTest {
    private final ArrayDeque<Runnable> worker = new ArrayDeque<>();
    private final ArrayDeque<Runnable> main = new ArrayDeque<>();
    private List<String> source = List.of("a", "b", "c");
    private List<String> visible = List.of();
    private int queries, loads, updates;
    private final CatalogLoader<String, String> loader = new CatalogLoader<>(worker::add, main::add,
            () -> {
                queries++;
                return source;
            }, key -> {
                loads++;
                return "broken".equals(key) ? null : key + loads;
            }, result -> {
                if (result != null) visible = result;
            }, () -> updates++, 2);

    private void drain() {
        while (!worker.isEmpty()) worker.remove().run();
        while (!main.isEmpty()) main.remove().run();
    }

    @Test public void onlyVisibleIconsAreLoadedAndRepeatedDrawsShareRequests() {
        loader.refresh();
        assertEquals(0, queries);
        worker.remove().run();
        assertTrue(visible.isEmpty());
        main.remove().run();
        assertEquals(source, visible);
        assertEquals(0, loads);
        assertNull(loader.icon("b"));
        assertNull(loader.icon("b"));
        assertEquals(1, worker.size());
        assertEquals(0, loads);
        drain();
        assertEquals("b1", loader.icon("b"));
        assertEquals(1, updates);
        assertTrue(worker.isEmpty());
    }

    @Test public void lateScanCannotReplaceNewListOrChangeAnOpenPicker() {
        loader.refresh();
        drain();
        List<String> picker = visible;
        source = List.of("old");
        loader.refresh();
        worker.remove().run();
        source = List.of("new");
        loader.refresh();
        main.remove().run();
        assertSame(picker, visible);
        drain();
        assertEquals(List.of("new"), visible);
        assertEquals("a", picker.get(0));
        assertThrows(UnsupportedOperationException.class, picker::clear);
        assertNull(loader.icon(picker.get(0)));
        assertTrue(worker.isEmpty());
    }

    @Test public void staleIconCannotOverwriteAReplacementOrCancelItsPendingLoad() {
        loader.refresh();
        drain();
        loader.icon("a");
        worker.remove().run();
        loader.invalidate("a"::equals);
        loader.icon("a");
        main.remove().run();
        assertNull(loader.icon("a"));
        assertEquals(1, worker.size());
        assertEquals(0, updates);
        drain();
        assertEquals("a2", loader.icon("a"));
        assertEquals(1, updates);
    }

    @Test public void detachingDiscardsQueuedWorkAndInFlightUpdates() {
        loader.refresh();
        drain();
        loader.icon("a");
        loader.icon("b");
        worker.remove().run();
        loader.invalidate(entry -> true);
        drain();
        assertEquals(1, loads);
        assertEquals(0, updates);
        loader.refresh();
        loader.invalidate(entry -> true);
        drain();
        assertEquals(1, queries);
    }

    @Test public void unchangedEntriesSurviveRefreshButEvictionFollowsLastUse() {
        loader.refresh();
        drain();
        loader.icon("a");
        loader.icon("b");
        drain();
        loader.refresh();
        drain();
        assertEquals("a1", loader.icon("a"));
        loader.icon("c");
        drain();
        assertEquals("a1", loader.icon("a"));
        assertNull(loader.icon("b"));
        drain();
        assertEquals("b4", loader.icon("b"));
    }

    @Test public void failedQueryKeepsTheListAndBrokenIconsDoNotLoop() {
        source = List.of("broken", "ok");
        loader.refresh();
        drain();
        loader.icon("broken");
        drain();
        assertNull(loader.icon("broken"));
        assertTrue(worker.isEmpty());
        source = null;
        loader.refresh();
        drain();
        assertEquals(List.of("broken", "ok"), visible);
        loader.icon("ok");
        drain();
        assertEquals("ok2", loader.icon("ok"));
    }

    @Test public void fastScrollingBoundsOutstandingLoadsAndCanRequestAgain() {
        source = new ArrayList<>();
        for (int i = 0; i < 100; i++) source.add("app" + i);
        loader.refresh();
        drain();
        for (String entry : visible) loader.icon(entry);
        assertEquals(32, worker.size());
        drain();
        assertNull(loader.icon("app99"));
        drain();
        assertEquals("app9933", loader.icon("app99"));
    }
}
