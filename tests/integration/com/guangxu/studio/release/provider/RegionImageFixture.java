package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.release.core.ReleaseJobs.Rect;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;

/** Verifies source orientation and region mapping without sending any provider requests. */
public final class RegionImageFixture {
    private static final String DATA_URL = "data:image/png;base64,";

    public static void main(String[] args) throws Exception {
        checkFullReference();
        checkWideReference();
        checkOrientationAndBounds();
        checkCroppedPatchReference();
        checkPatchBoundaries();
        checkLargePatchSources();
        checkOrientedPatchSource();
        checkRejectedPatchOutputs();
        System.out.println("Image region reference, patch coordinates, exact selected-area composition, EXIF and input bounds passed");
    }

    private static void checkCroppedPatchReference() throws Exception {
        var source = new BufferedImage(2048, 2048, BufferedImage.TYPE_INT_RGB);
        var graphics = source.createGraphics();
        var rect = new Rect(1617, 777, 71, 303, 2048, 2048);
        try {
            graphics.setColor(Color.BLUE);
            graphics.fillRect(0, 0, source.getWidth(), source.getHeight());
            graphics.setColor(Color.ORANGE);
            graphics.fillRect(rect.x(), rect.y(), rect.width(), rect.height());
        } finally {
            graphics.dispose();
        }
        var patch = RegionImageTools.preparePatch(encode(source, "PNG"), rect, List.of("1:1", "9:16"));
        var reference = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(patch.image().substring(DATA_URL.length()))));
        Rect region = patch.region();
        for (int y = 0; y < reference.getHeight(); y++) {
            for (int x = 0; x < reference.getWidth(); x++) {
                boolean inside = x >= region.x() && x < region.x() + region.width()
                        && y >= region.y() && y < region.y() + region.height();
                require(reference.getRGB(x, y) == (inside ? Color.ORANGE.getRGB() : 0),
                        "patch reference contains only selected pixels and ratio padding");
            }
        }
    }

    private static void checkPatchBoundaries() throws Exception {
        var source = patterned(121, 87);
        byte[] bytes = encode(source, "PNG");
        for (Rect rect : List.of(
                new Rect(0, 0, 31, 19, 121, 87),
                new Rect(89, 0, 32, 23, 121, 87),
                new Rect(0, 59, 17, 28, 121, 87),
                new Rect(72, 49, 49, 38, 121, 87),
                new Rect(43, 22, 1, 1, 121, 87),
                new Rect(11, 37, 100, 1, 121, 87),
                new Rect(61, 3, 1, 80, 121, 87))) {
            verifyPatch(bytes, source, rect);
        }
    }

    private static void checkLargePatchSources() throws Exception {
        for (int width : List.of(4000, 4096)) {
            var original = patterned(width, 4096);
            byte[] source = encode(original, "PNG");
            verifyPatch(source, original, new Rect(width - 173, 3991, 173, 105, width, 4096));
        }
    }

    private static void checkOrientedPatchSource() throws Exception {
        var raw = new BufferedImage(43, 23, BufferedImage.TYPE_INT_RGB);
        var pattern = patterned(43, 23);
        raw.setRGB(0, 0, 43, 23, pattern.getRGB(0, 0, 43, 23, null, 0, 43), 0, 43);
        byte[] jpeg = encode(raw, "JPEG");
        byte[] source = addClockwiseExif(jpeg);
        var decoded = ImageIO.read(new ByteArrayInputStream(jpeg));
        var oriented = new BufferedImage(23, 43, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < oriented.getHeight(); y++) {
            for (int x = 0; x < oriented.getWidth(); x++) {
                oriented.setRGB(x, y, decoded.getRGB(y, decoded.getHeight() - 1 - x));
            }
        }
        verifyPatch(source, oriented, new Rect(7, 29, 16, 14, 23, 43));
    }

    private static void checkRejectedPatchOutputs() throws Exception {
        var original = patterned(81, 73);
        byte[] source = encode(original, "PNG");
        var rect = new Rect(12, 14, 29, 17, 81, 73);
        var patch = RegionImageTools.preparePatch(source, rect, List.of("16:9"));
        Path generated = Files.createTempFile("region-generated-invalid-", ".png");
        Path target = Files.createTempFile("region-composite-invalid-", ".png");
        try {
            Files.write(generated, encode(patterned(64, 64), "PNG"));
            rejects(() -> RegionImageTools.composePatch(source, rect, generated, target, patch));
            Files.write(generated, new byte[16]);
            rejects(() -> RegionImageTools.composePatch(source, rect, generated, target, patch));
            rejects(() -> RegionImageTools.preparePatch(source, rect, List.of()));
            rejects(() -> RegionImageTools.preparePatch(source, new Rect(70, 14, 29, 17, 81, 73), List.of("16:9")));
        } finally {
            Files.deleteIfExists(generated);
            Files.deleteIfExists(target);
        }
    }

    private static void verifyPatch(byte[] source, BufferedImage original, Rect rect) throws Exception {
        var patch = RegionImageTools.preparePatch(source, rect, List.of("1:1", "16:9", "9:16", "4:3", "3:4", "21:9", "9:21"));
        var reference = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(patch.image().substring(DATA_URL.length()))));
        Rect region = patch.region();
        require(reference.getWidth() <= 1024 && reference.getHeight() <= 1024, "patch reference bounded");
        require(reference.getWidth() == region.imageWidth() && reference.getHeight() == region.imageHeight(), "patch mapping uses reference dimensions");
        var nativeSize = ImageOutputSize.nativeSize(patch.ratio(), 1);
        require((long) reference.getWidth() * nativeSize.height() == (long) reference.getHeight() * nativeSize.width(),
                "patch frame has exact supplier aspect ratio");
        require(region.x() >= 0 && region.y() >= 0 && region.x() + region.width() <= reference.getWidth()
                && region.y() + region.height() <= reference.getHeight(), "patch region stays inside padded frame");
        // An adversarial provider changes the whole frame. Only its mapped selected region may be published.
        var generatedImage = new BufferedImage(reference.getWidth() * 2, reference.getHeight() * 2, BufferedImage.TYPE_INT_ARGB);
        var graphics = generatedImage.createGraphics();
        try {
            graphics.setColor(Color.GREEN);
            graphics.fillRect(0, 0, generatedImage.getWidth(), generatedImage.getHeight());
            graphics.setColor(Color.RED);
            graphics.fillRect(region.x() * 2, region.y() * 2, region.width() * 2, region.height() * 2);
        } finally {
            graphics.dispose();
        }
        Path generated = Files.createTempFile("region-generated-", ".png");
        Path target = Files.createTempFile("region-composite-", ".png");
        try {
            Files.write(generated, encode(generatedImage, "PNG"));
            RegionImageTools.composePatch(source, rect, generated, target, patch);
            BufferedImage actual = ImageIO.read(target.toFile());
            require(actual.getWidth() == original.getWidth() && actual.getHeight() == original.getHeight(), "result retains exact original dimensions");
            for (int y = 0; y < original.getHeight(); y++) {
                for (int x = 0; x < original.getWidth(); x++) {
                    boolean inside = x >= rect.x() && x < rect.x() + rect.width() && y >= rect.y() && y < rect.y() + rect.height();
                    int expected = inside ? Color.RED.getRGB() : original.getRGB(x, y);
                    if (actual.getRGB(x, y) != expected) {
                        throw new AssertionError("Patch pixel mismatch at " + x + "," + y + ", inside=" + inside);
                    }
                }
            }
        } finally {
            Files.deleteIfExists(generated);
            Files.deleteIfExists(target);
        }
    }

    private static BufferedImage patterned(int width, int height) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int alpha = (x + y) % 251;
                row[x] = alpha << 24 | (x * 5 & 255) << 16 | (y * 9 & 255) << 8 | (x + y & 255);
            }
            image.setRGB(0, y, width, 1, row, 0, width);
        }
        return image;
    }

    private static void checkWideReference() throws Exception {
        var original = new BufferedImage(1200, 30, BufferedImage.TYPE_INT_ARGB);
        var graphics = original.createGraphics();
        graphics.setColor(Color.BLUE);
        graphics.fillRect(0, 0, 1200, 30);
        graphics.dispose();
        var prepared = RegionImageTools.prepareReference(encode(original, "PNG"), new Rect(0, 0, 1200, 30, 1200, 30));
        require(prepared.region().equals(new Rect(0, 38, 1024, 26, 1024, 103)),
                "padding is included in the remapped provider coordinates");
        BufferedImage reference = referenceImage(prepared);
        require(reference.getRGB(700, 38) == Color.BLUE.getRGB() && reference.getRGB(700, 37) == 0
                && reference.getRGB(700, 64) == 0, "source pixels remain centered with transparent padding");
    }

    private static void checkFullReference() throws Exception {
        var original = new BufferedImage(2048, 1024, BufferedImage.TYPE_INT_ARGB);
        var graphics = original.createGraphics();
        graphics.setColor(Color.BLUE);
        graphics.fillRect(0, 0, 1024, 1024);
        graphics.setColor(Color.ORANGE);
        graphics.fillRect(1024, 0, 1024, 1024);
        graphics.dispose();
        var prepared = RegionImageTools.prepareReference(encode(original, "PNG"), new Rect(1025, 17, 1023, 1007, 2048, 1024));
        require(prepared.region().equals(new Rect(512, 8, 512, 504, 1024, 512)), "selection mapped to the resized image");
        BufferedImage reference = referenceImage(prepared);
        require(reference.getWidth() == 1024 && reference.getHeight() == 512, "full aspect ratio preserved");
        require(reference.getRGB(16, 16) == Color.BLUE.getRGB() && reference.getRGB(900, 100) == Color.ORANGE.getRGB(),
                "the reference retains both selected and unselected content");

        var body = new ObjectMapper().valueToTree(TokenPlanClient.imagePayload(TokenPlanClient.IMAGE_REFERENCE_MODEL,
                "从参考图重新生成整个画面，仅调整指定区域。", Map.of("ratio", "16:9", "quality", "1K"), prepared.image()));
        require(TokenPlanClient.IMAGE_REFERENCE_MODEL.equals(body.at("/model").asText()), "uses the ordinary image model");
        require(prepared.image().equals(body.at("/input/messages/0/content/0/image").asText()),
                "the ordinary generator receives the full reference");
        require(body.at("/parameters/n").asInt() == 1 && !body.at("/parameters/prompt_extend").asBoolean(),
                "one new image with the optimized prompt");
        require(body.at("/parameters/bbox_list").isMissingNode(), "ordinary generation request structure");
    }

    private static void checkOrientationAndBounds() throws Exception {
        var source = new BufferedImage(43, 23, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < source.getHeight(); y++) {
            for (int x = 0; x < source.getWidth(); x++) source.setRGB(x, y, new Color(x * 5, y * 9, 80).getRGB());
        }
        byte[] jpeg = encode(source, "JPEG");
        byte[] rotated = addClockwiseExif(jpeg);
        var rect = new Rect(0, 12, 13, 11, 23, 43);
        RegionImageTools.validateInput(rotated, rect);
        var prepared = RegionImageTools.prepareReference(rotated, rect);
        var actual = referenceImage(prepared);
        var before = ImageIO.read(new ByteArrayInputStream(jpeg));
        require(prepared.region().equals(rect), "selection stays aligned with the oriented small source");
        require(actual.getWidth() == 23 && actual.getHeight() == 43, "EXIF swaps dimensions");
        for (int y = 0; y < actual.getHeight(); y++) {
            for (int x = 0; x < actual.getWidth(); x++) {
                require(actual.getRGB(x, y) == before.getRGB(y, before.getHeight() - 1 - x), "EXIF rotates original decoded pixels");
            }
        }
        rejects(() -> RegionImageTools.validateInput(rotated, new Rect(1, 2, 3, 4, 43, 23)));
        rejects(() -> RegionImageTools.validateInput(rotated, new Rect(Integer.MAX_VALUE, 0, 1, 1, 23, 43)));
        rejects(() -> RegionImageTools.validateInput(new byte[16], rect));
        byte[] tooWide = encode(new BufferedImage(4097, 1, BufferedImage.TYPE_INT_RGB), "PNG");
        rejects(() -> RegionImageTools.validateInput(tooWide, new Rect(0, 0, 1, 1, 4097, 1)));
    }

    private static BufferedImage referenceImage(RegionImageTools.Reference reference) throws IOException {
        require(reference.image().startsWith(DATA_URL), "PNG inline reference");
        return ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(reference.image().substring(DATA_URL.length()))));
    }

    private static byte[] addClockwiseExif(byte[] jpeg) throws IOException {
        byte[] tiff = ByteBuffer.allocate(26).putShort((short) 0x4d4d).putShort((short) 42).putInt(8).putShort((short) 1)
                .putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) 6).putShort((short) 0).array();
        var result = new ByteArrayOutputStream();
        result.write(jpeg, 0, 2);
        result.write(new byte[] {(byte) 0xff, (byte) 0xe1, 0, 34, 'E', 'x', 'i', 'f', 0, 0});
        result.write(tiff);
        result.write(jpeg, 2, jpeg.length - 2);
        return result.toByteArray();
    }

    private static byte[] encode(BufferedImage image, String format) throws IOException {
        var bytes = new ByteArrayOutputStream();
        require(ImageIO.write(image, format, bytes), "fixture encoder");
        return bytes.toByteArray();
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }

    private static void rejects(IoAction action) throws Exception {
        try {
            action.run();
        } catch (IOException rejected) {
            return;
        }
        throw new AssertionError("Expected invalid image or region to be rejected");
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws Exception;
    }
}
