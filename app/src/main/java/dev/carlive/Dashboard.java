package dev.carlive;

import static dev.carlive.Palette.*;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewConfiguration;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.FrameLayout;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import java.util.function.IntConsumer;

final class Dashboard extends FrameLayout {
    private static final int HOME = 0, APPS = 1, WORK = 2, PICKER = 3;
    private static final int DRAWER_SCROLL = 0, LEFT_SCROLL = 1, RIGHT_SCROLL = 2;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("M 月 d 日   EEEE", Locale.CHINA);
    private final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Catalog catalog;
    private final PanelConnection panels;
    private final IntConsumer media;
    private final ArrayList<Hit> hits = new ArrayList<>();
    private final ArrayList<Hit> controlHits = new ArrayList<>();
    private final Runnable[] shortcuts = {this::home, this::back, this::openDrawer, this::layoutMode, this::playPause};
    private final RectF noticeArea = new RectF();
    private final RectF controlPanel = new RectF();
    private final RectF controlHandle = new RectF();
    private final Window[] slots = new Window[2];
    private final boolean[] splitChosen = new boolean[2];
    private final float[] appScroll = new float[3];
    private final float[] appPageWidth = new float[3];
    private final int[] appPages = new int[3];
    private int mode, active;
    private boolean split;
    private boolean controlsVisible;
    private boolean controlsTouch;
    private int scrollPane = -1;
    private float gestureDownX, gestureDownY, gestureStartScroll;
    private boolean draggingApps;
    private final int touchSlop;
    private String message = "";
    private final Runnable clear = () -> { message = ""; invalidate(); };
    private final Runnable hideControls = () -> {
        if (!controlsVisible) return;
        controlsVisible = false;
        invalidate();
    };
    private final Runnable clock = new Runnable() {
        @Override public void run() {
            invalidate();
            postDelayed(this, 60000 - System.currentTimeMillis() % 60000);
        }
    };
    private Hit pressed;
    private float unit;
    private record Hit(RectF area, String label, Runnable action) {}
    private int accessibilityFocusedId = AccessibilityNodeProvider.HOST_VIEW_ID;
    private final AccessibilityNodeProvider accessibility = new AccessibilityNodeProvider() {
        @Override public AccessibilityNodeInfo createAccessibilityNodeInfo(int virtualViewId) {
            if (virtualViewId == AccessibilityNodeProvider.HOST_VIEW_ID) {
                AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain(Dashboard.this);
                onInitializeAccessibilityNodeInfo(node);
                for (int index = 0; index < allHits().size(); index++) {
                    node.addChild(Dashboard.this, index + 1);
                }
                return node;
            }
            Hit hit = hitForId(virtualViewId);
            if (hit == null) return null;
            AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
            node.setPackageName(getContext().getPackageName());
            node.setClassName("android.widget.Button");
            node.setSource(Dashboard.this, virtualViewId);
            node.setParent(Dashboard.this);
            node.setText(hit.label());
            node.setContentDescription(hit.label());
            node.setBoundsInParent(toRect(hit.area()));
            node.setVisibleToUser(true);
            node.setEnabled(isEnabled());
            node.setFocusable(true);
            node.setClickable(true);
            node.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
            node.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS);
            node.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS);
            node.setAccessibilityFocused(accessibilityFocusedId == virtualViewId);
            return node;
        }

        @Override public boolean performAction(int virtualViewId, int action, android.os.Bundle arguments) {
            if (virtualViewId == AccessibilityNodeProvider.HOST_VIEW_ID) {
                return Dashboard.this.performAccessibilityAction(action, arguments);
            }
            Hit hit = hitForId(virtualViewId);
            if (hit == null) return false;
            if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                hit.action().run();
                sendVirtualAccessibilityEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED);
                return true;
            }
            if (action == AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) {
                accessibilityFocusedId = virtualViewId;
                sendVirtualAccessibilityEvent(virtualViewId,
                        AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED);
                return true;
            }
            if (action == AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS
                    && accessibilityFocusedId == virtualViewId) {
                accessibilityFocusedId = AccessibilityNodeProvider.HOST_VIEW_ID;
                sendVirtualAccessibilityEvent(virtualViewId,
                        AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
                return true;
            }
            return false;
        }
    };

    private void sendVirtualAccessibilityEvent(int virtualViewId, int eventType) {
        AccessibilityEvent event = AccessibilityEvent.obtain(eventType);
        event.setPackageName(getContext().getPackageName());
        event.setSource(this, virtualViewId);
        sendAccessibilityEventUnchecked(event);
    }

    public Dashboard(Context context) {
        this(context, Catalog.shared(context), null, null);
    }

    Dashboard(Context context, Catalog catalog, PanelConnection panels, IntConsumer media) {
        super(context);
        this.catalog = catalog;
        this.panels = panels;
        this.media = media;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setWillNotDraw(false);
        setBackgroundColor(BASE);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        setMotionEventSplittingEnabled(false);
        if (panels != null) {
            for (int slot = 0; slot < 2; slot++) {
                slots[slot] = new Window(context, slot);
                slots[slot].setVisibility(GONE);
                addView(slots[slot]);
            }
        }
    }

    private ArrayList<Hit> allHits() {
        ArrayList<Hit> result = new ArrayList<>(hits.size() + controlHits.size());
        result.addAll(hits);
        result.addAll(controlHits);
        return result;
    }

    private Hit hitForId(int virtualViewId) {
        if (virtualViewId <= AccessibilityNodeProvider.HOST_VIEW_ID) return null;
        ArrayList<Hit> all = allHits();
        int index = virtualViewId - 1;
        return index < all.size() ? all.get(index) : null;
    }

    private Rect toRect(RectF area) {
        return new Rect(Math.round(area.left), Math.round(area.top),
                Math.round(area.right), Math.round(area.bottom));
    }

    @Override public boolean performAccessibilityAction(int action, android.os.Bundle arguments) {
        if (action == AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) {
            requestFocus();
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED);
            return true;
        }
        if (action == AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS) {
            clearFocus();
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
            return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    private boolean moveAccessibilityFocus(int keyCode) {
        ArrayList<Hit> all = allHits();
        if (all.isEmpty()) return false;
        int currentIndex = accessibilityFocusedId > AccessibilityNodeProvider.HOST_VIEW_ID
                ? accessibilityFocusedId - 1 : -1;
        RectF origin = currentIndex >= 0 && currentIndex < all.size()
                ? all.get(currentIndex).area() : null;
        if (origin == null) {
            accessibilityFocusedId = 1;
            invalidate();
            sendVirtualAccessibilityEvent(accessibilityFocusedId,
                    AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED);
            return true;
        }
        float originX = origin.centerX();
        float originY = origin.centerY();
        Hit nearest = null;
        float nearestScore = Float.MAX_VALUE;
        for (int index = 0; index < all.size(); index++) {
            if (index == currentIndex) continue;
            RectF area = all.get(index).area();
            float deltaX = area.centerX() - originX;
            float deltaY = area.centerY() - originY;
            boolean direction = switch (keyCode) {
                case KeyEvent.KEYCODE_DPAD_LEFT -> deltaX < 0 && Math.abs(deltaX) >= Math.abs(deltaY) * .5f;
                case KeyEvent.KEYCODE_DPAD_RIGHT -> deltaX > 0 && Math.abs(deltaX) >= Math.abs(deltaY) * .5f;
                case KeyEvent.KEYCODE_DPAD_UP -> deltaY < 0 && Math.abs(deltaY) >= Math.abs(deltaX) * .5f;
                case KeyEvent.KEYCODE_DPAD_DOWN -> deltaY > 0 && Math.abs(deltaY) >= Math.abs(deltaX) * .5f;
                default -> false;
            };
            if (!direction) continue;
            float score = deltaX * deltaX + deltaY * deltaY;
            if (score < nearestScore) {
                nearestScore = score;
                nearest = all.get(index);
            }
        }
        if (nearest == null) return false;
        accessibilityFocusedId = all.indexOf(nearest) + 1;
        invalidate();
        sendVirtualAccessibilityEvent(accessibilityFocusedId,
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED);
        return true;
    }

    @Override public AccessibilityNodeProvider getAccessibilityNodeProvider() {
        return accessibility;
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName("android.widget.FrameLayout");
        info.setContentDescription("行屏车载桌面");
        info.setFocusable(true);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        clock.run();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(clock);
        removeCallbacks(clear);
        removeCallbacks(hideControls);
        super.onDetachedFromWindow();
    }

    private void revealControls() {
        if (panels == null) return;
        controlsVisible = true;
        removeCallbacks(hideControls);
        postDelayed(hideControls, 4200);
        invalidate();
    }

    private void hideControlsNow() {
        removeCallbacks(hideControls);
        controlsVisible = false;
        invalidate();
    }

    void notice(String text) {
        message = text;
        removeCallbacks(clear);
        postDelayed(clear, 3600);
        invalidate();
    }

    void home() {
        backgroundVisibleTasks();
        clearSplitChoice();
        mode = HOME;
        hideControlsNow();
        showMode();
    }

    private void openDrawer() { drawer(active); }

    void drawer(int target) {
        backgroundVisibleTasks();
        clearSplitChoice();
        active = target;
        appScroll[DRAWER_SCROLL] = 0;
        mode = APPS;
        hideControlsNow();
        showMode();
    }

    private void backgroundVisibleTasks() {
        if (panels == null) return;
        if (mode == PICKER) {
            for (int slot = 0; slot < 2; slot++) {
                if (splitChosen[slot]) panels.background(slot);
            }
            return;
        }
        if (mode != WORK) return;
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
        notice("请先在手机上启动内置副屏服务");
        if (panels != null) panels.connect();
        return false;
    }

    void shortcut(int slot) {
        Catalog.Entry entry = catalog.selected(slot);
        if (entry == null) { drawer(slot); return; }
        if (!available()) return;
        backgroundVisibleTasks();
        clearSplitChoice();
        active = slot;
        split = false;
        slots[slot].choose(entry.component(), null);
        mode = WORK;
        revealControls();
        showMode();
        attachVisible();
    }

    void scene() {
        if (!available()) return;
        backgroundVisibleTasks();
        clearSplitChoice();
        split = true;
        active = 0;
        appScroll[LEFT_SCROLL] = 0;
        appScroll[RIGHT_SCROLL] = 0;
        mode = PICKER;
        hideControlsNow();
        showMode();
    }

    private void chooseSplitApp(int slot, Catalog.Entry item) {
        if (!available()) return;
        int other = 1 - slot;
        if (splitChosen[other]) {
            Catalog.Entry selected = catalog.selected(other);
            if (selected != null && selected.pkg().equals(item.pkg())) {
                notice("请为左右屏选择不同应用");
                return;
            }
        }
        catalog.select(slot, item);
        slots[slot].choose(item.component(), null);
        splitChosen[slot] = true;
        active = slot;
        if (splitChosen[0] && splitChosen[1]) {
            mode = WORK;
            split = true;
            revealControls();
        } else {
            hideControlsNow();
        }
        showMode();
        attachVisible();
    }

    void move(String task) {
        if (!available()) return;
        if (mode == PICKER) {
            backgroundVisibleTasks();
            clearSplitChoice();
            split = false;
        }
        slots[active].choose(null, task);
        mode = WORK;
        revealControls();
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

    private void clearSplitChoice() {
        splitChosen[0] = false;
        splitChosen[1] = false;
    }

    private void showMode() {
        if (panels != null) {
            for (Window slot : slots) {
                boolean visible = mode == WORK && (split || slot.slot == active)
                        || mode == PICKER && splitChosen[slot.slot];
                if (!visible && slot.getVisibility() == VISIBLE) panels.detach(slot.slot);
                slot.setVisibility(visible ? VISIBLE : GONE);
            }
        }
        requestLayout();
        invalidate();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec);
        setMeasuredDimension(width, height);
        int middle = width * catalog.ratio() / 100;
        for (Window slot : slots) {
            if (slot == null || slot.getVisibility() == GONE) continue;
            int size = split ? (slot.slot == 0 ? middle - 2 : width - middle - 2) : width;
            slot.measure(MeasureSpec.makeMeasureSpec(Math.max(1, size), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        }
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        for (Window slot : slots) {
            if (slot == null || slot.getVisibility() == GONE) continue;
            int offset = slot.slot == 1 && split ? getWidth() - slot.getMeasuredWidth() : 0;
            slot.layout(offset, 0, offset + slot.getMeasuredWidth(), getHeight());
        }
    }

    private final class Window extends TextureView implements TextureView.SurfaceTextureListener {
        final int slot;
        String pendingApp, task;
        private long attachRequest;
        private Surface output;
        private final Runnable retry = () -> {
            if (isShown()) attach();
        };

        Window(Context context, int slot) {
            super(context);
            this.slot = slot;
            setSurfaceTextureListener(this);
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
            Surface surface = output;
            if (surface == null || !surface.isValid() || getWidth() < 120 || getHeight() < 120) return;
            final long request = ++attachRequest;
            final String app = pendingApp, pendingTask = task;
            boolean queued = panels.attach(slot, surface, getWidth(), getHeight(), catalog.dpi(),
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

        @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
            Surface previous = output;
            output = new Surface(texture);
            if (previous != null) previous.release();
            attach();
        }

        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
            attach();
        }

        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
            attachRequest++;
            removeCallbacks(retry);
            panels.detach(slot);
            Surface previous = output;
            output = null;
            if (previous != null) previous.release();
            return true;
        }

        @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) { }

        @Override public boolean onTouchEvent(MotionEvent event) {
            active = slot;
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) revealControls();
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

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        hits.clear();
        int width = getWidth(), height = getHeight();
        unit = Math.min(width / 72f, height / 45f);
        if (mode == HOME) drawHome(canvas, 0, width, height);
        if (mode == APPS) drawApps(canvas, width, height);
        if (mode == PICKER) drawSplitPicker(canvas, width, height);
    }

    private void glassSurface(Canvas canvas, RectF area, float radius) {
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new LinearGradient(area.left, area.top, area.right, area.bottom,
                Color.argb(168, 37, 52, 70), Color.argb(108, 13, 22, 34), Shader.TileMode.CLAMP));
        canvas.drawRoundRect(area, radius, radius, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1f, unit * .08f));
        paint.setColor(Color.argb(105, 255, 255, 255));
        canvas.drawRoundRect(area, radius, radius, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    private void glassButton(Canvas canvas, RectF area, String title, boolean selected, Runnable action) {
        paint.setShader(null);
        fill(canvas, area, unit * .85f, selected ? Color.argb(208, 135, 236, 210) : Color.argb(62, 255, 255, 255));
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1f, unit * .06f));
        paint.setColor(Color.argb(selected ? 180 : 82, 255, 255, 255));
        canvas.drawRoundRect(area, unit * .85f, unit * .85f, paint);
        label(canvas, title, area.centerX(), area.centerY(), unit * 1.55f, selected ? DARK : INK, area.width() * .9f);
        controlHits.add(new Hit(new RectF(area), title, action));
    }

    private void drawGlassControls(Canvas canvas) {
        controlHits.clear();
        if (panels == null || getWidth() <= 0 || getHeight() <= 0 || unit <= 0) return;
        if (!controlsVisible) {
            float handleWidth = unit * 1.8f, handleHeight = unit * 7f;
            controlHandle.set(unit * .35f, (getHeight() - handleHeight) / 2f,
                    unit * .35f + handleWidth, (getHeight() + handleHeight) / 2f);
            glassSurface(canvas, controlHandle, unit * .9f);
            paint.setColor(Color.argb(180, 135, 236, 210));
            canvas.drawRoundRect(controlHandle.left + unit * .55f, controlHandle.top + unit * 1.3f,
                    controlHandle.right - unit * .55f, controlHandle.bottom - unit * 1.3f,
                    unit * .35f, unit * .35f, paint);
            controlHits.add(new Hit(new RectF(controlHandle), "打开控制面板", this::revealControls));
            return;
        }
        float panelWidth = Math.max(unit * 8.8f, Geometry.rail(getWidth(), getHeight()) * .92f);
        panelWidth = Math.min(panelWidth, getWidth() - unit * 1.4f);
        float panelHeight = Math.min(getHeight() - unit * 2.4f, unit * 32f);
        if (panelWidth <= 0 || panelHeight <= 0) return;
        float left = unit * .7f, top = (getHeight() - panelHeight) / 2f;
        controlPanel.set(left, top, left + panelWidth, top + panelHeight);
        glassSurface(canvas, controlPanel, unit * 1.15f);
        float inset = unit * .8f, gap = unit * .55f;
        float buttonHeight = (controlPanel.height() - inset * 2 - gap * 4) / 5f;
        String layout = mode != WORK || !split ? "分屏" : catalog.ratio() == 60 ? "等分" : "全屏";
        String[] names = {"主页", "返回", "应用", layout, "播放"};
        for (int index = 0; index < names.length; index++) {
            float buttonTop = controlPanel.top + inset + index * (buttonHeight + gap);
            RectF area = new RectF(controlPanel.left + inset, buttonTop,
                    controlPanel.right - inset, buttonTop + buttonHeight);
            glassButton(canvas, area, names[index],
                    (index == 0 && mode == HOME) || (index == 2 && mode == APPS)
                            || (index == 3 && mode == PICKER), shortcuts[index]);
        }
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        drawGlassControls(canvas);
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
            hits.add(new Hit(area, captions[index], () -> { if (slot == 2) scene(); else shortcut(slot); }));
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

    private RectF drawerGridBounds(int width, int height) {
        float pad = unit * 1.6f;
        return new RectF(pad, unit * 7f, width - pad, height - unit * 3.6f);
    }

    private RectF splitGridBounds(int slot, int width, int height) {
        int middle = width * catalog.ratio() / 100;
        float left = slot == 0 ? unit * .7f : middle + unit * .7f;
        float right = slot == 0 ? middle - unit * .7f : width - unit * .7f;
        float pad = unit * 1.2f;
        return new RectF(left + pad, unit * 7.2f, right - pad, height - unit * 3.9f);
    }

    private int gridColumns(float width, boolean splitPane) {
        return Math.max(splitPane ? 3 : 4, Math.min(8, (int) (width / (unit * 9.5f))));
    }

    private void drawApps(Canvas canvas, int width, int height) {
        float pad = unit * 1.6f;
        label(canvas, "应用", width / 2f, unit * 2.7f, unit * 2.35f, INK, width - pad * 2);
        label(canvas, "左右滑动切换页面", width / 2f, unit * 5.0f, unit * 1.35f, MUTED, width - pad * 2);
        RectF grid = drawerGridBounds(width, height);
        if (grid.width() <= 0 || grid.height() < unit * 4f) return;
        drawAppGrid(canvas, grid, gridColumns(grid.width(), false), DRAWER_SCROLL, -1);
    }

    private void drawSplitPicker(Canvas canvas, int width, int height) {
        int middle = width * catalog.ratio() / 100;
        for (int slot = 0; slot < 2; slot++) {
            if (splitChosen[slot]) continue;
            float left = slot == 0 ? unit * .7f : middle + unit * .7f;
            float right = slot == 0 ? middle - unit * .7f : width - unit * .7f;
            RectF card = new RectF(left, unit * .7f, right, height - unit * .7f);
            if (card.width() <= 0 || card.height() <= 0) continue;
            glassSurface(canvas, card, unit * 1.25f);
            label(canvas, slot == 0 ? "左屏" : "右屏", card.centerX(), unit * 2.7f,
                    unit * 2.2f, INK, card.width() - unit * 2);
            label(canvas, "选择应用 · 左右滑动", card.centerX(), unit * 5.0f,
                    unit * 1.3f, MUTED, card.width() - unit * 2);
            RectF grid = splitGridBounds(slot, width, height);
            if (grid.width() <= 0 || grid.height() < unit * 4f) continue;
            drawAppGrid(canvas, grid, gridColumns(grid.width(), true),
                    slot == 0 ? LEFT_SCROLL : RIGHT_SCROLL, slot);
        }
    }

    private void drawAppGrid(Canvas canvas, RectF bounds, int columns, int scrollIndex, int pickSlot) {
        int capacity = columns * 2;
        int count = catalog.items.size();
        int pages = Math.max(1, (count + capacity - 1) / capacity);
        float step = bounds.width() + unit * 1.2f;
        appPageWidth[scrollIndex] = step;
        appPages[scrollIndex] = pages;
        float maxScroll = (pages - 1) * step;
        float offset = Math.max(0f, Math.min(maxScroll, appScroll[scrollIndex]));
        appScroll[scrollIndex] = offset;
        if (count == 0) {
            label(canvas, "未找到可启动的应用", bounds.centerX(), bounds.centerY(),
                    unit * 1.8f, MUTED, bounds.width());
            return;
        }
        canvas.save();
        canvas.clipRect(bounds);
        int first = Math.max(0, (int) Math.floor(offset / step));
        int last = Math.min(pages - 1, (int) Math.floor((offset + bounds.width()) / step));
        float cellWidth = bounds.width() / columns;
        float rowHeight = bounds.height() / 2f;
        for (int pageIndex = first; pageIndex <= last; pageIndex++) {
            float pageLeft = bounds.left + pageIndex * step - offset;
            for (int index = 0; index < capacity; index++) {
                int itemIndex = pageIndex * capacity + index;
                if (itemIndex >= count) break;
                Catalog.Entry item = catalog.items.get(itemIndex);
                int column = index % columns, line = index / columns;
                float left = pageLeft + column * cellWidth;
                float right = left + cellWidth;
                float top = bounds.top + line * rowHeight;
                if (right <= bounds.left || left >= bounds.right) continue;
                int center = Math.round(left + cellWidth / 2f);
                int middle = Math.round(top + rowHeight * .36f);
                int half = (int) Math.min(unit * 3f, Math.min(cellWidth * .28f, rowHeight * .26f));
                Drawable icon = item.icon();
                icon.setBounds(center - half, middle - half, center + half, middle + half);
                icon.draw(canvas);
                label(canvas, item.label(), center, top + rowHeight * .75f,
                        unit * 1.65f, INK, cellWidth - unit);
                float visibleLeft = Math.max(left, bounds.left);
                float visibleRight = Math.min(right, bounds.right);
                if (visibleRight - visibleLeft < unit) continue;
                final int slot = pickSlot;
                final Catalog.Entry choice = item;
                hits.add(new Hit(new RectF(visibleLeft, top, visibleRight, top + rowHeight), item.label(), () -> {
                    if (slot < 0) {
                        catalog.select(active, choice);
                        shortcut(active);
                    } else {
                        chooseSplitApp(slot, choice);
                    }
                }));
            }
        }
        canvas.restore();
        drawPageIndicator(canvas, bounds, Math.round(offset / step), pages);
    }

    private void drawPageIndicator(Canvas canvas, RectF bounds, int current, int pages) {
        if (pages <= 1) return;
        float gap = unit * 1.05f, radius = Math.max(2f, unit * .28f);
        float center = bounds.centerX();
        float start = center - (pages - 1) * gap / 2f;
        float middle = bounds.bottom + unit * 1.5f;
        paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
        for (int index = 0; index < pages; index++) {
            paint.setColor(index == Math.max(0, Math.min(pages - 1, current)) ? ACCENT : Color.argb(110, 173, 189, 207));
            canvas.drawCircle(start + index * gap, middle, index == current ? radius * 1.15f : radius, paint);
        }
    }

    private boolean isControlArea(float horizontal, float vertical) {
        if (panels == null) return false;
        return controlsVisible ? controlPanel.contains(horizontal, vertical)
                : controlHandle.contains(horizontal, vertical);
    }

    private int scrollPaneAt(float horizontal, float vertical) {
        if (mode == APPS) {
            return drawerGridBounds(getWidth(), getHeight()).contains(horizontal, vertical)
                    ? DRAWER_SCROLL : -1;
        }
        if (mode == PICKER) {
            for (int slot = 0; slot < 2; slot++) {
                if (splitChosen[slot]) continue;
                if (splitGridBounds(slot, getWidth(), getHeight()).contains(horizontal, vertical)) {
                    return LEFT_SCROLL + slot;
                }
            }
        }
        return -1;
    }

    private void settleAppScroll(int index) {
        if (index < 0) return;
        float step = appPageWidth[index];
        int pages = appPages[index];
        if (step <= 0 || pages <= 0) return;
        float current = appScroll[index];
        float delta = current - gestureStartScroll;
        int startPage = Math.round(gestureStartScroll / step);
        int page = Math.round(current / step);
        if (page == startPage && Math.abs(delta) > step * .18f) {
            page += delta > 0 ? 1 : -1;
        }
        float target = Math.max(0f, Math.min((pages - 1) * step, page * step));
        appScroll[index] = target;
        invalidate();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            controlsTouch = isControlArea(event.getX(), event.getY());
        }
        if (controlsTouch) {
            boolean handled = onTouchEvent(event);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) controlsTouch = false;
            return handled;
        }
        boolean handled = super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) controlsTouch = false;
        return handled;
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            back();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            Hit focused = hitForId(accessibilityFocusedId);
            if (focused != null) {
                focused.action().run();
                return true;
            }
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            return moveAccessibilityFocus(keyCode);
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        float horizontal = event.getX(), vertical = event.getY();
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            revealControls();
            pressed = null;
            for (Hit hit : hits) if (hit.area.contains(horizontal, vertical)) pressed = hit;
            for (Hit hit : controlHits) if (hit.area.contains(horizontal, vertical)) pressed = hit;
            scrollPane = controlsTouch ? -1 : scrollPaneAt(horizontal, vertical);
            gestureDownX = horizontal;
            gestureDownY = vertical;
            gestureStartScroll = scrollPane >= 0 ? appScroll[scrollPane] : 0f;
            draggingApps = false;
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (scrollPane >= 0) {
                float dx = horizontal - gestureDownX, dy = vertical - gestureDownY;
                if (!draggingApps && Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                    draggingApps = true;
                    pressed = null;
                }
                if (draggingApps) {
                    appScroll[scrollPane] = gestureStartScroll - dx;
                    invalidate();
                }
            }
        } else if (action == MotionEvent.ACTION_UP) {
            if (draggingApps) {
                settleAppScroll(scrollPane);
            } else if (pressed != null && pressed.area.contains(horizontal, vertical)) {
                pressed.action.run();
            }
            pressed = null;
            draggingApps = false;
            scrollPane = -1;
            performClick();
        } else if (action == MotionEvent.ACTION_CANCEL) {
            if (draggingApps) settleAppScroll(scrollPane);
            pressed = null;
            draggingApps = false;
            scrollPane = -1;
        }
        return true;
    }

    @Override public boolean performClick() { super.performClick(); return true; }
}
