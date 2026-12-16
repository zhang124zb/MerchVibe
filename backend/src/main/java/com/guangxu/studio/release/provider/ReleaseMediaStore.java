package com.guangxu.studio.release.provider;

import com.guangxu.studio.ApiException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release & (user-api | worker)")
public final class ReleaseMediaStore {
    private static final byte[] PNG_MAGIC = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
    private static final String POSTER = "poster.jpg";
    private static final String COMMERCE_SOURCE = ".commerce-original";
    private static final String POSTER_TEMP_FILES = "{.poster-stage-*.jpg,.poster-frame-*.tmp}";
    private static final String COMMERCE_TEMP_FILES = ".commerce-stage-*";
    private final Path root;

    ReleaseMediaStore(@Value("${studio.release.media-dir}") String directory) throws IOException {
        if (directory.isBlank() || !Path.of(directory).isAbsolute()) {
            throw new IllegalStateException("STUDIO_MEDIA_DIR must be an absolute private media directory");
        }
        Path configured = Path.of(directory).normalize();
        if (!Files.isDirectory(configured, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("STUDIO_MEDIA_DIR must point to a provisioned private directory");
        }
        root = configured.toRealPath();
    }

    Path stage(UUID job) throws IOException {
        return Files.createTempFile(directory(job, true), ".stage-", ".tmp");
    }

    void publish(UUID job, Path stage, boolean video) throws IOException {
        MediaFormat format = format(stage);
        if (video != format.video()) throw new IOException("Provider media has the wrong format");
        Files.move(stage, directory(job, false).resolve("0"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    Path storeCommerceSource(UUID job, Path stage, boolean video) throws IOException {
        if (format(stage).video() != video) throw new IOException("Unexpected commerce media format");
        Path source = directory(job, false).resolve(COMMERCE_SOURCE);
        Files.move(stage, source, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return source;
    }

    Path commerceSource(UUID job, boolean video) throws IOException {
        if (Files.notExists(root.resolve(job.toString()), LinkOption.NOFOLLOW_LINKS)) return null;
        Path source = directory(job, false).resolve(COMMERCE_SOURCE);
        if (Files.notExists(source, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || format(source).video() != video) {
            throw new IOException("Invalid commerce media source");
        }
        return source;
    }

    /** Callers must authorize the source task before exposing its stored bytes for composition. */
    public Path openCommerceInput(UUID job, int index, boolean video, boolean alreadyComposed) throws IOException {
        if (index != 0) throw new NoSuchFileException("Commerce media index");
        Path source = alreadyComposed ? commerceSource(job, video) : directory(job, false).resolve("0");
        if (source == null) throw new NoSuchFileException("Uncomposited media");
        var details = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        long limit = video ? VideoSegmentProcessor.MAX_SOURCE_BYTES : RegionImageTools.MAX_SOURCE_BYTES;
        if (!details.isRegularFile() || details.size() < 1 || details.size() > limit || format(source).video() != video) {
            throw new IOException("Invalid commerce input");
        }
        return source;
    }

    boolean commerceResultStored(UUID job, boolean video) throws IOException {
        Path finished = directory(job, false).resolve("0");
        if (!Files.isRegularFile(finished, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            return (video ? "video/mp4" : "image/png").equals(format(finished).contentType());
        } catch (IOException invalid) {
            return false;
        }
    }

    void sweepCommerceStages(UUID job) throws IOException {
        Path directory = directory(job, false);
        Instant expired = Instant.now().minus(Duration.ofMinutes(3));
        removeTempFiles(directory, COMMERCE_TEMP_FILES, expired);
        removeTempFiles(directory, ".stage-*.tmp", expired);
    }

    MediaFile read(UUID job, int index) {
        if (index != 0) throw missing();
        return readArtifact(job, Integer.toString(index));
    }

    public Path openStoredImage(UUID job, int index) throws IOException {
        if (index != 0) throw new IOException("Stored image unavailable");
        Path source = directory(job, false).resolve("0");
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || format(source).video()) {
            throw new IOException("Stored image unavailable");
        }
        return source;
    }

    MediaFile readPoster(UUID job) {
        var poster = readArtifact(job, POSTER);
        if (!"image/jpeg".equals(poster.format().contentType())) throw missing();
        return poster;
    }

    private MediaFile readArtifact(UUID job, String name) {
        try {
            Path path = directory(job, false).resolve(name);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw missing();
            return new MediaFile(path, format(path));
        } catch (IOException unavailable) {
            throw missing();
        }
    }

    Path posterSource(UUID job) throws IOException {
        if (Files.notExists(root.resolve(job.toString()), LinkOption.NOFOLLOW_LINKS)) throw new NoSuchFileException("Original media");
        Path source = directory(job, false).resolve("0");
        var attributes = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !format(source).video()) throw new IOException("Expected a stored video");
        return source;
    }

    Path stagePoster(UUID job) throws IOException {
        Path directory = directory(job, false);
        removeTempFiles(directory, POSTER_TEMP_FILES, Instant.now().minus(Duration.ofMinutes(2)));
        return Files.createTempFile(directory, ".poster-stage-", ".jpg");
    }

    void publishPoster(UUID job, Path stage) throws IOException {
        if (!"image/jpeg".equals(format(stage).contentType())) throw new IOException("Expected a JPEG poster");
        Files.move(stage, directory(job, false).resolve(POSTER), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    void removePublished(UUID job) throws IOException {
        Path target = root.resolve(job.toString());
        if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) return;
        Path directory = directory(job, false);
        Files.deleteIfExists(directory.resolve("0"));
        Files.deleteIfExists(directory.resolve(POSTER));
        Files.deleteIfExists(directory.resolve(COMMERCE_SOURCE));
        removeTempFiles(directory, POSTER_TEMP_FILES, null);
        removeTempFiles(directory, COMMERCE_TEMP_FILES, null);
        try {
            Files.delete(directory);
        } catch (DirectoryNotEmptyException | NoSuchFileException ignored) {
            // Leave unrelated staged files for the writer; the published result is already gone.
        }
    }

    private static void removeTempFiles(Path directory, String pattern, Instant before) throws IOException {
        try (var files = Files.newDirectoryStream(directory, pattern)) {
            for (Path file : files) {
                try {
                    if (before == null || Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(before)) {
                        Files.deleteIfExists(file);
                    }
                } catch (NoSuchFileException ignored) {
                    // The worker may have removed its temporary file after the directory was listed.
                }
            }
        }
    }

    private Path directory(UUID job, boolean create) throws IOException {
        Path directory = root.resolve(job.toString());
        if (create && !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(directory);
            } catch (FileAlreadyExistsException ignored) {
                // Another worker may already have prepared this job directory.
            }
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Media directory unavailable");
        return directory;
    }

    private static MediaFormat format(Path file) throws IOException {
        byte[] header;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            header = input.readNBytes(12);
        }
        if (header.length >= 8 && Arrays.equals(header, 0, 8, PNG_MAGIC, 0, 8)) {
            return new MediaFormat("image/png", ".png", false);
        }
        if (header.length >= 3 && header[0] == (byte) 0xff && header[1] == (byte) 0xd8 && header[2] == (byte) 0xff) {
            return new MediaFormat("image/jpeg", ".jpg", false);
        }
        if (header.length == 12 && "ftyp".equals(new String(header, 4, 4, StandardCharsets.US_ASCII))) {
            if ("qt  ".equals(new String(header, 8, 4, StandardCharsets.US_ASCII))) {
                return new MediaFormat("video/quicktime", ".mov", true);
            }
            return new MediaFormat("video/mp4", ".mp4", true);
        }
        throw new IOException("Unsupported provider media format");
    }

    private static ApiException missing() {
        return new ApiException(404, "MEDIA_NOT_FOUND", "未找到作品文件");
    }

    record MediaFile(Path path, MediaFormat format) {}
    record MediaFormat(String contentType, String extension, boolean video) {}
}
