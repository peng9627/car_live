package dev.carlive;

final class Geometry {
    static final class Fit {
        final int sourceWidth, sourceHeight, targetWidth, targetHeight;
        final float scale, offsetX, offsetY;

        Fit(int sourceWidth, int sourceHeight, int targetWidth, int targetHeight) {
            this.sourceWidth = sourceWidth;
            this.sourceHeight = sourceHeight;
            this.targetWidth = targetWidth;
            this.targetHeight = targetHeight;
            if (sourceWidth <= 0 || sourceHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
                scale = offsetX = offsetY = 0;
            } else {
                scale = Math.min((float) targetWidth / sourceWidth, (float) targetHeight / sourceHeight);
                offsetX = (targetWidth - sourceWidth * scale) / 2f;
                offsetY = (targetHeight - sourceHeight * scale) / 2f;
            }
        }

        boolean map(float horizontal, float vertical, float[] point) {
            if (point == null || point.length < 2 || scale <= 0
                    || !Float.isFinite(horizontal) || !Float.isFinite(vertical)) return false;
            float mappedX = (horizontal - offsetX) / scale;
            float mappedY = (vertical - offsetY) / scale;
            if (mappedX < 0 || mappedY < 0 || mappedX >= sourceWidth || mappedY >= sourceHeight) return false;
            point[0] = mappedX;
            point[1] = mappedY;
            return true;
        }
    }

    static final class Cover {
        final int sourceWidth, sourceHeight, targetWidth, targetHeight;
        final float scale, offsetX, offsetY;

        Cover(int sourceWidth, int sourceHeight, int targetWidth, int targetHeight) {
            this.sourceWidth = sourceWidth;
            this.sourceHeight = sourceHeight;
            this.targetWidth = targetWidth;
            this.targetHeight = targetHeight;
            if (sourceWidth <= 0 || sourceHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
                scale = offsetX = offsetY = 0;
            } else {
                scale = Math.max((float) targetWidth / sourceWidth, (float) targetHeight / sourceHeight);
                offsetX = (targetWidth - sourceWidth * scale) / 2f;
                offsetY = (targetHeight - sourceHeight * scale) / 2f;
            }
        }

        boolean map(float horizontal, float vertical, float[] point) {
            if (point == null || point.length < 2 || scale <= 0
                    || !Float.isFinite(horizontal) || !Float.isFinite(vertical)
                    || horizontal < 0 || vertical < 0
                    || horizontal >= targetWidth || vertical >= targetHeight) return false;
            float mappedX = (horizontal - offsetX) / scale;
            float mappedY = (vertical - offsetY) / scale;
            point[0] = Math.max(0f, Math.min(sourceWidth - 0.001f, mappedX));
            point[1] = Math.max(0f, Math.min(sourceHeight - 0.001f, mappedY));
            return true;
        }
    }

    static int rail(int width, int height) {
        return Math.min(width / 6, Math.max(height / 6, width / 13));
    }

    static int split(int width, int ratio) {
        // 控制栏悬浮于桌面，分屏和应用选择器都使用整幅画面。
        return width * ratio / 100;
    }

    /** 保留已选页码，拖动中的像素偏移只对当前布局有效。 */
    static final class Pager {
        private int page, pages;
        private float step, offset;

        boolean layout(float width, int count) {
            if (step == width && pages == count) return false;
            step = width;
            pages = count;
            page = Math.min(page, pages - 1);
            cancel();
            return true;
        }

        void reset() {
            page = 0;
            cancel();
        }

        float offset() { return offset; }
        void cancel() { offset = page * step; }

        void drag(float dx) {
            offset = Math.max(0f, Math.min((pages - 1) * step, page * step - dx));
        }

        void settle() {
            if (step <= 0) return;
            float delta = offset - page * step;
            int next = Math.round(offset / step);
            if (next == page && Math.abs(delta) > step * .18f) next += delta > 0 ? 1 : -1;
            page = Math.max(0, Math.min(pages - 1, next));
            cancel();
        }
    }

    static float scaled(float value, int max, boolean normalized) {
        if (value < 0 || max <= 0) return -1;
        return Math.min(max - 1, normalized ? value * (max - 1) / 10000f : value);
    }

    static float[] mirror(float horizontal, float vertical, int width, int height, int phoneWidth, int phoneHeight) {
        return mirrorFill(horizontal, vertical, width, height, phoneWidth, phoneHeight);
    }

    static float[] mirrorFill(float horizontal, float vertical, int width, int height, int phoneWidth, int phoneHeight) {
        float[] point = new float[2];
        return new Cover(phoneWidth, phoneHeight, width, height).map(horizontal, vertical, point) ? point : null;
    }

    static Fit fit(int sourceWidth, int sourceHeight, int width, int height) {
        return new Fit(sourceWidth, sourceHeight, width, height);
    }

    static Cover cover(int sourceWidth, int sourceHeight, int width, int height) {
        return new Cover(sourceWidth, sourceHeight, width, height);
    }

    static int[] captureSize(int width, int height, int maxLongEdge) {
        if (width <= 0 || height <= 0 || maxLongEdge <= 0) return new int[]{0, 0};
        int longEdge = Math.max(width, height);
        double scale = Math.min(1.0, (double) maxLongEdge / longEdge);
        return new int[]{even(Math.round((float) (width * scale))),
                even(Math.round((float) (height * scale)))};
    }

    private static int even(int value) {
        return Math.max(2, value & ~1);
    }
}
