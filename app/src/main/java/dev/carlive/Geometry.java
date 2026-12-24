package dev.carlive;

final class Geometry {
    static int rail(int width, int height) {
        return Math.min(width / 6, Math.max(height / 6, width / 13));
    }

    static int split(int width, int height, int ratio) {
        int start = rail(width, height);
        return start + (width - start) * ratio / 100;
    }

    static float scaled(float value, int max, boolean normalized) {
        if (value < 0) return -1;
        return Math.min(max - 1, normalized ? value * (max - 1) / 10000f : value);
    }

    static float[] mirror(float horizontal, float vertical, int width, int height, int phoneWidth, int phoneHeight) {
        float scale = Math.min((float) width / phoneWidth, (float) height / phoneHeight);
        float mappedX = (horizontal - (width - phoneWidth * scale) / 2) / scale;
        float mappedY = (vertical - (height - phoneHeight * scale) / 2) / scale;
        if (mappedX < 0 || mappedY < 0 || mappedX >= phoneWidth || mappedY >= phoneHeight) return null;
        return new float[]{mappedX, mappedY};
    }
}
