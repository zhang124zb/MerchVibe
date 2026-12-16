package com.guangxu.studio.release.provider;

import com.guangxu.studio.ApiException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Callers authorize the current project video before opening the private media file. */
@Component
@Profile("release & user-api")
public final class VideoVoiceDraftMedia {
    private static final long EXTRACTION_NS = Duration.ofSeconds(8).toNanos();
    private static final long FRAME_NS = Duration.ofSeconds(3).toNanos();
    private static final int MAX_JPEG_BYTES = 400 * 1024;
    private static final String JPEG_DATA_URL = "data:image/jpeg;base64,";

    private final ReleaseMediaStore media;
    private final VideoSegmentProcessor videos;
    private final String ffmpeg;

    VideoVoiceDraftMedia(ReleaseMediaStore media,
            @Value("${STUDIO_VIDEO_EDIT_FFMPEG_BIN:${studio.release.ffmpeg-bin:ffmpeg}}") String ffmpeg) {
        this.media = media;
        this.videos = new VideoSegmentProcessor(ffmpeg);
        this.ffmpeg = ffmpeg;
    }

    public record Frame(int timeMs, String image) {}
    public record Visuals(String source, List<Frame> frames) {}

    public int durationMs(UUID sourceId) throws IOException, InterruptedException {
        return videos.inspect(media.posterSource(sourceId)).durationMs();
    }

    public Visuals visuals(UUID sourceId, int durationMs) throws IOException, InterruptedException {
        Path source = media.posterSource(sourceId);
        var times = durationMs < 3_000 ? List.of(25, 70) : List.of(12, 50, 85);
        var frames = new ArrayList<Frame>(times.size());
        long deadline = System.nanoTime() + EXTRACTION_NS;
        for (int percentage : times) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (deadline - System.nanoTime() <= 0) break;
            int timeMs = durationMs * percentage / 100;
            try {
                byte[] sample = sample(source, timeMs, deadline);
                if (visible(sample)) frames.add(new Frame(timeMs, image(sample)));
            } catch (IOException skippedFrame) {
                // An undecodable timestamp or a missing decoder can still leave a readable stored cover.
            }
        }
        if (!frames.isEmpty()) return new Visuals("VIDEO_FRAMES", List.copyOf(frames));

        try (var stored = Files.newInputStream(media.readPoster(sourceId).path(), LinkOption.NOFOLLOW_LINKS)) {
            byte[] cover = stored.readNBytes(MAX_JPEG_BYTES + 1);
            if (visible(cover)) return new Visuals("COVER", List.of(new Frame(-1, image(cover))));
        } catch (ApiException unavailable) {
            throw new IOException("Video cover is unavailable", unavailable);
        }
        throw new IOException("Video has no visible draft reference");
    }

    private byte[] sample(Path source, int timeMs, long deadline) throws IOException, InterruptedException {
        String time = String.format(Locale.ROOT, "%d.%03d", timeMs / 1000, timeMs % 1000);
        var command = VideoPosterExtractor.frameCommand(ffmpeg, source, time);
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        var output = new FutureTask<>(() -> {
            try (var stream = process.getInputStream()) {
                return stream.readNBytes(MAX_JPEG_BYTES + 1);
            }
        });
        try {
            process.getOutputStream().close();
            Thread.ofVirtual().start(output);
            long left = Math.max(0, Math.min(FRAME_NS, deadline - System.nanoTime()));
            if (!process.waitFor(left, TimeUnit.NANOSECONDS) || process.exitValue() != 0) {
                throw new IOException("Video sample decode failed");
            }
            return output.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (ExecutionException | TimeoutException failed) {
            throw new IOException("Video sample output unavailable", failed);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            output.cancel(true);
        }
    }

    private static boolean visible(byte[] bytes) throws IOException {
        if (bytes.length < 3 || bytes.length > MAX_JPEG_BYTES
                || bytes[0] != (byte) 0xff || bytes[1] != (byte) 0xd8 || bytes[2] != (byte) 0xff) return false;
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return false;
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                if (reader.getWidth(0) > VideoPosterExtractor.MAX_EDGE
                        || reader.getHeight(0) > VideoPosterExtractor.MAX_EDGE) return false;
                return VideoPosterExtractor.hasVisibleContent(reader.read(0));
            } finally {
                reader.dispose();
            }
        }
    }

    private static String image(byte[] bytes) {
        return JPEG_DATA_URL + Base64.getEncoder().encodeToString(bytes);
    }
}
