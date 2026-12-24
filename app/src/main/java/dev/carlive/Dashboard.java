package dev.carlive;

import static dev.carlive.Palette.*;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import java.util.function.IntConsumer;

final class Dashboard extends FrameLayout {
    private static final int HOME = 0, APPS = 1, WORK = 2;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("M 月 d 日   EEEE", Locale.CHINA);
    private final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Catalog catalog;
    private final PanelConnection panels;
    private final IntConsumer media;
    private final ArrayList<Hit> hits = new ArrayList<>();
    private final Runnable[] shortcuts = {this::home, this::back, this::openDrawer, this::layoutMode, this::playPause};
    private final RectF noticeArea = new RectF();
    private final RectF railArea = new RectF();
    private final Window[] slots = new Window[2];
    private int mode, active, page;
    private boolean split;
    private String message = "";
    private final Runnable clear = () -> { message = ""; invalidate(); };
    private final Runnable clock = new Runnable() {
        @Override public void run() {
            invalidate();
            postDelayed(this, 60000 - System.currentTimeMillis() % 60000);
        }
    };
    private Hit pressed;
    private float unit;
    private record Hit(RectF area, Runnable action) {}

    public Dashboard(Context context) {
        this(context, Catalog.shared(context), null, null);
    }

    Dashboard(Context context, Catalog catalog, PanelConnection panels, IntConsumer media) {
        super(context);
        this.catalog = catalog;
        this.panels = panels;
        this.media = media;
        setWillNotDraw(false);
        setBackgroundColor(BASE);
        setMotionEventSplittingEnabled(false);
        if (panels != null) {
            for (int slot = 0; slot < 2; slot++) {
                slots[slot] = new Window(context, slot);
                slots[slot].setVisibility(GONE);
                addView(slots[slot]);
            }
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        clock.run();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(clock);
        removeCallbacks(clear);
        super.onDetachedFromWindow();
    }

    void notice(String text) {
        message = text;
        removeCallbacks(clear);
        postDelayed(clear, 3600);
        invalidate();
    }

    void home() {
        backgroundVisibleTasks();
        mode = HOME;
        showMode();
    }

    private void openDrawer() { drawer(active); }

    void drawer(int target) {
        backgroundVisibleTasks();
        active = target;
        page = 0;
        mode = APPS;
        showMode();
    }

    private void backgroundVisibleTasks() {
        if (panels == null || mode != WORK) return;
        if (split) {
            panels.background(0);
            panels.background(1);
        } else {
            panels.background(active);
        }
    }

    void back() {
        if (mode != WORK) {
            home();
            return;
        }
        int slot = active;
        panels.key(slot, false, success -> post(() -> {
            if (slot == active && !Boolean.TRUE.equals(success)) home();
        }));
    }

    void paste(java.util.function.Consumer<Boolean> callback) {
        if (mode != WORK) {
            if (callback != null) callback.accept(false);
            return;
        }
        panels.key(active, true, callback);
    }

    private void playPause() { media.accept(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); }

    private boolean available() {
        if (panels != null && panels.ready()) return true;
        notice("请在手机上授权 Shizuku，开启独立应用");
        if (panels != null) panels.connect();
        return false;
    }

    void shortcut(int slot) {
        Catalog.Entry entry = catalog.selected(slot);
        if (entry == null) { drawer(slot); return; }
        if (!available()) return;
        active = slot;
        split = false;
        slots[slot].choose(entry.component(), null);
        mode = WORK;
        showMode();
        attachVisible();
    }

    void scene() {
        if (!available()) return;
        Catalog.Entry left = catalog.selected(0), right = catalog.selected(1);
        if (left == null || right == null) {
            drawer(left == null ? 0 : 1);
            notice("请先选择左右两个应用");
            return;
        }
        if (left.pkg().equals(right.pkg())) { notice("请为左右屏选择不同应用"); return; }
        slots[0].choose(left.component(), null);
        slots[1].choose(right.component(), null);
        mode = WORK;
        split = true;
        active = 0;
        showMode();
        attachVisible();
    }

    void move(String task) {
        if (!available()) return;
        slots[active].choose(null, task);
        mode = WORK;
        showMode();
        attachVisible();
    }

    void layoutMode() {
        if (mode != WORK) { scene(); return; }
        if (!split) { scene(); return; }
        if (catalog.ratio() == 50) split = false;
        catalog.prefs.edit().putInt(Catalog.RATIO, catalog.ratio() == 60 ? 50 : 60).apply();
        showMode();
    }

    void refresh() {
        requestLayout();
        invalidate();
        attachVisible();
    }

    private void attachVisible() {
        for (Window window : slots) {
            if (window != null && window.isShown()) window.attach();
        }
    }

    private void showMode() {
        if (panels != null) {
            for (Window slot : slots) slot.setVisibility(mode == WORK && (split || slot.slot == active) ? VISIBLE : GONE);
        }
        requestLayout();
        invalidate();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec);
        setMeasuredDimension(width, height);
        int start = Geometry.rail(width, height), middle = Geometry.split(width, height, catalog.ratio());
        for (Window slot : slots) {
            if (slot == null || slot.getVisibility() == GONE) continue;
            int size = split ? (slot.slot == 0 ? middle - start - 2 : width - middle - 2) : width - start;
            slot.measure(MeasureSpec.makeMeasureSpec(Math.max(1, size), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        }
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int start = Geometry.rail(getWidth(), getHeight());
        for (Window slot : slots) {
            if (slot == null || slot.getVisibility() == GONE) continue;
            int offset = slot.slot == 1 && split ? getWidth() - slot.getMeasuredWidth() : start;
            slot.layout(offset, 0, offset + slot.getMeasuredWidth(), getHeight());
        }
    }

    private final class Window extends SurfaceView implements SurfaceHolder.Callback {
        final int slot;
        String pendingApp, task;
        private long attachRequest;
        private final Runnable retry = () -> {
            if (isShown()) attach();
        };

        Window(Context context, int slot) {
            super(context);
            this.slot = slot;
            getHolder().addCallback(this);
        }

        void choose(String component, String move) {
            attachRequest++;
            removeCallbacks(retry);
            pendingApp = component;
            task = move;
            if (isShown()) attach();
        }

        void attach() {
            removeCallbacks(retry);
            if (!getHolder().getSurface().isValid() || getWidth() < 120 || getHeight() < 120) return;
            final long request = ++attachRequest;
            final String app = pendingApp, pendingTask = task;
            boolean queued = panels.attach(slot, getHolder().getSurface(), getWidth(), getHeight(), catalog.dpi(),
                    app, pendingTask, attached -> {
                        post(() -> {
                            if (request != attachRequest) return;
                            if (!attached) {
                                retryLater();
                                return;
                            }
                            if (!Objects.equals(app, pendingApp) || !Objects.equals(pendingTask, task)) return;
                            pendingApp = task = null;
                            invalidate();
                        });
                    });
            if (!queued) retryLater();
        }

        private void retryLater() {
            removeCallbacks(retry);
            postDelayed(retry, 1500);
        }

        @Override protected void onDetachedFromWindow() {
            attachRequest++;
            removeCallbacks(retry);
            super.onDetachedFromWindow();
        }

        @Override public void surfaceCreated(SurfaceHolder holder) { }
        @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { attach(); }
        @Override public void surfaceDestroyed(SurfaceHolder holder) {
            attachRequest++;
            removeCallbacks(retry);
            panels.detach(slot);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            active = slot;
            if (event.getActionMasked() == MotionEvent.ACTION_UP) performClick();
            if (!panels.touch(slot, event) && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                notice("副屏输入不可用");
            }
            return true;
        }

        @Override public boolean performClick() { super.performClick(); return true; }
    }

    private void fill(Canvas canvas, RectF area, float radius, int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        canvas.drawRoundRect(area, radius, radius, paint);
    }

    private void label(Canvas canvas, String text, float center, float middle, float size, int color, float width) {
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        paint.setTextSize(size);
        paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        CharSequence line = TextUtils.ellipsize(text, paint, Math.max(1, width), TextUtils.TruncateAt.END);
        canvas.drawText(line.toString(), center, middle - (paint.ascent() + paint.descent()) / 2, paint);
    }

    private void button(Canvas canvas, RectF area, String title, boolean selected, Runnable action) {
        fill(canvas, area, unit * 0.95f, selected ? ACCENT : RAISED);
        label(canvas, title, area.centerX(), area.centerY(), unit * 1.6f, selected ? DARK : INK, area.width() * .92f);
        hits.add(new Hit(area, action));
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        hits.clear();
        int width = getWidth(), height = getHeight();
        unit = Math.min(width / 72f, height / 45f);
        int start = Geometry.rail(width, height);
        if (mode == HOME) drawHome(canvas, start, width, height);
        if (mode == APPS) drawApps(canvas, start, width, height);
        if (panels != null) {
            float gap = unit * .62f, size = height / 5f;
            railArea.set(0, 0, start, height);
            fill(canvas, railArea, 0, PANEL);
            String layout = mode != WORK || !split ? "分屏" : catalog.ratio() == 60 ? "等分" : "全屏";
            String[] names = {"主页", "返回", "应用", layout, "播放"};
            for (int index = 0; index < 5; index++) {
                RectF bounds = railButton(index, size, gap, start);
                button(canvas, bounds, names[index], (index == 0 && mode == HOME) || (index == 2 && mode == APPS), shortcuts[index]);
            }
        }
    }

    private final RectF[] railButtons = {new RectF(), new RectF(), new RectF(), new RectF(), new RectF()};

    private RectF railButton(int index, float size, float gap, float start) {
        RectF target = railButtons[index];
        target.set(gap, size * index + gap, start - gap, size * (index + 1) - gap);
        return target;
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (!message.isEmpty()) {
            float center = getWidth() / 2f;
            RectF area = noticeArea;
            area.set(center * .25f, getHeight() - unit * 7, center * 1.75f, getHeight() - unit * 2);
            fill(canvas, area, unit, WARN);
            label(canvas, message, area.centerX(), area.centerY(), unit * 1.55f, DARK, area.width() - unit);
        }
    }

    private void drawHome(Canvas canvas, int start, int width, int height) {
        float pad = unit * 1.5f;
        float left = panels == null ? 0 : start + pad, right = panels == null ? width : width - pad;
        float top = panels == null ? 0 : pad, bottom = panels == null ? height : height * .62f;
        RectF art = new RectF(left, top, right, bottom);
        route(canvas, art);
        float center = left + art.width() * .25f;
        LocalDateTime now = LocalDateTime.now();
        float timeSize = Math.min(art.height() * .345f, art.width() * .157f);
        label(canvas, CLOCK.format(now), center, top + art.height() * .42f, timeSize, INK, art.width() * .49f);
        float dateSize = panels == null ? art.width() * .043f : unit * 1.85f;
        label(canvas, DAY.format(now), center, top + art.height() * .75f, dateSize, ACCENT, art.width() * .46f);
        if (panels == null) return;
        float span = (right - left + pad) / 3;
        String[] captions = {"左屏  /  导航", "右屏  /  媒体", "快捷场景"};
        for (int index = 0; index < 3; index++) {
            int slot = index;
            RectF area = new RectF(left + index * span, bottom + pad, left + (index + 1) * span - pad, height - pad);
            fill(canvas, area, unit * 1.4f, index == 2 ? ACCENT : PANEL);
            label(canvas, captions[index], area.centerX(), area.top + area.height() * .32f, unit * 1.5f,
                    index == 2 ? DARK : MUTED, area.width() - pad);
            label(canvas, index == 2 ? "并排打开" : catalog.title(index), area.centerX(), area.top + area.height() * .67f,
                    unit * 2.35f, index == 2 ? DARK : INK, area.width() - pad);
            hits.add(new Hit(area, () -> { if (slot == 2) scene(); else shortcut(slot); }));
        }
    }

    private void route(Canvas canvas, RectF area) {
        canvas.save();
        Path clip = new Path();
        clip.addRoundRect(area, unit * 1.5f, unit * 1.5f, Path.Direction.CW);
        canvas.clipPath(clip);
        canvas.translate(area.left, area.top);
        float width = area.width(), height = area.height();
        paint.setShader(new LinearGradient(0, 0, width, height, PANEL, RAISED, Shader.TileMode.CLAMP));
        fill(canvas, new RectF(0, 0, width, height), 0, PANEL);
        paint.setShader(null);
        paint.setColor(ACCENT);
        canvas.drawCircle(.785f * width, .385f * height, height * .184f, paint);
        for (int row = 0; row < 2; row++) {
            Path ridge = new Path();
            ridge.moveTo(width * .35f, height);
            for (int step = 0; step <= 16; step++) {
                float horizontal = (.41f + step * .04f) * width;
                float vertical = height * (.53f + row * .12f + .12f * (float) Math.cos(step * 1.35f + row * 3));
                if (step < 4) vertical += height * (4 - step) * .095f;
                ridge.lineTo(horizontal, vertical);
            }
            ridge.lineTo(width * 1.1f, height);
            ridge.close();
            paint.setColor(row == 0 ? RAISED : BASE);
            canvas.drawPath(ridge, paint);
        }
        for (int line = -1; line <= 1; line++) {
            Path road = new Path();
            road.moveTo(width * (.73f + .11f * line), height);
            road.cubicTo(width * (.51f + line * .07f), height * .81f, width * .96f, height * .74f, width * .76f, height * .59f);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(height * .014f);
            paint.setColor(line == 0 ? ACCENT : MUTED);
            canvas.drawPath(road, paint);
        }
        paint.setStyle(Paint.Style.FILL);
        canvas.restore();
    }

    private void drawApps(Canvas canvas, int start, int width, int height) {
        float pad = unit, top = unit * 8f;
        float span = (width - start - 2 * pad) / 4;
        int columns = Math.max(4, Math.min(9, (int) ((width - start) / (unit * 12))));
        int capacity = columns * 2;
        int last = Math.max(0, (catalog.items.size() - 1) / capacity);
        String[] names = {"设为左屏", "设为右屏", "上一页", "下一页"};
        Runnable[] actions = {() -> drawer(0), () -> drawer(1),
                () -> { page = Math.max(0, page - 1); invalidate(); },
                () -> { page = Math.min(last, page + 1); invalidate(); }};
        for (int index = 0; index < 4; index++) {
            button(canvas, new RectF(start + pad + span * index, pad, start + span * (index + 1), top - pad),
                    names[index], active == index, actions[index]);
        }
        if (catalog.items.isEmpty()) label(canvas, "未找到可启动的应用", width / 2f, height / 2f, 2 * unit, MUTED, width);
        float cell = (float) (width - start) / columns;
        float row = (height - top) / 2;
        for (int index = 0; index < capacity && index + page * capacity < catalog.items.size(); index++) {
            Catalog.Entry item = catalog.items.get(index + page * capacity);
            int column = index % columns, line = index / columns;
            RectF area = new RectF(start + column * cell, top + line * row, start + (column + 1) * cell, top + (line + 1) * row);
            int center = (int) area.centerX(), middle = (int) (area.top + row * .36f), half = (int) (unit * 3);
            Drawable icon = item.icon();
            icon.setBounds(center - half, middle - half, center + half, middle + half);
            icon.draw(canvas);
            label(canvas, item.label(), center, area.top + row * .75f, unit * 1.65f, INK, cell - pad);
            hits.add(new Hit(area, () -> {
                catalog.select(active, item);
                if (split && available()) scene();
                else shortcut(active);
            }));
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        float horizontal = event.getX(), vertical = event.getY();
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            pressed = null;
            for (Hit hit : hits) if (hit.area.contains(horizontal, vertical)) pressed = hit;
        } else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            if (pressed != null && pressed.area.contains(horizontal, vertical)) pressed.action.run();
            pressed = null;
            performClick();
        } else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) pressed = null;
        return true;
    }

    @Override public boolean performClick() { super.performClick(); return true; }
}
