package com.guangxu.studio.release.provider;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release & worker")
final class VideoPosterExtractor {
    private static final List<String> SAMPLE_TIMES = List.of("0.5", "1.25", "2.5", "0");
    private static final long TOTAL_TIMEOUT_NANOS = Duration.ofSeconds(12).toNanos();
    private static final long SAMPLE_TIMEOUT_NANOS = Duration.ofSeconds(4).toNanos();
    static final int MAX_EDGE = 480;
    private static final int MAX_JPEG_BYTES = 1024 * 1024;

    private final String ffmpeg;

    VideoPosterExtractor(@Value("${studio.release.ffmpeg-bin:ffmpeg}") String ffmpeg) {
        this.ffmpeg = ffmpeg;
    }

    void extract(Path video, Path jpeg) throws IOException, InterruptedException {
        Path source = video.toAbsolutePath().normalize();
        Path target = jpeg.toAbsolutePath().normalize();
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || source.equals(target)) {
            throw new IOException("A local source video file is required");
        }

        long deadline = System.nanoTime() + TOTAL_TIMEOUT_NANOS;
        Path candidate = Files.createTempFile(target.getParent(), ".poster-frame-", ".tmp");
        byte[] darkerFrame = null;
        double bestBrightness = -1;
        try {
            for (String time : SAMPLE_TIMES) {
                if (Thread.interrupted()) throw new InterruptedException();
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                if (!sample(source, candidate, time, deadline)) continue;
                long size = Files.size(candidate);
                if (size < 3 || size > MAX_JPEG_BYTES) continue;
                BufferedImage image = ImageIO.read(candidate.toFile());
                if (image == null || image.getWidth() > MAX_EDGE || image.getHeight() > MAX_EDGE) continue;

                FrameAppearance appearance = appearance(image);
                if (appearance.hasVisibleContent()) {
                    publish(candidate, target);
                    return;
                }
                if (appearance.brightness() > bestBrightness) {
                    bestBrightness = appearance.brightness();
                    darkerFrame = Files.readAllBytes(candidate);
                }
            }
            if (Thread.interrupted()) throw new InterruptedException();
            if (darkerFrame == null) throw new IOException("Video has no decodable poster frame");
            Files.write(candidate, darkerFrame);
            publish(candidate, target);
        } finally {
            Files.deleteIfExists(candidate);
        }
    }

    private boolean sample(Path source, Path candidate, String time, long deadline)
            throws IOException, InterruptedException {
        var builder = new ProcessBuilder(frameCommand(ffmpeg, source, time))
            .redirectOutput(candidate.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process;
        try {
            process = builder.start();
        } catch (IOException unavailable) {
            throw new UnavailableException(unavailable);
        }
        try {
            process.getOutputStream().close();
            long timeoutNanos = Math.max(0L, Math.min(deadline - System.nanoTime(), SAMPLE_TIMEOUT_NANOS));
            return process.waitFor(timeoutNanos, TimeUnit.NANOSECONDS) && process.exitValue() == 0;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                try {
                    process.waitFor(250, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    static List<String> frameCommand(String ffmpeg, Path source, String time) {
        String scale = "scale=" + MAX_EDGE + ":" + MAX_EDGE
            + ":force_original_aspect_ratio=decrease:force_divisible_by=2";
        return List.of(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-max_alloc", "67108864",
            "-filter_threads", "1", "-threads", "1", "-protocol_whitelist", "file", "-f", "mov",
            "-enable_drefs", "0", "-use_absolute_path", "0", "-ss", time, "-i", source.toString(),
            "-map", "0:V:0", "-an", "-sn", "-dn", "-frames:v", "1", "-vf", scale,
            "-c:v", "mjpeg", "-threads", "1", "-q:v", "4", "-f", "image2pipe", "pipe:1");
    }

    static boolean hasVisibleContent(BufferedImage image) {
        return appearance(image).hasVisibleContent();
    }

    private static FrameAppearance appearance(BufferedImage image) {
        int samples = 0;
        int litSamples = 0;
        long brightness = 0;
        for (int y = 0; y < image.getHeight(); y += 4) {
            for (int x = 0; x < image.getWidth(); x += 4) {
                int color = image.getRGB(x, y);
                int red = (color >>> 16) & 255;
                int green = (color >>> 8) & 255;
                int blue = color & 255;
                int luminance = (299 * red + 587 * green + 114 * blue) / 1000;
                brightness += luminance;
                samples++;
                if (luminance >= 24) litSamples++;
            }
        }
        return new FrameAppearance(litSamples * 20 >= samples, (double) brightness / samples);
    }

    private static void publish(Path candidate, Path target) throws IOException {
        Files.move(candidate, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private record FrameAppearance(boolean hasVisibleContent, double brightness) {}

    static final class UnavailableException extends IOException {
        private UnavailableException(IOException cause) {
            super("FFmpeg did not start", cause);
        }
    }
}
