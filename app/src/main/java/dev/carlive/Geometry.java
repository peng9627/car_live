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

    static int rail(int width, int height) {
        return Math.min(width / 6, Math.max(height / 6, width / 13));
    }

    static int split(int width, int height, int ratio) {
        int start = rail(width, height);
        return start + (width - start) * ratio / 100;
    }

    static float scaled(float value, int max, boolean normalized) {
        if (value < 0 || max <= 0) return -1;
        return Math.min(max - 1, normalized ? value * (max - 1) / 10000f : value);
    }

    static float[] mirror(float horizontal, float vertical, int width, int height, int phoneWidth, int phoneHeight) {
        float[] point = new float[2];
        return new Fit(phoneWidth, phoneHeight, width, height).map(horizontal, vertical, point) ? point : null;
    }

    static Fit fit(int sourceWidth, int sourceHeight, int width, int height) {
        return new Fit(sourceWidth, sourceHeight, width, height);
    }
}
