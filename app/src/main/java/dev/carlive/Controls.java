package dev.carlive;

import android.os.Handler;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;

final class Controls {
    private final DriveService driver;
    private final Handler main;
    private long downTime;
    private int sequence;
    private int primary;
    private boolean paired;

    Controls(DriveService driver, Handler main) {
        this.driver = driver;
        this.main = main;
    }

    void reset() {
        sequence++;
        // 暂停或断线时也要结束已经下发的按压，避免副屏继续识别长按。
        if (downTime != 0) point(MotionEvent.ACTION_CANCEL, 0, 0, 0, 0);
        downTime = 0;
        paired = false;
        primary = 0;
    }

    void fromCar(int action, int firstX, int firstY, int secondX, int secondY) {
        int kind = action & 255;
        if (downTime != 0 && (kind == MotionEvent.ACTION_DOWN || (kind >= 10 && kind <= 12))) reset();
        if (kind == 10 || kind == 11 || kind == 12) {
            int token = ++sequence;
            point(0, firstX, firstY, -1, -1);
            main.postDelayed(() -> {
                if (token != sequence) return;
                point(1, firstX, firstY, -1, -1);
            }, kind == 12 ? 660 : 35);
            if (kind == 11) main.postDelayed(() -> {
                if (token == sequence) fromCar(10, firstX, firstY, -1, -1);
            }, 125);
        } else {
            sequence++;
            point(action, firstX, firstY, secondX, secondY);
        }
    }

    private void point(int action, int firstX, int firstY, int secondX, int secondY) {
        int kind = action & 255;
        long now = SystemClock.uptimeMillis();
        if (kind == MotionEvent.ACTION_DOWN) {
            downTime = now;
            paired = false;
            primary = 0;
        }
        if (downTime == 0 || (kind > 3 && kind != 5 && kind != 6)) return;
        if (kind != MotionEvent.ACTION_POINTER_UP && kind != MotionEvent.ACTION_POINTER_DOWN) action = kind;
        if (kind == MotionEvent.ACTION_POINTER_DOWN) {
            if (paired || secondX < 0 || secondY < 0) return;
            paired = true;
            action = kind | 256;
        }
        if (kind == MotionEvent.ACTION_POINTER_UP && (!paired || (action >>> 8) > 1)) return;
        if (paired && (secondX < 0 || secondY < 0)) {
            action = kind = MotionEvent.ACTION_CANCEL;
            paired = false;
        }
        int count = paired ? 2 : 1;
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        boolean normalized = driver.catalog.enabled(Catalog.NORMALIZED);
        for (int index = 0; index < count; index++) {
            MotionEvent.PointerProperties property = properties[index] = new MotionEvent.PointerProperties();
            property.id = index == 0 ? primary : 1 - primary;
            property.toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords point = coords[index] = new MotionEvent.PointerCoords();
            point.x = Geometry.scaled(index == 0 ? firstX : secondX, driver.width(), normalized);
            point.y = Geometry.scaled(index == 0 ? firstY : secondY, driver.height(), normalized);
            point.pressure = kind == 1 ? 0 : 1;
            point.size = 1;
        }
        MotionEvent event = MotionEvent.obtain(downTime, now, action, count, properties, coords,
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try { driver.route(event); }
        finally { event.recycle(); }
        if (kind == 6) {
            if ((action >>> 8) == 0) primary = 1 - primary;
            paired = false;
        }
        if (kind == 1 || kind == 3) downTime = 0;
    }
}
