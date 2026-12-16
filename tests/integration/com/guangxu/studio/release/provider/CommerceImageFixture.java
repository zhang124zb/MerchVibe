package com.guangxu.studio.release.provider;

import java.awt.Color;
import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;

/** Exercises image branding through the same composition and output file APIs as the worker. */
public final class CommerceImageFixture {
    private static final Color SOURCE_FILL = new Color(20, 80, 160);

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected fixture directory");
        Path directory = Files.createTempDirectory(Path.of(args[0]), "commerce-image-fixture-");
        try {
            verify(directory);
        } finally {
            try (var files = Files.walk(directory)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }

    private static void verify(Path directory) throws Exception {
        var renderer = new CommerceImageRenderer("");
        Path png = directory.resolve("source.png");
        Path jpeg = directory.resolve("source.jpg");
        Path target = directory.resolve("rendered.png");
        var base = new BufferedImage(320, 240, BufferedImage.TYPE_INT_ARGB);
        fill(base, SOURCE_FILL, 0, 0, 320, 205);
        Files.write(png, encoded(base, "png"));
        var photo = new BufferedImage(240, 320, BufferedImage.TYPE_INT_RGB);
        fill(photo, SOURCE_FILL, 0, 0, 240, 320);
        Files.write(jpeg, encoded(photo, "jpeg"));

        var logo = new BufferedImage(40, 20, BufferedImage.TYPE_INT_ARGB);
        fill(logo, new Color(255, 0, 0, 128), 0, 0, 20, 20);
        byte[] transparent = encoded(logo, "png");
        for (String corner : new String[]{"TOP_LEFT", "TOP_RIGHT", "BOTTOM_LEFT", "BOTTOM_RIGHT"}) {
            renderer.render(png, target, uploaded(corner, "MEDIUM"), transparent);
            BufferedImage image = ImageIO.read(target.toFile());
            requireSize(image, 320, 240);
            boolean right = corner.endsWith("RIGHT");
            boolean bottom = corner.startsWith("BOTTOM");
            int logoX = right ? 242 : 16;
            int logoY = bottom ? 197 : 12;
            int alpha = new Color(image.getRGB(logoX + 8, logoY + 17), true).getAlpha();
            int expectedAlpha = bottom ? 128 : 255;
            if (Math.abs(alpha - expectedAlpha) > 1 || image.getRGB(logoX + 50, logoY + 17) != base.getRGB(logoX + 50, logoY + 17)
                    || image.getRGB(logoX + 8, logoY + 17) == base.getRGB(logoX + 8, logoY + 17)
                    || image.getRGB(160, 120) != base.getRGB(160, 120)) {
                throw new AssertionError("Logo position or alpha composition changed for " + corner);
            }
        }

        // Covers direct JPEG input and confirms that the selected relative sizes change the actual output.
        var solidLogo = new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB);
        fill(solidLogo, Color.RED, 0, 0, 40, 20);
        byte[] jpgLogo = encoded(solidLogo, "jpeg");
        int priorChangedPixels = 0;
        BufferedImage decodedJpeg = ImageIO.read(jpeg.toFile());
        for (String size : new String[]{"SMALL", "MEDIUM", "LARGE"}) {
            renderer.render(jpeg, target, uploaded("TOP_LEFT", size), jpgLogo);
            BufferedImage image = ImageIO.read(target.toFile());
            requireSize(image, 240, 320);
            int changed = 0;
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    if (image.getRGB(x, y) != decodedJpeg.getRGB(x, y)) changed++;
                }
            }
            if (changed <= priorChangedPixels) throw new AssertionError("Logo size did not affect the rendered output");
            priorChangedPixels = changed;
        }

        String brand = Arrays.stream(GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts())
                .anyMatch(font -> font.canDisplayUpTo("品牌示例") == -1) ? "品牌示例" : "Brand Example";
        var styleDigests = new HashSet<Integer>();
        for (String style : new String[]{"BADGE", "LIGHT", "DARK"}) {
            var options = CommerceImageRenderer.options(Map.of("brandText", brand, "brandStyle", style,
                    "logoPosition", "BOTTOM_RIGHT", "logoSize", "LARGE"));
            renderer.checkReady(options, null);
            renderer.render(jpeg, target, options, null);
            styleDigests.add(Arrays.hashCode(Files.readAllBytes(target)));
        }
        if (styleDigests.size() != 3) throw new AssertionError("Text badge styles produce the same output");

        Path mediaRoot = Files.createDirectory(directory.resolve("media"));
        var media = new ReleaseMediaStore(mediaRoot.toString());
        UUID job = UUID.randomUUID();
        UUID legacy = UUID.randomUUID();
        UUID revision = UUID.randomUUID();
        try {
            Path legacyStage = media.stage(legacy);
            Files.copy(jpeg, legacyStage, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            media.publish(legacy, legacyStage, false);
            if (Files.mismatch(jpeg, media.openCommerceInput(legacy, 0, false, false)) != -1) {
                throw new AssertionError("An ordinary existing image should provide its published base");
            }
            try {
                media.openCommerceInput(legacy, 0, false, true);
                throw new AssertionError("A legacy composed image should never be treated as clean");
            } catch (NoSuchFileException expected) {
                // Old compositions lack a clean original. Reusing them would duplicate the overlay.
            }

            Path original = media.stage(job);
            Files.copy(png, original, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Path retained = media.storeCommerceSource(job, original, false);
            if (!retained.equals(media.commerceSource(job, false)) || media.commerceResultStored(job, false)) {
                throw new AssertionError("Image source was not recoverable before settlement");
            }
            Path composed = media.stage(job);
            renderer.render(retained, composed, uploaded("TOP_RIGHT", "MEDIUM"), transparent);
            media.publish(job, composed, false);
            if (!media.commerceResultStored(job, false) || !media.read(job, 0).format().contentType().equals("image/png")) {
                throw new AssertionError("The downloadable image did not include the finalized PNG");
            }

            Path clean = media.openCommerceInput(job, 0, false, true);
            if (Files.mismatch(png, clean) != -1 || Files.mismatch(clean, media.read(job, 0).path()) < 0) {
                throw new AssertionError("A composed project image should reuse its still-unmodified original");
            }
            Path revisionStage = media.stage(revision);
            Files.copy(clean, revisionStage, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Path revisionBase = media.storeCommerceSource(revision, revisionStage, false);
            media.removePublished(job);
            if (Files.mismatch(png, revisionBase) != -1) {
                throw new AssertionError("An accepted revision must survive deleting the source card");
            }
        } finally {
            media.removePublished(job);
            media.removePublished(legacy);
            media.removePublished(revision);
        }
        System.out.println("Image commerce passed: corners, sizes, transparent PNG and JPEG logo, text styles, and output publish.");
    }

    private static CommerceArtwork.Brand uploaded(String corner, String size) throws IOException {
        return CommerceImageRenderer.options(Map.of("logoImageId", "fixture", "logoPosition", corner, "logoSize", size));
    }

    private static void requireSize(BufferedImage image, int width, int height) {
        if (image.getWidth() != width || image.getHeight() != height) throw new AssertionError("Image dimensions changed");
    }

    private static void fill(BufferedImage image, Color color, int x, int y, int width, int height) {
        var graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(x, y, width, height);
        } finally {
            graphics.dispose();
        }
    }

    private static byte[] encoded(BufferedImage image, String format) throws IOException {
        var bytes = new ByteArrayOutputStream();
        if (!ImageIO.write(image, format, bytes)) throw new IOException("Fixture cannot encode " + format);
        return bytes.toByteArray();
    }
}
