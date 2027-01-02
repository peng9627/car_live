package dev.carlive;

import org.junit.Test;

import static org.junit.Assert.*;

public class DashboardGridTest {
    @Test public void changingSplitAndResolutionKeepsTheCommittedPage() {
        Geometry.Pager left = new Geometry.Pager();
        Geometry.Pager right = new Geometry.Pager();
        left.layout(726.4f, 5);
        right.layout(470.4f, 7);
        left.drag(-220);
        left.settle();
        right.drag(-940);
        right.settle();
        assertTrue(left.layout(598.4f, 6));
        assertTrue(right.layout(598.4f, 6));
        assertEquals(598.4f, left.offset(), .01f);
        assertEquals(1196.8f, right.offset(), .01f);
        right.layout(920, 3);
        assertEquals(1840, right.offset(), .01f);
    }

    @Test public void refreshClampsToLastPageAndResetReopensFirst() {
        Geometry.Pager grid = new Geometry.Pager();
        grid.layout(600, 5);
        grid.drag(-6000);
        grid.settle();
        assertEquals(2400, grid.offset(), 0);
        grid.layout(600, 3);
        assertEquals(1200, grid.offset(), 0);
        grid.reset();
        assertEquals(0, grid.offset(), 0);
        grid.drag(500);
        grid.settle();
        assertEquals(0, grid.offset(), 0);
    }

    @Test public void redrawKeepsDragButResizingAndCancellationDiscardIt() {
        Geometry.Pager grid = new Geometry.Pager();
        grid.layout(800, 3);
        grid.drag(-200);
        assertFalse(grid.layout(800, 3));
        assertEquals(200, grid.offset(), 0);
        grid.settle();
        grid.drag(-500);
        grid.cancel();
        assertEquals(800, grid.offset(), 0);
        grid.drag(-500);
        assertTrue(grid.layout(650, 3));
        assertEquals(650, grid.offset(), 0);
        grid.drag(100);
        grid.settle();
        assertEquals(650, grid.offset(), 0);
    }

    @Test public void focusFollowsComponentAndPaneInsteadOfListPosition() {
        Dashboard.HitIds ids = new Dashboard.HitIds();
        int drawer = ids.app("clock/.Main", 0);
        int left = ids.app("clock/.Main", 1);
        int right = ids.app("clock/.Main", 2);
        assertTrue(drawer >= Dashboard.HitIds.FIRST_APP);
        assertNotEquals(drawer, left);
        assertNotEquals(left, right);
        assertNotEquals(right, ids.app("files/.Main", 2));
        assertNotEquals(left, ids.app("clock/.Other", 1));
        assertEquals(left, ids.app("clock/.Main", 1));
    }
}
