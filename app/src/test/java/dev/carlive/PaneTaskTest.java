package dev.carlive;

import android.hardware.display.DisplayManager;
import android.view.Display;

import java.lang.reflect.InvocationTargetException;
import java.util.List;

import org.junit.Test;

import static org.junit.Assert.*;

public class PaneTaskTest {
    @Test public void globalWakeRequiresConfirmedSleepOnBothDisplaysAndCooldown() {
        assertFalse(PanePower.allowGlobalWake(Display.STATE_ON, Display.STATE_OFF, 5000));
        assertFalse(PanePower.allowGlobalWake(Display.STATE_OFF, Display.STATE_ON, 5000));
        assertFalse(PanePower.allowGlobalWake(Display.STATE_UNKNOWN, Display.STATE_OFF, 5000));
        assertFalse(PanePower.allowGlobalWake(Display.STATE_OFF, Display.STATE_UNKNOWN, 5000));
        assertFalse(PanePower.allowGlobalWake(Display.STATE_OFF, Display.STATE_OFF, 4999));
        assertTrue(PanePower.allowGlobalWake(Display.STATE_OFF, Display.STATE_OFF, 5000));
        assertTrue(PanePower.allowGlobalWake(Display.STATE_DOZE, Display.STATE_OFF, 5000));
    }

    public static class Task {
        public int userId = 10;
        public int displayId = 4;
        public int topActivityType = 1;
    }

    @Test public void onlyOrdinaryTasksOfTheCurrentUserOnTheSelectedPaneAreEligible() throws Exception {
        Task task = new Task();
        assertTrue(PaneTaskManager.isPaneTask(task, 4, 10));
        assertFalse(PaneTaskManager.isPaneTask(task, 4, 0));
        assertFalse(PaneTaskManager.isPaneTask(task, 5, 10));
        task.topActivityType = 2;
        assertFalse(PaneTaskManager.isPaneTask(task, 4, 10));
        task.topActivityType = 1;
        task.displayId = 0;
        assertFalse(PaneTaskManager.isPaneTask(task, 0, 10));
    }

    public static class RemovalOnly {
        public boolean removeTask(int id) {
            fail("Changing panes must never remove an existing task");
            return true;
        }
    }

    @Test public void unsupportedBackgroundOperationPreservesTask() throws Exception {
        assertFalse(PaneTaskManager.moveTaskToBack(RemovalOnly.class, new RemovalOnly(), 42));
    }

    public static class Rejecting extends RemovalOnly {
        int requestedTask;
        public boolean moveTaskToBack(int id, boolean nonRoot) {
            requestedTask = id;
            return false;
        }
    }

    @Test public void rejectedMoveIsNotReportedAsSuccessOrEscalatedToRemoval() throws Exception {
        Rejecting tasks = new Rejecting();
        assertFalse(PaneTaskManager.moveTaskToBack(Rejecting.class, tasks, 42));
        assertEquals(42, tasks.requestedTask);
    }

    public static class RootFallback extends Rejecting {
        int movedTask;
        public void moveRootTaskToBack(int id) {
            movedTask = id;
        }
    }

    @Test public void compatibleRootOperationCanStillMoveTheSelectedTask() throws Exception {
        RootFallback tasks = new RootFallback();
        assertTrue(PaneTaskManager.moveTaskToBack(RootFallback.class, tasks, 42));
        assertEquals(42, tasks.requestedTask);
        assertEquals(42, tasks.movedTask);
    }

    @Test public void displayGroupIdTakesPriorityOverRequestedFlag() {
        assertTrue(PanePower.hasOwnGroup(3, 0));
        assertFalse(PanePower.hasOwnGroup(0, 1 << 8));
        assertTrue(PanePower.hasOwnGroup(-1, 1 << 8));
        assertFalse(PanePower.hasOwnGroup(-1, 1 << 9));
    }

    @Test public void onlyDesktopAdvertisesPresentation() {
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
        assertEquals(flags, PaneDisplays.baseFlags(0));
        assertEquals(flags, PaneDisplays.baseFlags(1));
        assertEquals(flags | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
                PaneDisplays.baseFlags(PaneDisplays.DESKTOP_SLOT));
    }

    public static class MixedRoot extends Task {
        public int[] childTaskUserIds = {10, 11};
    }

    @Test public void rootWithAnotherUsersChildCannotBeMovedOrResized() throws Exception {
        MixedRoot root = new MixedRoot();
        assertFalse(PaneTaskManager.isPaneTask(root, 4, 10));
        assertFalse(PaneTaskManager.isStandardTask(root, -1, 10));
        root.childTaskUserIds = new int[]{10};
        assertTrue(PaneTaskManager.isStandardTask(root, -1, 10));
        assertFalse(PaneTaskManager.isStandardTask(root, -1, 11));
    }

    public static class LegacyTasks {
        int globalRequests;
        public List<Integer> getAllRootTaskInfos() {
            globalRequests++;
            return List.of(1, 2);
        }
    }

    public static class ModernTasks extends LegacyTasks {
        public List<Integer> getAllRootTaskInfosOnDisplay(int display) {
            if (display == 0) throw new SecurityException("not allowed");
            return List.of(display);
        }
    }

    @Test public void globalQueryIsOnlyUsedIfRequestedOrDisplaySpecificMethodIsMissing() throws Exception {
        ModernTasks tasks = new ModernTasks();
        assertEquals(List.of(4), PaneTaskManager.roots(ModernTasks.class, tasks, 4));
        assertThrows(InvocationTargetException.class,
                () -> PaneTaskManager.roots(ModernTasks.class, tasks, 0));
        assertEquals(0, tasks.globalRequests);
        assertEquals(List.of(1, 2), PaneTaskManager.roots(ModernTasks.class, tasks, -1));
        assertEquals(List.of(1, 2), PaneTaskManager.roots(LegacyTasks.class, tasks, 4));
        assertEquals(2, tasks.globalRequests);
    }

    @Test public void launchAndHomeRemainBoundToOwnerAndSelectedPane() {
        List<String> launch = PaneTasks.command(10, 4, "app/.Main", true, true);
        assertEquals("10", launch.get(launch.indexOf("--user") + 1));
        assertEquals("4", launch.get(launch.indexOf("--display") + 1));
        assertTrue(launch.contains("--windowingMode"));
        assertTrue(launch.contains("--activity-multiple-task"));
        assertEquals("app/.Main", launch.get(launch.indexOf("-n") + 1));
        List<String> home = PaneTasks.command(11, 5, null, false, false);
        assertEquals("11", home.get(home.indexOf("--user") + 1));
        assertEquals("5", home.get(home.indexOf("--display") + 1));
        assertTrue(home.contains("android.intent.category.HOME"));
        assertFalse(home.contains("-n"));
        assertFalse(home.contains("--activity-multiple-task"));
    }
}
