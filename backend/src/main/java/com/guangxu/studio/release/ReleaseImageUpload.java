package com.guangxu.studio.release;

import com.guangxu.studio.ApiException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;

public final class ReleaseImageUpload {
    public static final int MAX_BYTES = 5 * 1024 * 1024;
    private static final int MAX_SIDE = 4096;
    private static final long MAX_PIXELS = 12_000_000;

    private ReleaseImageUpload() {}

    static boolean accepts(String header) {
        if (header == null) return false;
        try {
            MediaType contentType = MediaType.parseMediaType(header);
            return MediaType.APPLICATION_OCTET_STREAM.includes(contentType)
                || MediaType.IMAGE_JPEG.includes(contentType)
                || MediaType.IMAGE_PNG.includes(contentType);
        } catch (InvalidMediaTypeException failure) {
            return false;
        }
    }

    public static Image read(InputStream body) throws IOException {
        byte[] bytes = body.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new ReleaseBoundary.RequestBodyTooLargeException();
        return new Image(validate(bytes), bytes);
    }

    private static MediaType validate(byte[] bytes) {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalidImage();
            var reader = readers.next();
            try {
                MediaType type = switch (reader.getFormatName().toUpperCase(Locale.ROOT)) {
                    case "PNG" -> MediaType.IMAGE_PNG;
                    case "JPEG" -> MediaType.IMAGE_JPEG;
                    default -> throw invalidImage();
                };
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > MAX_SIDE || height > MAX_SIDE
                        || (long) width * height > MAX_PIXELS) {
                    throw new ApiException(400, "REFERENCE_IMAGE_DIMENSIONS", "图片边长不能超过 4096 像素，总像素不能超过 1200 万");
                }
                var warned = new AtomicBoolean();
                reader.addIIOReadWarningListener((source, warning) -> warned.set(true));
                var decoded = reader.read(0);
                if (decoded == null) throw invalidImage();
                decoded.flush();
                if (warned.get()) throw invalidImage();
                return type;
            } finally {
                reader.dispose();
            }
        } catch (ApiException invalid) {
            throw invalid;
        } catch (IOException | RuntimeException invalid) {
            throw invalidImage();
        }
    }

    static ApiException invalidImage() {
        return new ApiException(400, "INVALID_REFERENCE_IMAGE", "请选择可正常打开的 PNG 或 JPEG 图片");
    }

    public record Image(MediaType contentType, byte[] bytes) {}
}
