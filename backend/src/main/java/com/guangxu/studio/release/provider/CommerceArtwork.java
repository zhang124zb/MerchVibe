package com.guangxu.studio.release.provider;

import com.guangxu.studio.release.ReleaseImageUpload;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

final class CommerceArtwork {
    private static final List<String> FONT_PREFERENCES = List.of("Noto Sans CJK SC", "Noto Sans SC",
            "Microsoft YaHei", "PingFang SC", "WenQuanYi Zen Hei", "Dialog");
    private static final int MAX_LOGO_EDGE = 512;

    private CommerceArtwork() {}

    record Brand(String text, boolean uploaded, Position position, Size size, Style style) {
        static Brand from(Map<?, ?> fields) throws IOException {
            try {
                Position position = fields.get("logoPosition") instanceof String name ? Position.valueOf(name) : Position.TOP_RIGHT;
                Size size = fields.get("logoSize") instanceof String name ? Size.valueOf(name) : Size.MEDIUM;
                String text = fields.get("brandText") instanceof String name ? name : null;
                boolean uploaded = fields.get("logoImageId") != null;
                Style appearance = Style.BRAND;
                if (text != null && fields.get("brandStyle") instanceof String style) {
                    appearance = switch (style) {
                        case "BADGE" -> Style.BRAND;
                        case "LIGHT" -> Style.LIGHT;
                        case "DARK" -> Style.CALLOUT;
                        default -> throw new IOException("Invalid commerce brand appearance");
                    };
                }
                return new Brand(text, uploaded, position, size, appearance);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid commerce brand settings", invalid);
            }
        }
    }

    static void checkLogo(byte[] logo) throws IOException {
        if (logo == null || logo.length == 0 || logo.length > ReleaseImageUpload.MAX_BYTES) {
            throw new IOException("Commerce brand logo is unavailable");
        }
    }

    static BufferedImage brandArtwork(Brand brand, Font font, byte[] logo, int width, int height) throws IOException {
        Size size = brand.size();
        if (brand.uploaded()) {
            return logoArtwork(logo, Math.max(1, width * size.width / 100), Math.max(1, height * size.height / 100));
        }
        if (brand.text() == null) return null;
        return textArtwork(brand.text(), font, Math.max(10, Math.min(width, height) * size.text / 100),
                width * (size.width + 14) / 100, 2, brand.style());
    }

    static Font fontFor(String probe, String configuredFont) throws IOException {
        try {
            if (!configuredFont.isBlank()) {
                for (Font font : Font.createFonts(Path.of(configuredFont).toFile())) {
                    if (font.canDisplayUpTo(probe) == -1) return font;
                }
            }
            for (String family : FONT_PREFERENCES) {
                Font font = new Font(family, Font.PLAIN, 12);
                if (font.canDisplayUpTo(probe) == -1) return font;
            }
            for (Font font : GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts()) {
                if (font.canDisplayUpTo(probe) == -1) return font;
            }
        } catch (FontFormatException | RuntimeException | InternalError unavailable) {
            throw new IOException("Commerce text font is unavailable", unavailable);
        }
        throw new IOException("No font can render the supplied commerce text");
    }

    private static BufferedImage logoArtwork(byte[] bytes, int maxWidth, int maxHeight) throws IOException {
        BufferedImage original;
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("Invalid commerce logo image");
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > MAX_LOGO_EDGE || height > MAX_LOGO_EDGE) {
                    throw new IOException("Invalid commerce logo dimensions");
                }
                original = reader.read(0);
            } finally {
                reader.dispose();
            }
        }
        if (original == null) throw new IOException("Invalid commerce logo image");
        double scale = Math.min(maxWidth / (double) original.getWidth(), maxHeight / (double) original.getHeight());
        int width = Math.max(1, (int) Math.round(original.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(original.getHeight() * scale));
        var logo = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D drawing = logo.createGraphics();
        try {
            drawing.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            drawing.drawImage(original, 0, 0, width, height, null);
        } finally {
            drawing.dispose();
            original.flush();
        }
        return logo;
    }

    static BufferedImage textArtwork(String text, Font base, int size, int maxWidth,
            int maxLines, Style style) throws IOException {
        Graphics2D measure = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics();
        try {
            measure.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            for (int pointSize = size; pointSize >= 8; pointSize--) {
                Font font = base.deriveFont(Font.BOLD, (float) pointSize);
                FontMetrics metrics = measure.getFontMetrics(font);
                int inset = Math.max(4, pointSize / 2);
                List<String> lines = wrap(text, metrics, maxWidth - inset * 2);
                int widest = lines.stream().mapToInt(metrics::stringWidth).max().orElse(0);
                if (lines.size() <= maxLines && widest <= maxWidth - inset * 2) {
                    return paintText(font, lines, widest + inset * 2, inset, metrics, style);
                }
            }
        } finally {
            measure.dispose();
        }
        throw new IOException("Commerce text does not fit the canvas");
    }

    private static List<String> wrap(String text, FontMetrics metrics, int maxWidth) {
        List<String> lines = new ArrayList<>();
        BreakIterator characters = BreakIterator.getCharacterInstance(Locale.ROOT);
        characters.setText(text);
        int start = 0;
        int previous = 0;
        for (int end = characters.next(); end != BreakIterator.DONE; end = characters.next()) {
            if (previous > start && metrics.stringWidth(text.substring(start, end)) > maxWidth) {
                lines.add(text.substring(start, previous).strip());
                start = previous;
            }
            previous = end;
        }
        lines.add(text.substring(start).strip());
        return lines;
    }

    private static BufferedImage paintText(Font font, List<String> lines, int width, int inset,
            FontMetrics metrics, Style style) {
        int height = lines.size() * metrics.getHeight() + inset;
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D drawing = image.createGraphics();
        try {
            drawing.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            if (style != Style.OUTLINE) {
                drawing.setColor(style.background);
                drawing.fillRoundRect(0, 0, width, height, inset, inset);
            }
            int baseline = inset / 2 + metrics.getAscent();
            for (String line : lines) {
                if (!line.isEmpty()) {
                    int x = (width - metrics.stringWidth(line)) / 2;
                    var shape = new TextLayout(line, font, drawing.getFontRenderContext())
                            .getOutline(AffineTransform.getTranslateInstance(x, baseline));
                    if (style == Style.OUTLINE) {
                        drawing.setStroke(new BasicStroke(Math.max(2f, font.getSize2D() / 7f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                        drawing.setColor(new Color(7, 11, 19, 230));
                        drawing.draw(shape);
                    }
                    drawing.setColor(style.foreground);
                    drawing.fill(shape);
                }
                baseline += metrics.getHeight();
            }
        } finally {
            drawing.dispose();
        }
        return image;
    }

    enum Style {
        OUTLINE(null, Color.WHITE),
        CALLOUT(new Color(20, 24, 35, 227), Color.WHITE),
        BRAND(new Color(102, 55, 166, 230), Color.WHITE),
        LIGHT(new Color(251, 249, 255, 235), new Color(24, 20, 40));

        private final Color background;
        private final Color foreground;

        Style(Color background, Color foreground) {
            this.background = background;
            this.foreground = foreground;
        }
    }
    enum Size {
        SMALL(16, 8, 3), MEDIUM(24, 13, 4), LARGE(34, 18, 5);

        final int width;
        final int height;
        final int text;
        Size(int width, int height, int text) {
            this.width = width;
            this.height = height;
            this.text = text;
        }
    }

    enum Position {
        TOP_LEFT(false, false), TOP_RIGHT(true, false), BOTTOM_LEFT(false, true), BOTTOM_RIGHT(true, true);

        final boolean right;
        final boolean bottom;
        Position(boolean right, boolean bottom) {
            this.right = right;
            this.bottom = bottom;
        }
    }

}
