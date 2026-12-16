package com.guangxu.studio.release.provider;

import com.guangxu.studio.release.core.ReleaseJobs.Rect;
import java.awt.Color;
import java.awt.AlphaComposite;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

public final class RegionImageTools {
    static final int MAX_SOURCE_BYTES = 72 * 1024 * 1024;
    private static final int MAX_SOURCE_EDGE = 4096;
    private static final int MAX_SOURCE_PIXELS = MAX_SOURCE_EDGE * MAX_SOURCE_EDGE;
    private static final int MAX_NATIVE_OUTPUT_PIXELS = 2048 * 2048;
    // A lossless square at this size fits the inline image budget after Base64 encoding.
    private static final int MAX_REFERENCE_EDGE = 1024;
    private static final int MAX_REFERENCE_ASPECT = 10;
    private static final long PNG_SIGNATURE = 0x89504e470d0a1a0aL;
    private static final int EXIF_CHUNK = 0x65584966;

    private RegionImageTools() {}

    public static void validateInput(Path source, Rect rect) throws IOException {
        validateInput(readSource(source), rect);
    }

    public static void validateInput(byte[] source, Rect rect) throws IOException {
        inspect(source, rect, false);
    }

    static byte[] readSource(Path source) throws IOException {
        var attributes = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.size() < 8 || attributes.size() > MAX_SOURCE_BYTES) {
            throw new IOException("Invalid image edit source");
        }
        try (var input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
            return input.readNBytes(MAX_SOURCE_BYTES + 1);
        }
    }

    static BufferedImage readForDelivery(Path source) throws IOException {
        byte[] bytes = readSource(source);
        if (bytes.length < 8 || bytes.length > MAX_SOURCE_BYTES) throw new IOException("Invalid image delivery source");
        return read(bytes, (width, height) -> {}, true, orientation(bytes), false);
    }

    record Reference(Rect region, String image) {
        @Override public String toString() { return "RegionReference[redacted]"; }
    }

    record Patch(Rect region, String image, String ratio) {
        @Override public String toString() { return "RegionPatch[redacted]"; }
    }

    static Patch preparePatch(byte[] source, Rect rect, List<String> nativeRatios) throws IOException {
        BufferedImage original = readOriginal(source, rect);
        final String ratio;
        try {
            ratio = AspectRatioPolicy.nearestNativeRatio(rect.width() + ":" + rect.height(), nativeRatios);
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid image patch proportions", invalid);
        }
        ImageOutputSize size = ratio == null ? null : ImageOutputSize.nativeSize(ratio, 1);
        if (size == null) throw new IOException("Unsupported image patch proportions");
        int divisor = commonDivisor(size.width(), size.height());
        int unitWidth = size.width() / divisor;
        int unitHeight = size.height() / divisor;
        int factor = MAX_REFERENCE_EDGE / Math.max(unitWidth, unitHeight);
        if (factor < 1) throw new IOException("Image patch proportions exceed the reference limit");
        int frameWidth = unitWidth * factor;
        int frameHeight = unitHeight * factor;
        double scale = Math.min((double) frameWidth / rect.width(), (double) frameHeight / rect.height());
        int width = Math.max(1, Math.min(frameWidth, (int) Math.round(rect.width() * scale)));
        int height = Math.max(1, Math.min(frameHeight, (int) Math.round(rect.height() * scale)));
        int left = (frameWidth - width) / 2;
        int top = (frameHeight - height) / 2;
        var frame = new BufferedImage(frameWidth, frameHeight, BufferedImage.TYPE_INT_ARGB);
        var graphics = frame.createGraphics();
        try {
            graphics.setComposite(AlphaComposite.Src);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(original.getSubimage(rect.x(), rect.y(), rect.width(), rect.height()),
                    left, top, width, height, null);
        } finally {
            graphics.dispose();
        }
        var region = new Rect(left, top, width, height, frameWidth, frameHeight);
        return new Patch(region, "data:image/png;base64," + Base64.getEncoder().encodeToString(pngBytes(frame)), ratio);
    }

    static void composePatch(byte[] source, Rect rect, Path generated, Path target, Patch patch) throws IOException {
        BufferedImage original = readOriginal(source, rect);
        if (patch == null || patch.region() == null) throw new IOException("Missing image patch mapping");
        Rect region = patch.region();
        if (region.imageWidth() == null || region.imageHeight() == null || region.x() == null || region.y() == null
                || region.width() == null || region.height() == null || region.imageWidth() < 1 || region.imageHeight() < 1
                || region.x() < 0 || region.y() < 0 || region.width() < 1 || region.height() < 1
                || region.x() + (long) region.width() > region.imageWidth()
                || region.y() + (long) region.height() > region.imageHeight()) {
            throw new IOException("Invalid image patch mapping");
        }
        BufferedImage result = readForDelivery(generated);
        double expected = (double) region.imageWidth() / region.imageHeight();
        double actual = (double) result.getWidth() / result.getHeight();
        if (Math.abs(actual / expected - 1) > .02) throw new IOException("Generated image patch proportions differ");
        int left = (int) Math.round((double) region.x() * result.getWidth() / region.imageWidth());
        int top = (int) Math.round((double) region.y() * result.getHeight() / region.imageHeight());
        int right = (int) Math.round((double) (region.x() + region.width()) * result.getWidth() / region.imageWidth());
        int bottom = (int) Math.round((double) (region.y() + region.height()) * result.getHeight() / region.imageHeight());
        if (left < 0 || top < 0 || right > result.getWidth() || bottom > result.getHeight() || right <= left || bottom <= top) {
            throw new IOException("Generated image patch is too small for its selected area");
        }
        var selected = new BufferedImage(rect.width(), rect.height(), BufferedImage.TYPE_INT_ARGB);
        var graphics = selected.createGraphics();
        try {
            graphics.setComposite(AlphaComposite.Src);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(result.getSubimage(left, top, right - left, bottom - top),
                    0, 0, rect.width(), rect.height(), null);
        } finally {
            graphics.dispose();
        }
        // Copy decoded pixel values explicitly to preserve alpha and every pixel outside the selection.
        var output = new BufferedImage(original.getWidth(), original.getHeight(),
                original.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        int[] row = new int[original.getWidth()];
        for (int y = 0; y < original.getHeight(); y++) {
            original.getRGB(0, y, original.getWidth(), 1, row, 0, original.getWidth());
            output.setRGB(0, y, original.getWidth(), 1, row, 0, original.getWidth());
        }
        row = new int[rect.width()];
        for (int y = 0; y < rect.height(); y++) {
            selected.getRGB(0, y, rect.width(), 1, row, 0, rect.width());
            output.setRGB(rect.x(), rect.y() + y, rect.width(), 1, row, 0, rect.width());
        }
        if (!ImageIO.write(output, "PNG", target.toFile())) throw new IOException("PNG encoder unavailable");
    }

    private static BufferedImage readOriginal(byte[] source, Rect rect) throws IOException {
        validateInput(source, rect);
        return read(source, (width, height) -> {}, true, orientation(source), false);
    }

    static Reference prepareReference(byte[] source, Rect rect) throws IOException {
        BufferedImage image = inspect(source, rect, true);
        int sourceWidth = rect.imageWidth();
        int sourceHeight = rect.imageHeight();
        int longestSide = Math.max(sourceWidth, sourceHeight);
        double scale = Math.min(1, (double) MAX_REFERENCE_EDGE / longestSide);
        int width = Math.max(1, (int) Math.round(sourceWidth * scale));
        int height = Math.max(1, (int) Math.round(sourceHeight * scale));
        int frameWidth = Math.max(width, Math.ceilDiv(height, MAX_REFERENCE_ASPECT));
        int frameHeight = Math.max(height, Math.ceilDiv(width, MAX_REFERENCE_ASPECT));
        if (frameWidth != sourceWidth || frameHeight != sourceHeight || width != sourceWidth || height != sourceHeight) {
            int offsetX = (frameWidth - width) / 2;
            int offsetY = (frameHeight - height) / 2;
            var normalized = new BufferedImage(frameWidth, frameHeight, BufferedImage.TYPE_INT_ARGB);
            var graphics = normalized.createGraphics();
            try {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                graphics.drawImage(image, offsetX, offsetY, width, height, null);
            } finally {
                graphics.dispose();
            }
            int left = rect.x() * width / sourceWidth;
            int top = rect.y() * height / sourceHeight;
            int right = ((rect.x() + rect.width()) * width + sourceWidth - 1) / sourceWidth;
            int bottom = ((rect.y() + rect.height()) * height + sourceHeight - 1) / sourceHeight;
            rect = new Rect(left + offsetX, top + offsetY, right - left, bottom - top, frameWidth, frameHeight);
            image = normalized;
        }
        return new Reference(rect, "data:image/png;base64," + Base64.getEncoder().encodeToString(pngBytes(image)));
    }

    static void enlargeForDelivery(Path source, Path target, String ratio) throws IOException {
        normalizeForDelivery(source, target, ratio, "4K", true);
    }

    static boolean normalizeForDelivery(Path source, Path target, String ratio, String quality) throws IOException {
        return normalizeForDelivery(source, target, ratio, quality, false);
    }

    private static boolean normalizeForDelivery(Path source, Path target, String ratio, String quality,
                                                boolean legacyCrop) throws IOException {
        ImageOutputSize size = switch (quality) {
            case "1K" -> ImageOutputSize.nativeSize(ratio, 1);
            case "2K" -> ImageOutputSize.nativeSize(ratio, 2);
            case "4K" -> ImageOutputSize.fourK(ratio);
            default -> null;
        };
        if (size == null) throw new IOException("Unknown image aspect ratio");
        byte[] bytes = readSource(source);
        int rotation = orientation(bytes);
        BufferedImage image = read(bytes, (width, height) -> {
            if (legacyCrop && (long) width * height > MAX_NATIVE_OUTPUT_PIXELS) throw new IOException("Image exceeds the native pixel limit");
        }, true, rotation, false);
        boolean matches = (long) image.getWidth() * size.height() == (long) image.getHeight() * size.width();
        if (matches && !"4K".equals(quality)) return false;

        double horizontalScale = (double) size.width() / image.getWidth();
        double verticalScale = (double) size.height() / image.getHeight();
        double scale = legacyCrop ? Math.max(horizontalScale, verticalScale) : Math.min(horizontalScale, verticalScale);
        var transform = new AffineTransform();
        transform.translate((size.width() - image.getWidth() * scale) / 2, (size.height() - image.getHeight() * scale) / 2);
        transform.scale(scale, scale);
        boolean alpha = legacyCrop || image.getColorModel().hasAlpha();
        var output = new BufferedImage(size.width(), size.height(), alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        var graphics = output.createGraphics();
        try {
            if (!alpha) {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, size.width(), size.height());
            }
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(image, transform, null);
        } finally {
            graphics.dispose();
        }
        if (!ImageIO.write(output, "PNG", target.toFile())) throw new IOException("PNG encoder unavailable");
        return true;
    }

    static String displayAspect(byte[] bytes) throws IOException {
        if (bytes.length < 8 || bytes.length > MAX_SOURCE_BYTES) throw new IOException("Invalid image dimensions");
        int rotation = orientation(bytes);
        int[] size = new int[2];
        read(bytes, (width, height) -> {
            size[0] = rotation >= 5 ? height : width;
            size[1] = rotation >= 5 ? width : height;
        }, false, rotation, false);
        int common = commonDivisor(size[0], size[1]);
        return (size[0] / common) + ":" + (size[1] / common);
    }

    private static int commonDivisor(int a, int b) {
        while (b != 0) {
            int remainder = a % b;
            a = b;
            b = remainder;
        }
        return a;
    }

    public static byte[] videoFirstFrameFromStoredImage(Path source) throws IOException {
        byte[] bytes = readSource(source);
        BufferedImage image = read(bytes, (width, height) -> {}, true, orientation(bytes), true);
        double scale = Math.min(1, (double) MAX_REFERENCE_EDGE / Math.max(image.getWidth(), image.getHeight()));
        int width = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(image.getHeight() * scale));
        var normalized = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = normalized.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(image, 0, 0, width, height, Color.WHITE, null);
        } finally {
            graphics.dispose();
        }
        return pngBytes(normalized);
    }

    private static BufferedImage inspect(byte[] bytes, Rect rect, boolean decode) throws IOException {
        if (bytes == null || bytes.length < 8 || bytes.length > MAX_SOURCE_BYTES || rect == null) {
            throw new IOException("Invalid image edit source");
        }
        int orientation = orientation(bytes);
        return read(bytes, (width, height) -> {
            int orientedWidth = orientation >= 5 ? height : width;
            int orientedHeight = orientation >= 5 ? width : height;
            if (rect.x() == null || rect.y() == null || rect.width() == null || rect.height() == null
                    || rect.imageWidth() == null || rect.imageHeight() == null
                    || rect.imageWidth() != orientedWidth || rect.imageHeight() != orientedHeight
                    || rect.x() < 0 || rect.y() < 0 || rect.width() <= 0 || rect.height() <= 0
                    || rect.x() + (long) rect.width() > orientedWidth || rect.y() + (long) rect.height() > orientedHeight) {
                throw new IOException("Invalid image edit region");
            }
        }, decode, orientation, true);
    }

    @FunctionalInterface
    private interface Dimensions {
        void check(int width, int height) throws IOException;
    }

    private static BufferedImage read(byte[] bytes, Dimensions check, boolean decode, int orientation,
                                      boolean reference) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("Invalid image file");
            var reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (!"PNG".equalsIgnoreCase(format) && !"JPEG".equalsIgnoreCase(format)) {
                    throw new IOException("Expected PNG or JPEG image");
                }
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > MAX_SOURCE_EDGE || height > MAX_SOURCE_EDGE
                        || (long) width * height > MAX_SOURCE_PIXELS) {
                    throw new IOException("Image dimensions exceed the edit limit");
                }
                check.check(width, height);
                if (!decode) return null;
                var warned = new AtomicBoolean();
                reader.addIIOReadWarningListener((source, warning) -> warned.set(true));
                var parameters = reader.getDefaultReadParam();
                if (reference && (long) width * height > MAX_NATIVE_OUTPUT_PIXELS) {
                    int step = Math.max(width, height) / MAX_REFERENCE_EDGE;
                    parameters.setSourceSubsampling(step, step, 0, 0);
                }
                BufferedImage image = reader.read(0, parameters);
                if (image == null || warned.get()) throw new IOException("Invalid image data");
                return oriented(image, orientation);
            } finally {
                reader.dispose();
            }
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid image file");
        }
    }

    private static BufferedImage oriented(BufferedImage image, int orientation) {
        if (orientation == 1) return image;
        int width = image.getWidth();
        int height = image.getHeight();
        var oriented = new BufferedImage(orientation >= 5 ? height : width, orientation >= 5 ? width : height,
                image.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            image.getRGB(0, y, width, 1, row, 0, width);
            for (int x = 0; x < width; x++) {
                switch (orientation) {
                    case 2 -> oriented.setRGB(width - 1 - x, y, row[x]);
                    case 3 -> oriented.setRGB(width - 1 - x, height - 1 - y, row[x]);
                    case 4 -> oriented.setRGB(x, height - 1 - y, row[x]);
                    case 5 -> oriented.setRGB(y, x, row[x]);
                    case 6 -> oriented.setRGB(height - 1 - y, x, row[x]);
                    case 7 -> oriented.setRGB(height - 1 - y, width - 1 - x, row[x]);
                    case 8 -> oriented.setRGB(y, width - 1 - x, row[x]);
                    default -> throw new IllegalStateException("Invalid EXIF orientation");
                }
            }
        }
        return oriented;
    }

    private static int orientation(byte[] bytes) {
        ByteBuffer input = ByteBuffer.wrap(bytes);
        if (input.getLong(0) == PNG_SIGNATURE) {
            for (int pos = 8; pos + 12L <= bytes.length;) {
                int length = input.getInt(pos);
                int type = input.getInt(pos + 4);
                if (length < 0 || pos + 12L + length > bytes.length) break;
                if (type == EXIF_CHUNK) return tiffOrientation(input.slice(pos + 8, length));
                pos += 12 + length;
            }
        } else if (input.getShort(0) == (short) 0xffd8) {
            for (int pos = 2; pos + 4 <= bytes.length && bytes[pos] == (byte) 0xff;) {
                int marker = bytes[pos + 1] & 255;
                if (marker == 0xff) { pos++; continue; }
                if (marker == 0xda || marker == 0xd9) break;
                int length = Short.toUnsignedInt(input.getShort(pos + 2));
                if (length < 2 || pos + 2L + length > bytes.length) break;
                if (marker == 0xe1 && length >= 16 && input.getInt(pos + 4) == 0x45786966 && input.getShort(pos + 8) == 0) {
                    return tiffOrientation(input.slice(pos + 10, length - 8));
                }
                pos += length + 2;
            }
        }
        return 1;
    }

    private static int tiffOrientation(ByteBuffer exif) {
        if (exif.remaining() < 8) return 1;
        int order = exif.getShort(0);
        if (order == 0x4949) exif.order(ByteOrder.LITTLE_ENDIAN);
        else if (order != 0x4d4d) return 1;
        if (exif.getShort(2) != 42) return 1;
        int offset = exif.getInt(4);
        if (offset < 8 || offset + 2L > exif.limit()) return 1;
        int count = Short.toUnsignedInt(exif.getShort(offset));
        int entry = offset + 2;
        for (int i = 0; i < count && entry + 12L <= exif.limit(); i++, entry += 12) {
            if (exif.getShort(entry) == 0x0112 && exif.getShort(entry + 2) == 3 && exif.getInt(entry + 4) == 1) {
                int rotation = Short.toUnsignedInt(exif.getShort(entry + 8));
                return rotation >= 1 && rotation <= 8 ? rotation : 1;
            }
        }
        return 1;
    }

    private static byte[] pngBytes(BufferedImage image) throws IOException {
        var output = new ByteArrayOutputStream();
        try (var cache = new MemoryCacheImageOutputStream(output)) {
            if (!ImageIO.write(image, "PNG", cache)) throw new IOException("PNG encoder unavailable");
            cache.flush();
        }
        return output.toByteArray();
    }
}
