package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;
import javax.imageio.ImageIO;

/** Offline fixture with three known source shots, a different replacement shot and a real audio stream. */
public final class VideoSegmentFixture {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected ffmpeg executable and test directory");
        String ffmpeg = args[0];
        Path directory = Files.createTempDirectory(Path.of(args[1]), "segment-fixture-");
        try {
            verify(ffmpeg, directory);
            verifyImageAspect(directory);
        } finally {
            try (var files = Files.newDirectoryStream(directory)) {
                for (Path file : files) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(directory);
        }
    }

    private static void verify(String ffmpeg, Path directory) throws Exception {
        Path source = directory.resolve("source.mp4");
        Path replacement = directory.resolve("replacement.mp4");
        Path clip = directory.resolve("clip.mp4");
        Path candidate = directory.resolve("candidate.mp4");
        ffmpeg(ffmpeg, "-f", "lavfi", "-i", "color=c=red:s=320x240:r=30:d=4",
                "-f", "lavfi", "-i", "color=c=green:s=320x240:r=30:d=4",
                "-f", "lavfi", "-i", "color=c=blue:s=320x240:r=30:d=4",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=12",
                "-filter_complex", "[0:v][1:v][2:v]concat=n=3:v=1:a=0[v]", "-map", "[v]", "-map", "3:a:0",
                "-c:v", "libx264", "-preset", "fast", "-pix_fmt", "yuv420p", "-c:a", "aac", source.toString());
        ffmpeg(ffmpeg, "-f", "lavfi", "-i", "color=c=yellow:s=640x480:r=24:d=4",
                "-c:v", "libx264", "-preset", "fast", "-pix_fmt", "yuv420p", replacement.toString());

        verifyVoiceDraftMedia(ffmpeg, directory, source);
        var processor = new VideoSegmentProcessor(ffmpeg);
        byte[] originalBytes = Files.readAllBytes(source);
        byte[] clipBytes = processor.extract(source, clip, 4000, 8000);
        compareFrame(ffmpeg, source, "5", clip, "1", "selected segment");
        try {
            audioHash(ffmpeg, clip);
            throw new AssertionError("Reference clip retained audio");
        } catch (IOException expected) { }

        var payload = new ObjectMapper().valueToTree(TokenPlanClient.videoEditPayload("wan3.0-video", "编辑视频1",
                Map.of("quality", "720P"), 4, clipBytes));
        var media = payload.at("/input/media/0");
        String dataUrl = media.path("url").asText();
        if (!"reference_video".equals(media.path("type").asText()) || !dataUrl.startsWith("data:video/mp4;base64,")
                || !java.util.Arrays.equals(clipBytes, Base64.getDecoder().decode(dataUrl.substring(dataUrl.indexOf(',') + 1)))
                || !payload.at("/parameters/audio").isBoolean() || payload.at("/parameters/audio").asBoolean()
                || !BooleanNode.FALSE.equals(payload.at("/parameters/watermark"))
                || payload.at("/parameters/duration").asInt() != 4) {
            throw new AssertionError("Incorrect video edit supplier payload");
        }

        processor.splice(source, replacement, candidate, 4000, 8000);
        compareFrame(ffmpeg, source, "2", candidate, "2", "original prefix");
        compareFrame(ffmpeg, replacement, "1", candidate, "6", "new selected segment");
        compareFrame(ffmpeg, source, "10", candidate, "10", "original suffix");
        if (!audioHash(ffmpeg, source).equals(audioHash(ffmpeg, candidate))) {
            throw new AssertionError("Original audio changed");
        }
        processor.splice(source, replacement, candidate, 0, 4000);
        compareFrame(ffmpeg, replacement, "1", candidate, "2", "new opening segment");
        compareFrame(ffmpeg, source, "10", candidate, "10", "suffix when starting at zero");
        processor.splice(source, replacement, candidate, 8000, 12000);
        compareFrame(ffmpeg, source, "2", candidate, "2", "prefix when ending at final frame");
        compareFrame(ffmpeg, replacement, "1", candidate, "10", "new closing segment");

        verifyShortAndFrameRanges(ffmpeg, directory, processor, source, originalBytes);

        try {
            processor.extract(source, clip, 9000, 13000);
            throw new AssertionError("Out-of-bounds source accepted");
        } catch (IOException expected) { }

        if (processor.normalizeForDelivery(source, candidate, "4:3", "480P")
                || processor.normalizeForDelivery(source, candidate, "adaptive", "480P")) {
            throw new AssertionError("Native matching aspect was re-encoded");
        }
        if (!processor.normalizeForDelivery(source, candidate, "21:9", "480P")
                || processor.normalizeForDelivery(candidate, clip, "21:9", "480P")
                || !audioHash(ffmpeg, source).equals(audioHash(ffmpeg, candidate))) {
            throw new AssertionError("Video output ratio or soundtrack did not match");
        }
        verifyVideoPixel(ffmpeg, candidate, "2", false);
        verifyVideoPixel(ffmpeg, candidate, "(iw-2)/2", true);
        if (!processor.normalizeForDelivery(replacement, candidate, "9:16", "768P")
                || processor.normalizeForDelivery(candidate, clip, "9:16", "768P")) {
            throw new AssertionError("768P delivery did not preserve the requested aspect ratio");
        }
        System.out.println("Video segment processing and native Token Plan payload passed");
    }

    private static void verifyShortAndFrameRanges(String ffmpeg, Path directory, VideoSegmentProcessor processor,
            Path source, byte[] originalBytes) throws Exception {
        Path clip = directory.resolve("short-clip.mp4");
        Path replacement = directory.resolve("short-replacement.mp4");
        Path candidate = directory.resolve("short-candidate.mp4");
        Path fractional = directory.resolve("fractional-replacement.mp4");
        ffmpeg(ffmpeg, "-f", "lavfi", "-i", "color=c=yellow:s=320x240:r=30:d=2",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", replacement.toString());
        byte[] extracted = processor.extract(source, clip, 2000, 4000);
        var payload = new ObjectMapper().valueToTree(TokenPlanClient.videoEditPayload("wan3.0-video", "编辑视频1",
                Map.of("quality", "480P"), 2, extracted));
        if (payload.at("/parameters/duration").asInt() != 2 || !BooleanNode.FALSE.equals(payload.at("/parameters/watermark"))) {
            throw new AssertionError("Two-second interval or watermark policy was not preserved");
        }
        processor.splice(source, replacement, candidate, 2000, 4000);
        compareFrame(ffmpeg, source, "1.9", candidate, "1.9", "frame just before two-second edit");
        compareFrame(ffmpeg, replacement, "1", candidate, "3", "two-second edit");
        compareFrame(ffmpeg, source, "4.1", candidate, "4.1", "frame just after two-second edit");
        compareOutsideFrames(ffmpeg, source, candidate, 60, 120);
        if (!audioHash(ffmpeg, source).equals(audioHash(ffmpeg, candidate))) throw new AssertionError("Short-edit original audio changed");
        // 1-second edit uses a 2-second minimum supplier output and trims back to the 1-second window.
        processor.extract(source, clip, 2000, 3000);
        processor.splice(source, replacement, candidate, 2000, 3000);
        compareFrame(ffmpeg, source, "1.9", candidate, "1.9", "frame just before one-second edit");
        compareFrame(ffmpeg, replacement, "0.5", candidate, "2.5", "one-second edit");
        compareFrame(ffmpeg, source, "3.1", candidate, "3.1", "frame just after one-second edit");
        compareOutsideFrames(ffmpeg, source, candidate, 60, 90);
        if (!audioHash(ffmpeg, source).equals(audioHash(ffmpeg, candidate))) throw new AssertionError("One-second edit original audio changed");

        try {
            processor.splice(source, replacement, candidate, 4000, 8000);
            throw new AssertionError("A short replacement was stretched or accepted");
        } catch (IOException expected) { }
        ffmpeg(ffmpeg, "-f", "lavfi", "-i", "color=c=yellow:s=320x240:r=30:d=3",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", fractional.toString());
        try {
            processor.splice(source, fractional, candidate, 2000, 3000);
            throw new AssertionError("An unquoted third second beyond minimum 2s was accepted");
        } catch (IOException expected) { }
        try {
            processor.splice(source, fractional, candidate, 2000, 4000);
            throw new AssertionError("An unquoted extra second was accepted");
        } catch (IOException expected) { }
        // Model duration is whole seconds; the bounded extra tail is trimmed back to selected source frames.
        processor.extract(source, clip, 2033, 4267);
        processor.splice(source, fractional, candidate, 2033, 4267);
        compareFrame(ffmpeg, source, "1.9", candidate, "1.9", "prefix before fractional boundary");
        compareFrame(ffmpeg, fractional, "1", candidate, "3", "fractional frame edit");
        compareFrame(ffmpeg, source, "4.4", candidate, "4.4", "suffix after fractional boundary");
        compareOutsideFrames(ffmpeg, source, candidate, 61, 128);
        if (!audioHash(ffmpeg, source).equals(audioHash(ffmpeg, candidate))
                || !java.util.Arrays.equals(originalBytes, Files.readAllBytes(source))) {
            throw new AssertionError("Original file or audio was changed during editing");
        }
        var id = UUID.randomUUID();
        Path task = Files.createDirectory(directory.resolve(id.toString()));
        try {
            Files.copy(source, task.resolve("0"));
            var inspector = new VideoEditMedia(new ReleaseMediaStore(directory.toString()), ffmpeg);
            var oneSecond = inspector.select(id, 2000, 3000);
            if (oneSecond.startFrame() != 60 || oneSecond.endFrame() != 90 || oneSecond.startMs() != 2000
                    || oneSecond.endMs() != 3000) throw new AssertionError("One-second frame selection differs");
            var selection = inspector.select(id, 2033, 4267);
            if (selection.startFrame() != 61 || selection.endFrame() != 128 || selection.startMs() != 2033
                    || selection.endMs() != 4267 || selection.metadata().durationMs() != 12000
                    || selection.metadata().fps() != 30) throw new AssertionError("Authoritative frame inspection differs");
            try {
                inspector.select(id, 2000, 2500);
                throw new AssertionError("Sub-minimum selection accepted");
            } catch (IOException expected) { }
        } finally {
            Files.deleteIfExists(task.resolve("0"));
            Files.deleteIfExists(task);
        }
        var fractionalId = UUID.randomUUID();
        Path fractionalTask = Files.createDirectory(directory.resolve(fractionalId.toString()));
        try {
            ffmpeg(ffmpeg, "-f", "lavfi", "-i", "color=c=red:s=320x240:r=30000/1001:d=12.012",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", "-f", "mp4", fractionalTask.resolve("0").toString());
            var inspector = new VideoEditMedia(new ReleaseMediaStore(directory.toString()), ffmpeg);
            var minimum = inspector.select(fractionalId, 2000, 3000);
            var maximum = inspector.select(fractionalId, 0, 12000);
            if (minimum.endMs() - minimum.startMs() < 1000 || maximum.endMs() - maximum.startMs() > 12000
                    || minimum.endFrame() - minimum.startFrame() < 30 || maximum.endFrame() > 359) {
                throw new AssertionError("Fractional-fps selection escaped advertised duration limits");
            }
            processor.extract(fractionalTask.resolve("0"), clip, minimum.startMs(), minimum.endMs());
        } finally {
            Files.deleteIfExists(fractionalTask.resolve("0"));
            Files.deleteIfExists(fractionalTask);
        }
    }

    private static void compareOutsideFrames(String binary, Path source, Path candidate, int startFrame, int endFrame)
            throws Exception {
        byte[] original = ffmpeg(binary, "-i", source.toString(), "-map", "0:v:0", "-an", "-vf", "fps=30,scale=2:2",
                "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1");
        byte[] result = ffmpeg(binary, "-i", candidate.toString(), "-map", "0:v:0", "-an", "-vf", "fps=30,scale=2:2",
                "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1");
        if (original.length != result.length || original.length != 360 * 12) throw new AssertionError("Full movie frame count changed");
        for (int frame = 0; frame < 360; frame++) {
            if (frame >= startFrame && frame < endFrame) continue;
            for (int pixel = 0; pixel < 12; pixel++) {
                int offset = frame * 12 + pixel;
                if (Math.abs(Byte.toUnsignedInt(original[offset]) - Byte.toUnsignedInt(result[offset])) > 8) {
                    throw new AssertionError("Outside selection content changed at frame " + frame);
                }
            }
        }
    }

    private static void verifyVoiceDraftMedia(String ffmpeg, Path directory, Path source) throws Exception {
        var id = UUID.randomUUID();
        var task = Files.createDirectory(directory.resolve(id.toString()));
        var video = task.resolve("0");
        var poster = task.resolve("poster.jpg");
        try {
            Files.copy(source, video);
            var store = new ReleaseMediaStore(directory.toString());
            var draftMedia = new VideoVoiceDraftMedia(store, ffmpeg);
            int durationMs = draftMedia.durationMs(id);
            var visuals = draftMedia.visuals(id, durationMs);
            if (durationMs != 12_000 || !"VIDEO_FRAMES".equals(visuals.source())
                    || !visuals.frames().stream().map(VideoVoiceDraftMedia.Frame::timeMs).toList().equals(List.of(1_440, 6_000, 10_200))
                    || visuals.frames().stream().anyMatch(frame -> !frame.image().startsWith("data:image/jpeg;base64,"))) {
                throw new AssertionError("Voice draft must receive timestamped frames from the stored video");
            }
            new VideoPosterExtractor(ffmpeg).extract(video, poster);
            var unavailableDecoder = new VideoVoiceDraftMedia(store, directory.resolve("missing-ffmpeg").toString());
            var fallback = unavailableDecoder.visuals(id, durationMs);
            if (!"COVER".equals(fallback.source()) || fallback.frames().size() != 1 || fallback.frames().getFirst().timeMs() != -1) {
                throw new AssertionError("Voice draft must use the stored cover when frame decoding is unavailable");
            }
        } finally {
            Files.deleteIfExists(poster);
            Files.deleteIfExists(video);
            Files.deleteIfExists(task);
        }
    }

    private static void verifyVideoPixel(String binary, Path video, String x, boolean red) throws Exception {
        byte[] pixels = ffmpeg(binary, "-i", video.toString(), "-map", "0:v:0", "-frames:v", "1",
                "-vf", "crop=2:2:" + x + ":(ih-2)/2", "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1");
        int redLevel = Byte.toUnsignedInt(pixels[0]);
        if (red ? redLevel < 200 : redLevel > 10) throw new AssertionError("Video content or padding missing");
    }

    private static void verifyImageAspect(Path directory) throws Exception {
        Path source = directory.resolve("image.png");
        Path output = directory.resolve("portrait.png");
        var image = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(Color.RED);
            graphics.fillRect(0, 0, 100, 100);
            graphics.setColor(Color.BLUE);
            graphics.fillRect(0, 0, 100, 10);
            graphics.setColor(Color.GREEN);
            graphics.fillRect(0, 90, 100, 10);
        } finally {
            graphics.dispose();
        }
        ImageIO.write(image, "PNG", source.toFile());
        if (RegionImageTools.normalizeForDelivery(source, output, "1:1", "1K")
                || !RegionImageTools.normalizeForDelivery(source, output, "9:21", "1K")) {
            throw new AssertionError("Incorrect image pass-through or conversion");
        }
        var tall = ImageIO.read(output.toFile());
        if (tall.getWidth() != 648 || tall.getHeight() != 1512
                || tall.getRGB(324, 0) != Color.WHITE.getRGB()
                || tall.getRGB(324, 450) != Color.BLUE.getRGB()
                || tall.getRGB(324, 756) != Color.RED.getRGB()
                || tall.getRGB(324, 1060) != Color.GREEN.getRGB()) {
            throw new AssertionError("Image padding cropped or stretched content");
        }

        var jpeg = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(160, 90, BufferedImage.TYPE_INT_RGB), "JPEG", jpeg);
        byte[] encoded = jpeg.toByteArray();
        // EXIF orientation 6 rotates the landscape pixels a quarter-turn at display time.
        byte[] header = ByteBuffer.allocate(38).putShort((short) 0xffd8).putShort((short) 0xffe1).putShort((short) 34)
                .putInt(0x45786966).putShort((short) 0).putShort((short) 0x4d4d).putShort((short) 42).putInt(8)
                .putShort((short) 1).putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) 6)
                .putShort((short) 0).putInt(0).array();
        byte[] oriented = ByteBuffer.allocate(header.length + encoded.length - 2)
                .put(header).put(encoded, 2, encoded.length - 2).array();
        Path portraitSource = directory.resolve("portrait.jpg");
        Files.write(portraitSource, oriented);
        if (!"9:16".equals(RegionImageTools.displayAspect(oriented))
                || RegionImageTools.normalizeForDelivery(portraitSource, output, "9:16", "1K")) {
            throw new AssertionError("EXIF orientation was ignored");
        }
    }

    private static void compareFrame(String ffmpeg, Path first, String firstTime, Path second, String secondTime,
            String description) throws Exception {
        byte[] a = frame(ffmpeg, first, firstTime);
        byte[] b = frame(ffmpeg, second, secondTime);
        if (a.length != 12 || b.length != a.length) throw new AssertionError("Missing frame for " + description);
        for (int index = 0; index < a.length; index++) {
            if (Math.abs(Byte.toUnsignedInt(a[index]) - Byte.toUnsignedInt(b[index])) > 8) {
                throw new AssertionError("Different frame for " + description);
            }
        }
    }

    private static byte[] frame(String ffmpeg, Path video, String time) throws Exception {
        return ffmpeg(ffmpeg, "-ss", time, "-i", video.toString(), "-map", "0:v:0", "-frames:v", "1",
                "-vf", "scale=2:2", "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1");
    }

    private static String audioHash(String ffmpeg, Path video) throws Exception {
        return new String(ffmpeg(ffmpeg, "-i", video.toString(), "-map", "0:a:0", "-c:a", "pcm_s16le",
                "-f", "md5", "pipe:1"), StandardCharsets.US_ASCII);
    }

    private static byte[] ffmpeg(String binary, String... extra) throws Exception {
        List<String> args = new ArrayList<>(List.of(binary, "-y", "-nostdin", "-hide_banner", "-loglevel", "error"));
        args.addAll(List.of(extra));
        Process process = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        var output = new FutureTask<>(() -> {
            try (var input = process.getInputStream()) { return input.readAllBytes(); }
        });
        Thread.ofVirtual().start(output);
        try {
            if (!process.waitFor(20, TimeUnit.SECONDS) || process.exitValue() != 0) throw new IOException("FFmpeg fixture failed");
            return output.get(2, TimeUnit.SECONDS);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
            output.cancel(true);
        }
    }
}
