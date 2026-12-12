package com.phonebridge.android;

/** Pure aspect-fit coordinate transform shared by cover touch forwarding and unit tests. */
final class CoverTouchGeometry {
    private CoverTouchGeometry() { }

    static float[] mapToSource(float x, float y, int hostWidth, int hostHeight,
            int sourceWidth, int sourceHeight) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || hostWidth <= 0 || hostHeight <= 0
                || sourceWidth <= 0 || sourceHeight <= 0) return null;
        float scale = Math.min(hostWidth / (float) sourceWidth, hostHeight / (float) sourceHeight);
        if (!Float.isFinite(scale) || scale <= 0f) return null;
        float left = (hostWidth - sourceWidth * scale) / 2f;
        float top = (hostHeight - sourceHeight * scale) / 2f;
        float right = left + sourceWidth * scale;
        float bottom = top + sourceHeight * scale;
        if (x < left || x >= right || y < top || y >= bottom) return null;
        return new float[] {
                Math.max(0f, Math.min(sourceWidth - 1f, (x - left) / scale)),
                Math.max(0f, Math.min(sourceHeight - 1f, (y - top) / scale))
        };
    }

    /** Clamps a swipe endpoint that leaves the fitted image, without making side bars tappable. */
    static float[] clampToSource(float x, float y, int hostWidth, int hostHeight,
            int sourceWidth, int sourceHeight) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || hostWidth <= 0 || hostHeight <= 0
                || sourceWidth <= 0 || sourceHeight <= 0) return null;
        float scale = Math.min(hostWidth / (float) sourceWidth, hostHeight / (float) sourceHeight);
        if (!Float.isFinite(scale) || scale <= 0f) return null;
        float left = (hostWidth - sourceWidth * scale) / 2f;
        float top = (hostHeight - sourceHeight * scale) / 2f;
        float right = left + sourceWidth * scale;
        float bottom = top + sourceHeight * scale;
        float clampedX = Math.max(left, Math.min(right - 0.5f, x));
        float clampedY = Math.max(top, Math.min(bottom - 0.5f, y));
        return mapToSource(clampedX, clampedY, hostWidth, hostHeight, sourceWidth, sourceHeight);
    }
}
