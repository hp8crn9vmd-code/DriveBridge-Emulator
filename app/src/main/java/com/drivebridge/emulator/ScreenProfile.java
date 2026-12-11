package com.drivebridge.emulator;

final class ScreenProfile {
    static final int MIN = 240;
    static final int MAX = 4096;
    static final long PIXELS = 4096L * 2160;
    static final int[][] PRESETS = {
            {0, 0}, {800, 480}, {1024, 768}, {1280, 720}, {1920, 1080},
            {1920, 720}, {2240, 976}, {2560, 720}, {1080, 1080}, {720, 1280},
            {1080, 1920}, {2560, 1440}, {3840, 2160}
    };
    static final int CUSTOM = PRESETS.length;

    record Size(int width, int height) {}

    static Size select(int profile, int customWidth, int customHeight, int width, int height, int rotation) {
        if (profile == CUSTOM) return validate(customWidth, customHeight);
        if (profile > 0 && profile < PRESETS.length) return new Size(PRESETS[profile][0], PRESETS[profile][1]);
        if (width <= 0 || height <= 0) return new Size(1280, 720);
        if (rotation % 180 != 0) return normalize(height, width);
        return normalize(width, height);
    }

    static Size validate(int width, int height) {
        if (width < MIN || height < MIN || width > MAX || height > MAX ||
                (width & 1) != 0 || (height & 1) != 0 || (long) width * height > PIXELS) {
            throw new IllegalArgumentException("Even dimensions from 240–4096 and at most 8.8 million pixels");
        }
        return new Size(width, height);
    }

    private static Size normalize(int width, int height) {
        int small = Math.min(width, height), large = Math.max(width, height);
        double limit = Math.min((double) MAX / large, Math.sqrt(PIXELS / ((double) width * height)));
        double scale = Math.min(limit, Math.max(1, (double) MIN / small));
        int w = Math.max(MIN, ((int) (width * scale)) & ~1);
        int h = Math.max(MIN, ((int) (height * scale)) & ~1);
        return validate(w, h);
    }

    static Size layout(int videoWidth, int videoHeight, int areaWidth, int areaHeight, int rotation, boolean fill) {
        boolean quarterTurn = rotation % 180 != 0;
        if (videoWidth <= 0 || videoHeight <= 0 || areaWidth <= 0 || areaHeight <= 0) return new Size(0, 0);
        float horizontal = (quarterTurn ? areaHeight : areaWidth) / (float) videoWidth;
        float vertical = (quarterTurn ? areaWidth : areaHeight) / (float) videoHeight;
        float scale = fill ? Math.max(horizontal, vertical) : Math.min(horizontal, vertical);
        return new Size(Math.max(1, Math.round(videoWidth * scale)), Math.max(1, Math.round(videoHeight * scale)));
    }

    static int coordinate(float value, int view, int stream) {
        return Math.max(0, Math.min(stream - 1, (int) (value * stream / Math.max(1, view))));
    }
}
