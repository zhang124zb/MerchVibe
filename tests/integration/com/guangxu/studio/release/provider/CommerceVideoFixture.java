package com.guangxu.studio.release.provider;

import com.guangxu.studio.release.core.ReleaseAudioAssetStore.Asset;
import com.guangxu.studio.release.core.ReleaseAudioAssetStore.Cue;
import java.awt.Color;
import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;

/** Tests actual encoded outputs, including caption timing, PNG alpha, and native audio plus music. */
public final class CommerceVideoFixture {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected FFmpeg executable and fixture directory");
        Path directory = Files.createTempDirectory(Path.of(args[1]), "commerce-fixture-");
        try {
            verify(args[0], directory);
        } finally {
            try (var files = Files.newDirectoryStream(directory)) {
                for (Path file : files) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(directory);
        }
    }

    private static void verify(String binary, Path directory) throws Exception {
        VideoSegmentProcessor transcode = new VideoSegmentProcessor(binary);
        CommerceVideoRenderer renderer = new CommerceVideoRenderer(transcode, "");
        Path landscape = directory.resolve("landscape.mp4");
        Path portrait = directory.resolve("portrait.mp4");
        Path result = directory.resolve("final.mp4");
        fixtureVideo(transcode, landscape, "640x360", false);
        fixtureVideo(transcode, portrait, "360x640", true);

        boolean chineseFont = Arrays.stream(GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts())
                .anyMatch(font -> font.canDisplayUpTo("便携示例冷暖随行放心品牌") == -1);
        byte[] logo = logo();
        var captions = chineseFont ? List.of("便携{}\\示例", "冷暖随行") : List.of("Portable {}\\ design", "Hot and cold");
        var landscapeOptions = CommerceVideoRenderer.Options.from(Map.of("captions", captions,
                "captionStyle", "CALLOUT", "logoImageId", "fixture-logo", "logoPosition", "TOP_RIGHT", "logoSize", "SMALL"));
        renderer.render(landscape, result, landscapeOptions, logo);
        VideoSegmentProcessor.Video landscapeResult = transcode.inspect(result);
        if (landscapeResult.hasAudio() || landscapeResult.width() != 640 || landscapeResult.height() != 360) {
            throw new AssertionError("Landscape dimensions or silence changed");
        }
        var start = frame(transcode, result, directory, "1.0");
        var end = frame(transcode, result, directory, "3.0");
        var source = frame(transcode, landscape, directory, "1.0");
        if (closeColor(start.getRGB(566, 42), source.getRGB(566, 42))
                || !closeColor(start.getRGB(596, 42), source.getRGB(596, 42))) {
            throw new AssertionError("Logo overlay or alpha did not survive the video encoder");
        }
        int changed = 0;
        for (int y = 255; y < 320; y++) {
            for (int x = 120; x < 520; x++) {
                if (!closeColor(start.getRGB(x, y), end.getRGB(x, y))) changed++;
            }
        }
        if (changed < 100) throw new AssertionError("Timed captions did not change in the encoded video");

        String longBrand = chineseFont ? "示例品牌".repeat(4) + "示例" : "W".repeat(18);
        var portraitOptions = CommerceVideoRenderer.Options.from(Map.of("captions", List.of(chineseFont ? "放心携带" : "Carry with ease"),
                "captionStyle", "BRAND", "brandText", longBrand, "logoPosition", "BOTTOM_LEFT",
                "logoSize", "SMALL", "musicTrack", "WARM"));
        renderer.render(portrait, result, portraitOptions, null);
        var portraitResult = transcode.inspect(result);
        if (!portraitResult.hasAudio() || portraitResult.width() != 360 || portraitResult.height() != 640) {
            throw new AssertionError("Portrait dimensions or audio missing from the composed video");
        }
        if (audioHash(transcode, portrait).equals(audioHash(transcode, result))) {
            throw new AssertionError("Background music was not mixed");
        }
        var musicOnly = CommerceVideoRenderer.Options.from(Map.of("musicTrack", "TECH"));
        renderer.render(landscape, result, musicOnly, null);
        if (!transcode.inspect(result).hasAudio()) throw new AssertionError("Silent video did not acquire a music track");
        verifyVoiceAndMusic(transcode, renderer, portrait, result, directory);
        try (var files = Files.newDirectoryStream(directory, ".commerce-stage-*")) {
            if (files.iterator().hasNext()) throw new AssertionError("Compositor left temporary inputs behind");
        }
        verifyStoredDelivery(landscape, result, directory);
        System.out.println("Commercial captions (" + (chineseFont ? "Chinese" : "ASCII") + "), transparent logo, "
                + "portrait/landscape dimensions, recoverable delivery, uploaded music and synced voiceover passed");
    }

    private static void verifyVoiceAndMusic(VideoSegmentProcessor transcode, CommerceVideoRenderer renderer,
            Path source, Path result, Path directory) throws Exception {
        byte[] musicBytes = tone(transcode, directory.resolve("music.wav"), 320, "1.2", 0);
        byte[] voiceBytes = tone(transcode, directory.resolve("voice.wav"), 820, "2", 400);
        var music = new Asset(UUID.randomUUID(), "audio/wav", musicBytes, 1_200, List.of());
        var voice = new Asset(UUID.randomUUID(), "audio/wav", voiceBytes, 2_400,
                List.of(new Cue("Approved voiceover", 400, 1_200), new Cue("Second line", 1_450, 2_300)));
        var options = CommerceVideoRenderer.Options.from(Map.of("captions", List.of("Existing caption")));
        renderer.render(source, result, options, null, new CommerceVideoRenderer.Audio(music, voice, true));
        var output = transcode.inspect(result);
        if (!output.hasAudio() || output.width() != 360 || output.height() != 640
                || Math.abs(output.durationMs() - 4_000) > 100) {
            throw new AssertionError("Audio skills changed the source video geometry or length");
        }
        var speaking = frame(transcode, result, directory, "0.8");
        var paused = frame(transcode, result, directory, "1.35");
        int changed = 0;
        for (int y = 480; y < 575; y++) {
            for (int x = 45; x < 315; x++) {
                if (!closeColor(speaking.getRGB(x, y), paused.getRGB(x, y))) changed++;
            }
        }
        if (changed < 100) throw new AssertionError("Confirmed subtitle was absent during its specified time");

        Path decoded = directory.resolve("mix.pcm");
        var args = transcode.command("error");
        VideoSegmentProcessor.input(args, result);
        args.addAll(List.of("-map", "0:a:0", "-ac", "1", "-ar", "48000", "-codec:a", "pcm_s16le", "-f", "s16le", decoded.toString()));
        VideoSegmentProcessor.run(args, Duration.ofSeconds(10), false);
        var samples = ByteBuffer.wrap(Files.readAllBytes(decoded)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        double voiceAmplitude = amplitude(samples, 820, 700);
        double musicUnderVoice = amplitude(samples, 320, 700);
        double musicAfterVoice = amplitude(samples, 320, 2_950);
        if (voiceAmplitude < 1_000 || musicAfterVoice < 200 || musicUnderVoice >= musicAfterVoice * 0.75
                || amplitude(samples, 440, 700) > 40) {
            throw new AssertionError("Voiceover, music ducking or the original audio mute did not survive encoding");
        }
        try {
            renderer.render(source, result, options, null,
                    new CommerceVideoRenderer.Audio(null, new Asset(voice.id(), voice.contentType(),
                            voice.bytes(), 4_100, voice.cues()), false));
            throw new AssertionError("Overlong voiceover was silently truncated");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("exceed the video bounds")) throw expected;
        }
    }

    private static byte[] tone(VideoSegmentProcessor transcode, Path path, int frequency, String seconds, int delay)
            throws IOException, InterruptedException {
        var args = transcode.command("error");
        args.addAll(List.of("-f", "lavfi", "-i", "sine=frequency=" + frequency + ":sample_rate=48000:duration=" + seconds,
                "-af", "adelay=" + delay + ":all=1", "-codec:a", "pcm_s16le", path.toString()));
        VideoSegmentProcessor.run(args, Duration.ofSeconds(10), false);
        return Files.readAllBytes(path);
    }

    private static double amplitude(java.nio.ShortBuffer samples, int frequency, int startMs) {
        double real = 0;
        double imaginary = 0;
        int offset = startMs * 48;
        int count = 4_800;
        for (int i = 0; i < count; i++) {
            double position = frequency * i * 2 * Math.PI / 48_000;
            short sample = samples.get(offset + i);
            real += sample * Math.cos(position);
            imaginary += sample * Math.sin(position);
        }
        return 2 * Math.hypot(real, imaginary) / count;
    }

    private static void verifyStoredDelivery(Path source, Path result, Path directory) throws IOException {
        Path mediaRoot = Files.createDirectory(directory.resolve("media"));
        ReleaseMediaStore media = new ReleaseMediaStore(mediaRoot.toString());
        UUID job = UUID.randomUUID();
        try {
            Path sourceStage = media.stage(job);
            Files.copy(source, sourceStage, StandardCopyOption.REPLACE_EXISTING);
            Path retained = media.storeCommerceSource(job, sourceStage, true);
            if (!retained.equals(media.commerceSource(job, true)) || media.commerceResultStored(job, true)) {
                throw new AssertionError("Original video was not recoverable before settlement");
            }
            Path jobDirectory = retained.getParent();
            Path stale = Files.createFile(jobDirectory.resolve(".commerce-stage-stale.png"));
            Files.setLastModifiedTime(stale, FileTime.from(Instant.now().minus(Duration.ofMinutes(4))));
            Path finalStage = media.stage(job);
            Files.copy(result, finalStage, StandardCopyOption.REPLACE_EXISTING);
            media.sweepCommerceStages(job);
            if (Files.exists(stale) || !Files.exists(finalStage)) throw new AssertionError("Incorrect stage cleanup");
            media.publish(job, finalStage, true);
            if (!media.commerceResultStored(job, true) || !retained.equals(media.commerceSource(job, true))) {
                throw new AssertionError("Both private original and finished MP4 must survive a lease restart");
            }
        } finally {
            media.removePublished(job);
            Files.delete(mediaRoot);
        }
    }

    private static byte[] logo() throws IOException {
        var image = new BufferedImage(60, 40, BufferedImage.TYPE_INT_ARGB);
        var drawing = image.createGraphics();
        try {
            drawing.setColor(Color.MAGENTA);
            drawing.fillRect(0, 0, 30, 40);
        } finally {
            drawing.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    private static void fixtureVideo(VideoSegmentProcessor transcode, Path path, String size, boolean audio)
            throws IOException, InterruptedException {
        var args = transcode.command("error");
        args.addAll(List.of("-f", "lavfi", "-i", "color=c=0x202833:s=" + size + ":r=30:d=4"));
        if (audio) args.addAll(List.of("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=4", "-c:a", "aac"));
        args.addAll(List.of("-c:v", "libx264", "-pix_fmt", "yuv420p", path.toString()));
        VideoSegmentProcessor.run(args, Duration.ofSeconds(12), false);
    }

    private static BufferedImage frame(VideoSegmentProcessor transcode, Path video, Path directory, String seconds)
            throws IOException, InterruptedException {
        Path frame = directory.resolve("frame.png");
        var args = transcode.command("error");
        args.addAll(List.of("-ss", seconds));
        VideoSegmentProcessor.input(args, video);
        args.addAll(List.of("-map", "0:V:0", "-frames:v", "1", "-threads", "1", "-update", "1", frame.toString()));
        VideoSegmentProcessor.run(args, Duration.ofSeconds(10), false);
        return ImageIO.read(frame.toFile());
    }

    private static String audioHash(VideoSegmentProcessor transcode, Path video) throws IOException, InterruptedException {
        var args = transcode.command("error");
        VideoSegmentProcessor.input(args, video);
        args.addAll(List.of("-map", "0:a:0", "-codec:a", "pcm_s16le", "-f", "md5", "-"));
        return VideoSegmentProcessor.run(args, Duration.ofSeconds(10), true);
    }

    private static boolean closeColor(int first, int second) {
        return Arrays.stream(new int[]{0, 8, 16})
                .allMatch(shift -> Math.abs(((first >>> shift) & 255) - ((second >>> shift) & 255)) < 24);
    }
}
