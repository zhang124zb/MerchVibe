package com.guangxu.studio.release;

import com.guangxu.studio.ApiException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import static com.guangxu.studio.release.ReleaseImageUpload.MAX_BYTES;
import static com.guangxu.studio.release.ReleaseImageUpload.invalidImage;

@Component
@Profile("release & user-api")
@ConditionalOnProperty(name = "studio.release.reference-image-upload", havingValue = "true")
public final class ReferenceImageStore {
    private static final int MAX_IMAGES = 10;
    private final Path mediaRoot;
    private final Semaphore uploadSlots = new Semaphore(2);

    ReferenceImageStore(@Value("${studio.release.media-dir}") String directory) throws IOException {
        Path configured = Path.of(directory).normalize();
        if (!configured.isAbsolute() || !Files.isDirectory(configured, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("STUDIO_MEDIA_DIR must point to a provisioned private directory");
        }
        mediaRoot = configured.toRealPath();
    }

    Image save(UUID owner, InputStream body) throws IOException {
        if (!uploadSlots.tryAcquire()) {
            throw new ApiException(429, "UPLOAD_BUSY", "参考图正在处理中，请稍后重试");
        }
        try {
            var upload = ReleaseImageUpload.read(body);
            Format format = MediaType.IMAGE_PNG.equals(upload.contentType()) ? Format.PNG : Format.JPEG;
            return persist(owner, format, upload.bytes());
        } finally {
            uploadSlots.release();
        }
    }

    synchronized List<Image> list(UUID owner) {
        try {
            var images = files(ownerDirectory(owner, false));
            images.sort(Comparator.comparing(Image::modified).reversed().thenComparing(Image::id));
            return images;
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    synchronized Image read(UUID owner, UUID id) {
        try {
            Path folder = ownerDirectory(owner, false);
            if (folder == null) throw missing();
            for (Format format : Format.values()) {
                Image image = image(folder.resolve(id + format.extension), id, format);
                if (image != null) return image;
            }
            throw missing();
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    synchronized void delete(UUID owner, UUID id) {
        try {
            if (!Files.deleteIfExists(read(owner, id).path())) throw missing();
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    public void requireOwned(UUID owner, UUID id, boolean firstFrame) {
        if (firstFrame) snapshot(owner, id, true);
        else read(owner, id);
    }

    public synchronized TaskInput snapshot(UUID owner, UUID id, boolean firstFrame) {
        Image image = read(owner, id);
        try (InputStream content = Files.newInputStream(image.path(), LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = content.readNBytes(MAX_BYTES + 1);
            if (bytes.length == 0 || bytes.length > MAX_BYTES) throw unavailable();
            if (firstFrame) validateFirstFrame(bytes, image.format());
            return new TaskInput(image.format().mediaType().toString(), bytes);
        } catch (NoSuchFileException removed) {
            throw missing();
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    public static void requireVideoFirstFrame(TaskInput image) {
        Format format = switch (image.contentType()) {
            case "image/png" -> Format.PNG;
            case "image/jpeg" -> Format.JPEG;
            default -> throw invalidImage();
        };
        if (image.bytes().length == 0 || image.bytes().length > MAX_BYTES) {
            throw new ApiException(400, "INVALID_VIDEO_REFERENCE", "视频首帧图片必须不超过 5 MiB");
        }
        try {
            validateFirstFrame(image.bytes(), format);
        } catch (IOException failure) {
            throw invalidImage();
        }
    }

    private static void validateFirstFrame(byte[] bytes, Format format) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalidImage();
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (Math.min(width, height) < 240 || Math.max(width, height) > Math.min(width, height) * 8L) {
                    throw new ApiException(400, "INVALID_VIDEO_REFERENCE", "视频首帧图片的宽和高都至少为 240 像素，长边不能超过短边的 8 倍");
                }
                if (format == Format.PNG) {
                    var types = reader.getImageTypes(0);
                    while (types.hasNext()) {
                        if (types.next().getColorModel().hasAlpha()) {
                            throw new ApiException(400, "INVALID_VIDEO_REFERENCE", "视频首帧图片不能带透明通道，请使用 JPEG 或不带透明通道的 PNG");
                        }
                    }
                }
            } finally {
                reader.dispose();
            }
        }
    }

    private synchronized Image persist(UUID owner, Format format, byte[] bytes) {
        try {
            Path folder = ownerDirectory(owner, true);
            if (files(folder).size() >= MAX_IMAGES) {
                throw new ApiException(409, "REFERENCE_IMAGE_LIMIT", "最多保存 10 张参考图，请先移除一张");
            }
            UUID id = UUID.randomUUID();
            Path destination = folder.resolve(id + format.extension);
            Path staging = Files.createTempFile(folder, ".upload-", ".tmp");
            try {
                Files.write(staging, bytes);
                FileTime modified = Files.getLastModifiedTime(staging);
                Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
                return new Image(id, destination, format, bytes.length, modified);
            } finally {
                Files.deleteIfExists(staging);
            }
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    private Path ownerDirectory(UUID owner, boolean create) throws IOException {
        Path root = childDirectory(mediaRoot, "reference-images", create);
        return root == null ? null : childDirectory(root, owner.toString(), create);
    }

    private static Path childDirectory(Path parent, String name, boolean create) throws IOException {
        Path folder = parent.resolve(name);
        if (create && Files.notExists(folder, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(folder);
            } catch (FileAlreadyExistsException concurrentCreate) {
                // Check the existing entry before using it.
            }
        }
        if (Files.notExists(folder, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) || !folder.equals(folder.toRealPath())) {
            throw new IOException("Reference image directory unavailable");
        }
        return folder;
    }

    private static List<Image> files(Path folder) throws IOException {
        List<Image> images = new ArrayList<>();
        if (folder == null) return images;
        try (var entries = Files.newDirectoryStream(folder)) {
            for (Path file : entries) {
                String name = file.getFileName().toString();
                Format format = Format.forName(name);
                if (format == null || name.length() != 36 + format.extension.length()) continue;
                String prefix = name.substring(0, 36);
                UUID id;
                try {
                    id = UUID.fromString(prefix);
                } catch (IllegalArgumentException invalidId) {
                    continue;
                }
                if (!id.toString().equals(prefix)) continue;
                Image image = image(file, id, format);
                if (image != null) images.add(image);
            }
        }
        return images;
    }

    private static Image image(Path file, UUID id, Format format) throws IOException {
        try {
            var attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() && attrs.size() > 0 && attrs.size() <= MAX_BYTES
                    ? new Image(id, file, format, attrs.size(), attrs.lastModifiedTime()) : null;
        } catch (NoSuchFileException absent) {
            return null;
        }
    }

    private static ApiException missing() {
        return new ApiException(404, "REFERENCE_IMAGE_NOT_FOUND", "未找到参考图");
    }

    private static ApiException unavailable() {
        return new ApiException(503, "REFERENCE_STORAGE_UNAVAILABLE", "参考图存储暂不可用，请稍后重试");
    }

    public record TaskInput(String contentType, byte[] bytes) {}

    record Image(UUID id, Path path, Format format, long size, FileTime modified) {}

    enum Format {
        PNG(".png", MediaType.IMAGE_PNG), JPEG(".jpg", MediaType.IMAGE_JPEG);

        final String extension;
        private final MediaType mediaType;

        Format(String extension, MediaType mediaType) {
            this.extension = extension;
            this.mediaType = mediaType;
        }

        MediaType mediaType() { return mediaType; }

        static Format forName(String name) {
            if (name.endsWith(PNG.extension)) return PNG;
            if (name.endsWith(JPEG.extension)) return JPEG;
            return null;
        }
    }
}
