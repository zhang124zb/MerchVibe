package com.guangxu.studio.release.provider;

import java.util.Map;

import static java.util.Map.entry;

record ImageOutputSize(int width, int height) {
    private static final Map<String, ImageOutputSize> BASE = Map.ofEntries(
        entry("1:1", new ImageOutputSize(1024, 1024)),
        entry("3:2", new ImageOutputSize(1248, 832)),
        entry("2:3", new ImageOutputSize(832, 1248)),
        entry("4:3", new ImageOutputSize(1152, 864)),
        entry("3:4", new ImageOutputSize(864, 1152)),
        entry("5:4", new ImageOutputSize(1120, 896)),
        entry("4:5", new ImageOutputSize(896, 1120)),
        entry("16:9", new ImageOutputSize(1280, 720)),
        entry("9:16", new ImageOutputSize(720, 1280)),
        entry("21:9", new ImageOutputSize(1512, 648)),
        entry("9:21", new ImageOutputSize(648, 1512))
    );

    static ImageOutputSize nativeSize(String ratio, int factor) {
        var size = BASE.get(ratio);
        return size == null ? null : new ImageOutputSize(size.width() * factor, size.height() * factor);
    }

    static ImageOutputSize fourK(String ratio) {
        var size = BASE.get(ratio);
        if (size == null) return null;
        int width = size.width();
        int height = size.height();
        // Reduce to whole-number aspect units before scaling the longest edge to at most 4096.
        int a = width;
        int b = height;
        while (b != 0) {
            int remainder = a % b;
            a = b;
            b = remainder;
        }
        int factor = 4096 / Math.max(width / a, height / a);
        return new ImageOutputSize(width / a * factor, height / a * factor);
    }

    String format(String separator) {
        return width + separator + height;
    }
}
