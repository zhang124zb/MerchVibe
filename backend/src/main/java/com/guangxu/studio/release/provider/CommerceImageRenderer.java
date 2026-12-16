package com.guangxu.studio.release.provider;

import com.guangxu.studio.release.provider.CommerceArtwork.Brand;
import java.awt.AlphaComposite;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import javax.imageio.ImageIO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Renders the brand on the final image canvas, after output size and aspect-ratio processing. */
@Component
@Profile("release & worker")
final class CommerceImageRenderer {
    private final String configuredFont;

    CommerceImageRenderer(@Value("${STUDIO_COMMERCE_FONT:}") String configuredFont) {
        this.configuredFont = configuredFont;
    }

    static Brand options(Object value) throws IOException {
        if (!(value instanceof Map<?, ?> fields)) throw new IOException("Expected validated image commerce options");
        Brand brand = Brand.from(fields);
        if (brand.uploaded() == (brand.text() != null)) throw new IOException("Expected one commerce brand source");
        return brand;
    }

    void checkReady(Brand brand, byte[] logo) throws IOException {
        if (brand.uploaded()) CommerceArtwork.checkLogo(logo);
        else CommerceArtwork.fontFor(brand.text(), configuredFont);
    }

    void render(Path source, Path target, Brand brand, byte[] logo) throws IOException {
        Font font = null;
        if (brand.uploaded()) CommerceArtwork.checkLogo(logo);
        else font = CommerceArtwork.fontFor(brand.text(), configuredFont);

        BufferedImage image = RegionImageTools.readForDelivery(source);
        try {
            int width = image.getWidth();
            int height = image.getHeight();
            BufferedImage artwork = CommerceArtwork.brandArtwork(brand, font, logo, width, height);
            try {
                var output = new BufferedImage(width, height,
                        image.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
                try {
                    var drawing = output.createGraphics();
                    try {
                        int marginX = Math.max(1, width * 5 / 100);
                        int marginY = Math.max(1, height * 5 / 100);
                        int x = brand.position().right ? width - marginX - artwork.getWidth() : marginX;
                        int y = brand.position().bottom ? height - marginY - artwork.getHeight() : marginY;
                        if (x < 0 || y < 0 || x + artwork.getWidth() > width || y + artwork.getHeight() > height) {
                            throw new IOException("Brand artwork does not fit the image canvas");
                        }
                        drawing.setComposite(AlphaComposite.Src);
                        drawing.drawImage(image, 0, 0, null);
                        drawing.setComposite(AlphaComposite.SrcOver);
                        drawing.drawImage(artwork, x, y, null);
                    } finally {
                        drawing.dispose();
                    }
                    if (!ImageIO.write(output, "PNG", target.toFile())) throw new IOException("PNG rendering unavailable");
                } finally {
                    output.flush();
                }
            } finally {
                artwork.flush();
            }
        } finally {
            image.flush();
        }
    }
}
