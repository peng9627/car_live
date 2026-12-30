package dev.carlive;

import android.view.Surface;
import android.view.MotionEvent;

interface IPanes {
    void destroy() = 16777114;
    int attach(int slot, in Surface surface, int width, int height, int dpi) = 1;
    void detach(int slot) = 2;
    boolean launch(int slot, String component) = 3;
    boolean touch(int slot, in MotionEvent motion) = 4;
    boolean key(int slot, int code) = 5;
    String[] recent() = 6;
    boolean move(int slot, String task) = 7;
    void releaseAll() = 8;
    String visibleTask() = 9;
    int capabilities() = 10;
    String capabilityMessage() = 11;
    void background(int slot) = 12;
    int attachDesktop(in Surface surface, int width, int height, int dpi) = 13;
    void detachDesktop() = 14;
}
