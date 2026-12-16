package com.guangxu.studio.release.provider;

import com.guangxu.studio.release.core.ReleaseAudioAssetStore.Asset;
import com.guangxu.studio.release.core.ReleaseAudioAssetStore.Cue;
import com.guangxu.studio.release.provider.CommerceArtwork.Brand;
import com.guangxu.studio.release.provider.CommerceArtwork.Style;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** Composes local caption, brand and music layers without evaluating user text as FFmpeg syntax. */
@Component
@Profile("release & worker")
final class CommerceVideoRenderer {
    private static final Pattern VIDEO_ENCODER = Pattern.compile("(?m)^\\h*V\\S*\\h+libx264\\h+");
    private static final Pattern AUDIO_ENCODER = Pattern.compile("(?m)^\\h*A\\S*\\h+aac\\h+");
    private static final Pattern OVERLAY = Pattern.compile("(?m)^\\h*[A-Z.]+\\h+overlay\\h+");
    private static final Pattern MIXER = Pattern.compile("(?m)^\\h*[A-Z.]+\\h+amix\\h+");
    private static final Pattern DUCKING = Pattern.compile("(?m)^\\h*[A-Z.]+\\h+sidechaincompress\\h+");
    private static final String AUDIO_FORMAT = "aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo";
    private static final int MAX_VOICE_CUES = 60;

    private final VideoSegmentProcessor ffmpeg;
    private final String configuredFont;
    private boolean capabilitiesVerified;
    private boolean supportsDucking;

    CommerceVideoRenderer(VideoSegmentProcessor ffmpeg, @Value("${STUDIO_COMMERCE_FONT:}") String configuredFont) {
        this.ffmpeg = ffmpeg;
        this.configuredFont = configuredFont;
    }

    void checkReady(Options options, byte[] logo) throws IOException, InterruptedException {
        checkReady(options, logo, Audio.NONE);
        if (!options.textToRender().isEmpty()) CommerceArtwork.fontFor(options.textToRender(), configuredFont);
    }

    private void checkReady(Options options, byte[] logo, Audio audio) throws IOException, InterruptedException {
        verifyCapabilities();
        if (audio.voice() != null && (audio.music() != null || options.music() != null) && !supportsDucking) {
            throw new IOException("FFmpeg installation does not support voiceover mixing");
        }
        if (options.brand().uploaded()) CommerceArtwork.checkLogo(logo);
        if (audio.music() != null && options.music() != null) throw new IOException("Choose one soundtrack");
        if (options.music() != null && !options.music().exists()) throw new IOException("Commerce music is unavailable");
    }

    private synchronized void verifyCapabilities() throws IOException, InterruptedException {
        if (capabilitiesVerified) return;
        List<String> args = ffmpeg.command("error");
        args.add("-encoders");
        String encoders = VideoSegmentProcessor.run(args, Duration.ofSeconds(5), true);
        args.set(args.size() - 1, "-filters");
        String filters = VideoSegmentProcessor.run(args, Duration.ofSeconds(5), true);
        if (!VIDEO_ENCODER.matcher(encoders).find() || !AUDIO_ENCODER.matcher(encoders).find()
                || !OVERLAY.matcher(filters).find() || !MIXER.matcher(filters).find()) {
            throw new IOException("FFmpeg installation does not support commerce video");
        }
        supportsDucking = DUCKING.matcher(filters).find();
        capabilitiesVerified = true;
    }

    void render(Path source, Path target, Options options, byte[] logo) throws IOException, InterruptedException {
        render(source, target, options, logo, Audio.NONE);
    }

    void render(Path source, Path target, Options options, byte[] logo, Audio audio) throws IOException, InterruptedException {
        checkReady(options, logo, audio);
        VideoSegmentProcessor.Video original = ffmpeg.inspect(source);
        List<Cue> cues = voiceCues(audio.voice(), original.durationMs());
        int inputWidth = original.sideways() ? original.height() : original.width();
        int inputHeight = original.sideways() ? original.width() : original.height();
        double ratio = original.displayAspect().width() / (double) original.displayAspect().height();
        Frame frame = new Frame(even(Math.min(inputWidth, inputHeight * ratio)),
                even(Math.min(inputHeight, inputWidth / ratio)));
        if (frame.width() < 16 || frame.height() < 16) throw new IOException("Commerce video canvas is too small");

        List<Path> temporary = new ArrayList<>();
        try {
            List<Layer> layers = artwork(options, logo, cues, frame, original.durationMs(), target.getParent(), temporary);
            List<String> args = ffmpeg.command("error");
            VideoSegmentProcessor.input(args, source);
            for (Layer layer : layers) {
                args.addAll(List.of("-protocol_whitelist", "file", "-threads", "1", "-f", "png_pipe", "-i", path(layer.file())));
            }
            List<String> filters = new ArrayList<>();
            String video = "0:V:0";
            if (!layers.isEmpty()) {
                filters.add("[0:V:0]scale=" + frame.width() + ":" + frame.height() + ",setsar=1[canvas]");
                video = "canvas";
                for (int index = 0; index < layers.size(); index++) {
                    Layer layer = layers.get(index);
                    String timing = layer.startMs() >= 0
                            ? ":enable='gte(t," + seconds(layer.startMs()) + ")*lt(t," + seconds(layer.endMs()) + ")'" : "";
                    String next = "canvas" + index;
                    filters.add("[" + video + "][" + (index + 1) + ":v:0]overlay=x=" + layer.x() + ":y=" + layer.y()
                            + ":repeatlast=1:format=auto" + timing + "[" + next + "]");
                    video = next;
                }
            }
            String audioStream = composeAudio(options, original, audio, args, filters, layers.size() + 1,
                    target.getParent(), temporary);
            if (!filters.isEmpty()) args.addAll(List.of("-filter_complex_threads", "2", "-filter_complex", String.join(";", filters)));
            args.addAll(List.of("-map", layers.isEmpty() ? video : "[" + video + "]"));
            if (audioStream != null) args.addAll(List.of("-map", audioStream));
            if (layers.isEmpty()) {
                args.addAll(List.of("-c:v", "copy"));
            } else {
                args.addAll(List.of("-c:v", "libx264", "-preset", "fast", "-crf", "19", "-pix_fmt", "yuv420p",
                        "-threads", "2", "-maxrate", "20M", "-bufsize", "40M"));
            }
            if (audioStream != null) {
                if (audioStream.startsWith("[")) args.addAll(List.of("-c:a", "aac", "-b:a", "128k"));
                else args.addAll(List.of("-c:a", "copy"));
            }
            args.addAll(List.of("-map_metadata", "0", "-map_chapters", "0",
                    "-sn", "-dn", "-movflags", "+faststart+use_metadata_tags", "-fs",
                    Long.toString(VideoSegmentProcessor.MAX_SOURCE_BYTES), "-f", "mp4", path(target)));
            VideoSegmentProcessor.run(args, Duration.ofSeconds(100), false);
            VideoSegmentProcessor.Video rendered = ffmpeg.inspect(target);
            if (Math.abs(rendered.durationMs() - original.durationMs()) > 150
                    || (!layers.isEmpty() && (rendered.width() != frame.width() || rendered.height() != frame.height()))
                    || rendered.hasAudio() != (audioStream != null)) {
                throw new IOException("Video composition output did not match the source");
            }
        } finally {
            for (Path file : temporary) Files.deleteIfExists(file);
        }
    }

    private static List<Cue> voiceCues(Asset voice, int videoDuration) throws IOException {
        if (voice == null) return List.of();
        List<Cue> cues = voice.cues();
        if (voice.durationMs() <= 0 || voice.durationMs() > videoDuration || cues.isEmpty() || cues.size() > MAX_VOICE_CUES) {
            throw new IOException("Voiceover or subtitles exceed the video bounds");
        }
        int previousEnd = 0;
        for (Cue cue : cues) {
            if (cue.startMs() < previousEnd || cue.endMs() <= cue.startMs() || cue.endMs() > voice.durationMs()
                    || cue.text() == null || cue.text().isBlank()) {
                throw new IOException("Voiceover subtitle timing is invalid");
            }
            previousEnd = cue.endMs();
        }
        return cues;
    }

    private static String composeAudio(Options options, VideoSegmentProcessor.Video video, Audio audio, List<String> args,
            List<String> filters, int inputIndex, Path directory, List<Path> temporary) throws IOException {
        boolean preserveOriginal = video.hasAudio() && !audio.muteOriginal();
        boolean hasMusic = options.music() != null || audio.music() != null;
        boolean hasVoice = audio.voice() != null;
        if (!hasMusic && !hasVoice) return preserveOriginal ? "0:a:0" : null;

        List<String> tracks = new ArrayList<>();
        String duration = seconds(video.durationMs());
        if (preserveOriginal) {
            filters.add("[0:a:0]aresample=48000:async=1:first_pts=0," + AUDIO_FORMAT + ",apad,atrim=end=" + duration
                    + (hasVoice ? ",volume=0.25" : "") + "[nativeAudio]");
            tracks.add("[nativeAudio]");
        }
        if (hasMusic) {
            Path music;
            String format;
            if (options.music() != null) {
                format = "mp3";
                music = rememberTemp(directory, ".mp3", temporary);
                try (var bytes = options.music().getInputStream()) {
                    Files.copy(bytes, music, StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                format = audioFormat(audio.music());
                music = writeAudio(audio.music(), format, directory, temporary);
            }
            args.addAll(List.of("-protocol_whitelist", "file", "-stream_loop", "-1", "-f", format, "-i", path(music)));
            int fade = Math.min(video.durationMs() / 4, 600);
            filters.add("[" + inputIndex++ + ":a:0]" + AUDIO_FORMAT + ",atrim=end=" + duration
                    + ",asetpts=PTS-STARTPTS,volume=" + (preserveOriginal ? "0.16" : "0.40") + ",afade=t=in:d=" + seconds(fade)
                    + ",afade=t=out:st=" + seconds(video.durationMs() - fade) + ":d=" + seconds(fade) + "[music]");
            tracks.add(hasVoice ? "[duckedMusic]" : "[music]");
        }
        if (hasVoice) {
            String format = audioFormat(audio.voice());
            Path voice = writeAudio(audio.voice(), format, directory, temporary);
            args.addAll(List.of("-protocol_whitelist", "file", "-f", format, "-i", path(voice)));
            filters.add("[" + inputIndex + ":a:0]" + AUDIO_FORMAT + ",asetpts=PTS-STARTPTS,apad,atrim=end=" + duration
                    + (hasMusic ? ",asplit=2[voice][speech]" : "[voice]"));
            if (hasMusic) {
                filters.add("[music][speech]sidechaincompress=threshold=0.035:ratio=8:attack=15:release=300[duckedMusic]");
            }
            tracks.add("[voice]");
        }
        if (tracks.size() == 1) return tracks.getFirst();
        filters.add(String.join("", tracks) + "amix=inputs=" + tracks.size()
                + ":duration=longest:normalize=0,alimiter=limit=0.96:level=false:latency=true[finalAudio]");
        return "[finalAudio]";
    }

    private static String audioFormat(Asset asset) throws IOException {
        return switch (asset.contentType()) {
            case "audio/mpeg" -> "mp3";
            case "audio/wav" -> "wav";
            default -> throw new IOException("Unsupported audio asset format");
        };
    }

    private static Path writeAudio(Asset asset, String format, Path directory, List<Path> temporary) throws IOException {
        Path file = rememberTemp(directory, "." + format, temporary);
        Files.write(file, asset.bytes());
        return file;
    }

    private List<Layer> artwork(Options options, byte[] logo, List<Cue> cues, Frame frame, int duration,
            Path directory, List<Path> temporary) throws IOException {
        String text = options.textToRender() + String.join("", cues.stream().map(Cue::text).toList());
        Font font = text.isEmpty() ? null : CommerceArtwork.fontFor(text, configuredFont);
        int unit = Math.min(frame.width(), frame.height());
        int marginX = frame.width() * 6 / 100;
        int marginY = frame.height() * 8 / 100;
        int bottom = frame.height() * 12 / 100;
        List<Layer> layers = new ArrayList<>();
        BufferedImage brand = CommerceArtwork.brandArtwork(options.brand(), font, logo, frame.width(), frame.height());
        if (brand != null) {
            int x = options.brand().position().right ? frame.width() - marginX - brand.getWidth() : marginX;
            int y = options.brand().position().bottom ? frame.height() - bottom - brand.getHeight() : marginY;
            layers.add(new Layer(writeArtwork(brand, directory, temporary), x, y, -1, -1));
            if (options.brand().position().bottom) bottom += brand.getHeight() + Math.max(4, unit * 2 / 100);
        }
        int count = options.captions().size();
        for (int index = 0; index < count; index++) {
            BufferedImage caption = CommerceArtwork.textArtwork(options.captions().get(index), font, Math.max(12, unit * 6 / 100),
                    frame.width() * 84 / 100, 2, options.style());
            int x = (frame.width() - caption.getWidth()) / 2;
            int y = cues.isEmpty() ? frame.height() - bottom - caption.getHeight()
                    : marginY + (brand != null && !options.brand().position().bottom ? brand.getHeight() + 6 : 0);
            if (y < marginY || y + caption.getHeight() > frame.height() - marginY) {
                caption.flush();
                throw new IOException("Commerce video artwork does not fit");
            }
            layers.add(new Layer(writeArtwork(caption, directory, temporary), x, y, duration * index / count,
                    duration * (index + 1) / count));
        }
        for (Cue cue : cues) {
            BufferedImage caption = CommerceArtwork.textArtwork(cue.text(), font, Math.max(12, unit * 5 / 100),
                    frame.width() * 84 / 100, 2, Style.OUTLINE);
            int x = (frame.width() - caption.getWidth()) / 2;
            int y = frame.height() - bottom - caption.getHeight();
            if (y < marginY) {
                caption.flush();
                throw new IOException("Voiceover subtitle does not fit the canvas");
            }
            layers.add(new Layer(writeArtwork(caption, directory, temporary), x, y, cue.startMs(), cue.endMs()));
        }
        return layers;
    }

    private static Path writeArtwork(BufferedImage artwork, Path directory, List<Path> temporary) throws IOException {
        Path file = rememberTemp(directory, ".png", temporary);
        try {
            if (!ImageIO.write(artwork, "png", file.toFile())) throw new IOException("PNG rendering unavailable");
            return file;
        } finally {
            artwork.flush();
        }
    }

    private static Path rememberTemp(Path directory, String extension, List<Path> temporary) throws IOException {
        Path file = Files.createTempFile(directory, ".commerce-stage-", extension);
        temporary.add(file);
        return file;
    }

    private static int even(double value) { return (int) (value + 0.000001) / 2 * 2; }
    private static String seconds(int milliseconds) { return String.format(Locale.ROOT, "%.3f", milliseconds / 1000.0); }
    private static String path(Path file) { return file.toAbsolutePath().normalize().toString(); }

    private record Frame(int width, int height) {}
    private record Layer(Path file, int x, int y, int startMs, int endMs) {}
    record Audio(Asset music, Asset voice, boolean muteOriginal) {
        static final Audio NONE = new Audio(null, null, false);
    }
    record Options(List<String> captions, Style style, Brand brand, ClassPathResource music) {
        String textToRender() {
            return String.join("", captions) + (brand.text() == null ? "" : brand.text());
        }

        static Options from(Object value) throws IOException {
            if (!(value instanceof Map<?, ?> fields)) throw new IOException("Expected validated commerce options");
            List<String> captions = new ArrayList<>();
            if (fields.get("captions") instanceof List<?> values) {
                for (Object item : values) {
                    if (!(item instanceof String line)) throw new IOException("Invalid commerce caption");
                    captions.add(line);
                }
            }
            try {
                Style style = fields.get("captionStyle") instanceof String name ? Style.valueOf(name) : Style.OUTLINE;
                ClassPathResource music = null;
                if (fields.get("musicTrack") instanceof String track) {
                    String file = switch (track) {
                        case "BRIGHT" -> "bright";
                        case "TECH" -> "tech";
                        case "PREMIUM" -> "premium";
                        case "WARM" -> "warm";
                        default -> throw new IOException("Invalid commerce music track");
                    };
                    music = new ClassPathResource("commerce-music/" + file + ".mp3");
                }
                return new Options(List.copyOf(captions), style, Brand.from(fields), music);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid commerce appearance settings", invalid);
            }
        }
    }
}
