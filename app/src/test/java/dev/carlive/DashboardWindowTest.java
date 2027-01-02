package dev.carlive;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class DashboardWindowTest {
    private record Request(String app, String task, PanelConnection.AttachCallback callback) {}

    private final Dashboard.PendingWindow pending = new Dashboard.PendingWindow();
    private final List<Request> requests = new ArrayList<>();
    private int retries;
    private boolean accepted = true;

    private Request attach() {
        pending.attach((app, task, callback) -> {
            requests.add(new Request(app, task, callback));
            return accepted;
        }, () -> retries++);
        return requests.get(requests.size() - 1);
    }

    @Test public void resizeDuringTransferOnlyRebindsSurface() {
        pending.choose(null, "23:app");
        Request first = attach();
        Request resize = attach();
        assertEquals("23:app", first.task());
        assertNull(resize.task());
        first.callback().done(true);
        resize.callback().done(true);
        assertNull(attach().task());
        assertEquals(0, retries);
    }

    @Test public void attemptedLaunchIsNotRepeatedBySurfaceRetries() {
        pending.choose("app/.Main", null);
        Request launch = attach();
        assertEquals("app/.Main", launch.app());
        // 回调表示副屏已绑定。即使 launch 被系统拒绝，动作也不能再次下发。
        launch.callback().done(true);
        for (int index = 0; index < 2; index++) {
            Request retry = attach();
            assertNull(retry.app());
            retry.callback().done(false);
        }
        assertEquals(2, retries);
    }

    @Test public void failedBindPreservesActionEvenWhenResizeIsQueued() {
        pending.choose(null, "23:app");
        Request first = attach();
        Request resize = attach();
        assertNull(resize.task());
        first.callback().done(false);
        resize.callback().done(true);
        assertEquals(1, retries);
        Request retry = attach();
        assertEquals("23:app", retry.task());
        retry.callback().done(true);
        assertNull(attach().task());
    }

    @Test public void surfaceRecreationKeepsActionOnlyIfNotAttempted() {
        pending.choose("app/.Main", null);
        Request first = attach();
        pending.surfaceLost();
        first.callback().done(false);
        assertEquals(0, retries);
        assertEquals("app/.Main", attach().app());
    }

    @Test public void unqueuedActionSurvivesTemporaryRejectionButExpiresAfterRetryLimit() {
        pending.choose(null, "23:app");
        accepted = false;
        attach();
        accepted = true;
        Request submitted = attach();
        assertEquals("23:app", submitted.task());
        submitted.callback().done(true);
        assertEquals(1, retries);

        pending.choose("other/.Main", null);
        accepted = false;
        for (int index = 0; index < 3; index++) attach();
        assertEquals(3, retries);
        accepted = true;
        assertNull(attach().app());
    }

    @Test public void staleFailuresCannotRetryAfterNewChoiceOrSurfaceLoss() {
        pending.choose(null, "23:app");
        Request previous = attach();
        pending.choose("new/.Main", null);
        previous.callback().done(false);
        Request next = attach();
        assertEquals("new/.Main", next.app());
        pending.surfaceLost();
        next.callback().done(false);
        assertEquals(0, retries);
    }
}
