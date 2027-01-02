package dev.carlive;

import android.annotation.SuppressLint;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** 电源状态只由 PaneDisplays 在同一把锁内更新。各副屏共用整机唤醒冷却时间。 */
final class PanePower {
    private final Context context;
    private final PowerManager.WakeLock[] displayLocks;
    private final boolean[] ownPowerGroup;
    private final boolean[] alwaysUnlocked;
    private final long[] lastForceWake;
    private final long[] lastPowerRecovery;
    private long lastGlobalWake;
    private static final long POWER_RECOVERY_INTERVAL = 1500L;
    private static final long GLOBAL_WAKE_INTERVAL = 5000L;
    private static final int WAKE_REASON_APPLICATION = 2;
    private static final int GO_TO_SLEEP_REASON_APPLICATION = 0;
    private static final int DISPLAY_FLAG_OWN_GROUP = 1 << 8;
    private static final int DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 << 9;

    PanePower(Context context, int count) {
        this.context = context;
        displayLocks = new PowerManager.WakeLock[count];
        ownPowerGroup = new boolean[count];
        alwaysUnlocked = new boolean[count];
        lastForceWake = new long[count];
        lastPowerRecovery = new long[count];
    }

    // 公开的 Display.getFlags() 可读取系统接受的标志，但实际显示组编号未对普通应用公开。
    // 取不到组编号时采用系统返回的组标志，避免仅根据申请标志误判已获得独立显示组。
    @SuppressLint("PrivateApi")
    private static Object displayManagerGlobal() throws ReflectiveOperationException {
        return Class.forName("android.hardware.display.DisplayManagerGlobal")
                .getMethod("getInstance").invoke(null);
    }

    private static int displayGroup(int displayId) {
        try {
            Object global = displayManagerGlobal();
            Object info = global.getClass().getMethod("getDisplayInfo", int.class)
                    .invoke(global, displayId);
            if (info != null) return info.getClass().getField("displayGroupId").getInt(info);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "无法读取副屏显示组: " + unavailable.getClass().getSimpleName());
        }
        return -1;
    }

    static boolean hasOwnGroup(int groupId, int flags) {
        return groupId >= 0 ? groupId != 0 : (flags & DISPLAY_FLAG_OWN_GROUP) != 0;
    }

    void apply(int slot, Display display) {
        int displayId = display.getDisplayId();
        int flags = display.getFlags();
        ownPowerGroup[slot] = hasOwnGroup(displayGroup(displayId), flags);
        alwaysUnlocked[slot] = (flags & DISPLAY_FLAG_ALWAYS_UNLOCKED) != 0;
        android.util.Log.i("CarLive", "副屏电源策略 slot=" + slot + " display=" + displayId
                + " ownGroup=" + ownPowerGroup[slot] + " alwaysUnlocked=" + alwaysUnlocked[slot]);
        if (ownPowerGroup[slot]) ensureAwake(slot, displayId);
        else releaseDisplayLock(slot);
    }

    void ensureAwake(int slot, int displayId) {
        if (!ownPowerGroup[slot]) return;
        boolean awake = displayState(displayId) == Display.STATE_ON;
        holdDisplayAwake(slot, displayId, !awake);
        if (!awake && displayState(displayId) != Display.STATE_ON) {
            recoverDisplayPower(slot, displayId);
        }
    }

    private void holdDisplayAwake(int slot, int displayId, boolean forceWake) {
        if (Build.VERSION.SDK_INT < 34) return;
        PowerManager.WakeLock existing = displayLocks[slot];
        long now = SystemClock.elapsedRealtime();
        if (forceWake && now - lastForceWake[slot] < POWER_RECOVERY_INTERVAL) {
            forceWake = false;
        }
        if (existing != null && existing.isHeld() && !forceWake) return;
        PowerManager.WakeLock created = null;
        try {
            PowerManager power = context.getSystemService(PowerManager.class);
            if (power == null) throw new IllegalStateException("PowerManager 不可用");
            Method method = PowerManager.class.getMethod("newWakeLock",
                    int.class, String.class, int.class);
            int flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | (forceWake ? PowerManager.ACQUIRE_CAUSES_WAKEUP : 0);
            Object object = method.invoke(power, flags,
                    "CarLive:Panel-" + slot, displayId);
            if (!(object instanceof PowerManager.WakeLock)) {
                throw new IllegalStateException("WakeLock 类型异常");
            }
            created = (PowerManager.WakeLock) object;
            created.setReferenceCounted(false);
            created.acquire(2 * 60 * 1000L);
            if (forceWake) lastForceWake[slot] = now;
        } catch (InvocationTargetException rejected) {
            Throwable cause = rejected.getCause() == null ? rejected : rejected.getCause();
            android.util.Log.w("CarLive", "副屏熄屏保活被系统拒绝: "
                    + cause.getClass().getSimpleName(), cause);
            if (created != null) {
                try { created.release(); } catch (RuntimeException ignored) { }
            }
            return;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.w("CarLive", "副屏熄屏保活不可用: "
                    + unavailable.getClass().getSimpleName(), unavailable);
            if (created != null) {
                try { created.release(); } catch (RuntimeException ignored) { }
            }
            return;
        }
        displayLocks[slot] = created;
        if (existing != null && existing != created) {
            try {
                if (existing.isHeld()) existing.release();
            } catch (RuntimeException ignored) { }
        }
        android.util.Log.i("CarLive", "副屏熄屏保活已启用 slot=" + slot
                + " display=" + displayId + " unlocked=" + alwaysUnlocked[slot]
                + (forceWake ? " forceWake=true" : ""));
    }

    private int displayState(int displayId) {
        try {
            DisplayManager manager = context.getSystemService(DisplayManager.class);
            Display display = manager == null ? null : manager.getDisplay(displayId);
            if (display != null) return display.getState();
        } catch (RuntimeException ignored) { }
        return Display.STATE_UNKNOWN;
    }

    private void recoverDisplayPower(int slot, int displayId) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastPowerRecovery[slot] < POWER_RECOVERY_INTERVAL) return;
        lastPowerRecovery[slot] = now;
        if (tryWakeDisplay(displayId)) return;
        if (tryRequestDisplayPower(displayId)) return;
        if (tryGlobalWakeAndRestorePhone(slot, displayId)) return;
        android.util.Log.d("CarLive", "副屏熄屏恢复暂不可用 display=" + displayId);
    }

    private boolean tryWakeDisplay(int displayId) {
        if (Build.VERSION.SDK_INT < 36) return false;
        try {
            PowerManager power = context.getSystemService(PowerManager.class);
            if (power == null) return false;
            Method wakeUp = PowerManager.class.getMethod("wakeUp",
                    long.class, int.class, String.class, int.class);
            wakeUp.invoke(power, SystemClock.uptimeMillis(), WAKE_REASON_APPLICATION,
                    "CarLive:Panel-" + displayId, displayId);
            return true;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "按显示唤醒不可用 display=" + displayId + " "
                    + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private boolean tryRequestDisplayPower(int displayId) {
        try {
            Object global = displayManagerGlobal();
            try {
                Method state = global.getClass().getMethod("requestDisplayPower",
                        int.class, int.class);
                state.invoke(global, displayId, Display.STATE_ON);
                return true;
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                android.util.Log.d("CarLive", "按状态请求副屏电源不可用 "
                        + unavailable.getClass().getSimpleName());
            }
            try {
                Method power = global.getClass().getMethod("requestDisplayPower",
                        int.class, boolean.class);
                power.invoke(global, displayId, true);
                return true;
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                android.util.Log.d("CarLive", "开关式副屏电源请求不可用 "
                        + unavailable.getClass().getSimpleName());
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "无法访问副屏显示服务 display=" + displayId + " "
                    + unavailable.getClass().getSimpleName());
        }
        return false;
    }

    static boolean allowGlobalWake(int phone, int pane, long elapsed) {
        if (elapsed < GLOBAL_WAKE_INTERVAL) return false;
        return sleeping(phone) && sleeping(pane);
    }

    private static boolean sleeping(int state) {
        return state == Display.STATE_OFF || state == Display.STATE_DOZE
                || state == Display.STATE_DOZE_SUSPEND;
    }

    private boolean tryGlobalWakeAndRestorePhone(int slot, int displayId) {
        long now = SystemClock.elapsedRealtime();
        // 各面板共用同一台手机。无法确认主屏和副屏均已休眠时，不操作主屏电源。
        if (!allowGlobalWake(displayState(Display.DEFAULT_DISPLAY),
                displayState(displayId), now - lastGlobalWake)) return false;
        try {
            PowerManager power = context.getSystemService(PowerManager.class);
            if (power == null) return false;
            Method goToSleep = PowerManager.class.getMethod("goToSleep",
                    int.class, long.class, int.class, int.class);
            Method wakeUp = PowerManager.class.getMethod("wakeUp",
                    long.class, int.class, String.class);
            lastGlobalWake = now;
            wakeUp.invoke(power, SystemClock.uptimeMillis(), WAKE_REASON_APPLICATION,
                    "CarLive:Panel-" + slot);
            goToSleep.invoke(power, Display.DEFAULT_DISPLAY, SystemClock.uptimeMillis(),
                    GO_TO_SLEEP_REASON_APPLICATION, 0);
            return true;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            android.util.Log.d("CarLive", "全局唤醒回退不可用 "
                    + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    void reset(int slot) {
        releaseDisplayLock(slot);
        lastForceWake[slot] = lastPowerRecovery[slot] = 0;
        ownPowerGroup[slot] = false;
        alwaysUnlocked[slot] = false;
    }

    void releaseDisplayLock(int slot) {
        PowerManager.WakeLock lock = displayLocks[slot];
        displayLocks[slot] = null;
        if (lock == null) return;
        try {
            if (lock.isHeld()) lock.release();
        } catch (RuntimeException unavailable) {
            android.util.Log.d("CarLive", "释放副屏唤醒锁失败: "
                    + unavailable.getClass().getSimpleName());
        }
    }

    String status(VirtualDisplay[] displays) {
        int active = 0, grouped = 0, locked = 0, unlocked = 0, sleeping = 0;
        for (int slot = 0; slot < displays.length; slot++) {
            if (!PaneDisplays.attached(displays[slot])) continue;
            active++;
            if (ownPowerGroup[slot]) grouped++;
            if (alwaysUnlocked[slot]) unlocked++;
            PowerManager.WakeLock lock = displayLocks[slot];
            if (lock != null && lock.isHeld()) locked++;
            if (displayState(displays[slot].getDisplay().getDisplayId()) != Display.STATE_ON) sleeping++;
        }
        if (active == 0) return "虚拟屏可用";
        if (Build.VERSION.SDK_INT < 34) return "副屏可用 · 系统版本不支持熄屏保活";
        if (grouped < active) return "副屏可用 · 未获得独立电源组，熄屏后可能黑屏";
        if (locked < active) return "副屏可用 · 熄屏保活未启用";
        if (sleeping > 0) return "副屏可用 · 正在恢复熄屏后的显示";
        if (unlocked < active) return "副屏可用 · 熄屏保活已启用，锁屏后可能隐藏";
        return "副屏可用 · 熄屏保活已启用";
    }
}
