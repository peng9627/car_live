package dev.carlive;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;

final class Palette {
    static final int BASE = 0xff10151e, PANEL = 0xff1b2635, RAISED = 0xff27374a;
    static final int INK = 0xfff1f5fa, MUTED = 0xffadbdcf, ACCENT = 0xff87ecd2;
    static final int DARK = 0xff102724, WARN = 0xffffc787, BLUE = 0xffaccaff;
    static final int GAP = 12, EDGE = 20, ROUND = 18, BODY = 15, LABEL = 14, TITLE = 21;
    static final int TRANSPARENT = Color.TRANSPARENT;

    static GradientDrawable tile(int background, float radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(background);
        shape.setCornerRadius(radius);
        return shape;
    }
}
