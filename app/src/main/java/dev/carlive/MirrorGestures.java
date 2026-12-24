package dev.carlive;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.graphics.Path;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;

public final class MirrorGestures extends AccessibilityService {
    static MirrorGestures connected;
    private Path path;
    private long start;

    @Override protected void onServiceConnected() { connected = this; }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { path = null; }
    @Override public void onDestroy() {
        connected = null;
        super.onDestroy();
    }

    void gesture(MotionEvent event, float[] point) {
        if (point == null || event.getPointerCount() != 1 || getSystemService(KeyguardManager.class).isKeyguardLocked()) {
            path = null;
            return;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                path = new Path();
                path.moveTo(point[0], point[1]);
                start = event.getEventTime();
            }
            case MotionEvent.ACTION_MOVE -> { if (path != null) path.lineTo(point[0], point[1]); }
            case MotionEvent.ACTION_UP -> {
                if (path == null) return;
                path.lineTo(point[0], point[1]);
                long duration = Math.max(50, Math.min(2000, event.getEventTime() - start));
                GestureDescription gesture = new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(path, 0, duration)).build();
                dispatchGesture(gesture, null, null);
                path = null;
            }
            default -> path = null;
        }
    }
}
