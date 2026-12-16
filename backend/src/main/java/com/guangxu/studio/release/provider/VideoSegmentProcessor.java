package com.guangxu.studio.release.provider;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release & worker")
final class VideoSegmentProcessor {
    static final long MAX_SOURCE_BYTES = 128 * 1024 * 1024;
    private static final int MAX_CLIP_BYTES = 5 * 1024 * 1024;
    private static final int MAX_CLIP_MS = VideoEditMedia.MAX_CLIP_MS;
    private static final int MIN_CLIP_MS = VideoEditMedia.MIN_CLIP_MS;
    private static final int MAX_ORIGINAL_MS = VideoEditMedia.MAX_SOURCE_MS;
    private static final Pattern DURATION = Pattern.compile("Duration: (\\d+):(\\d+):(\\d+\\.\\d+)");
    private static final Pattern VIDEO = Pattern.compile(
            "(?m)^\\h*Stream #0:(\\d+)(?:\\[[^\\r\\n]*?\\])?(?:\\([^\\r\\n]*?\\))?: Video: [^\\r\\n]*?\\b(\\d{2,5})x(\\d{2,5})\\b([^\\r\\n]*)");
    private static final Pattern MAPPED_VIDEO = Pattern.compile("(?m)^\\h*Stream #0:(\\d+) -> #0:0 ");
    private static final Pattern STREAM = Pattern.compile("(?m)^  Stream #0:\\d+");
    private static final Pattern AUDIO = Pattern.compile("(?m)^\\h*Stream #0:\\d+(?:\\[[^\\r\\n]*?\\])?(?:\\([^\\r\\n]*?\\))?: Audio: ");
    private static final Pattern SAMPLE_ASPECT = Pattern.compile("\\bSAR (\\d{1,5}):(\\d{1,5})\\b");
    private static final Pattern ROTATION = Pattern.compile("Display Matrix: rotation of (-?\\d+(?:\\.\\d+)?) degrees", Pattern.CASE_INSENSITIVE);
    private static final Pattern FPS = Pattern.compile("(?:^|, )(\\d+(?:\\.\\d+)?) fps\\b");
    private static final Pattern ASPECT = Pattern.compile("([1-9]\\d{0,3}):([1-9]\\d{0,3})");
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration TRIM_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration SPLICE_TIMEOUT = Duration.ofSeconds(70);
    private static final Duration NORMALIZE_TIMEOUT = Duration.ofSeconds(75);
    private static final List<String> LOCAL_MP4 = List.of("-threads", "2", "-protocol_whitelist", "file",
            "-f", "mov", "-enable_drefs", "0", "-use_absolute_path", "0");

    private final String ffmpeg;

    VideoSegmentProcessor(@Value("${STUDIO_VIDEO_EDIT_FFMPEG_BIN:ffmpeg}") String ffmpeg) {
        this.ffmpeg = ffmpeg;
    }

    boolean normalizeForDelivery(Path source, Path target, String ratio, String quality)
            throws IOException, InterruptedException {
        Video input = inspect(source);
        if ("adaptive".equals(ratio)) return false;
        var aspect = parseAspect(ratio);
        if (input.displayAspect().equals(aspect)) return false;

        FrameSize size = outputSize(aspect, quality);
        int width = size.width();
        int height = size.height();
        // FFmpeg auto-rotates the source first. `dar` then includes its rotation and pixel aspect ratio.
        String filter = "scale=w='max(2,trunc(min(" + width + "," + height + "*dar)/2)*2)'"
                + ":h='max(2,trunc(min(" + height + "," + width + "/dar)/2)*2)',setsar=1,"
                + "pad=" + width + ":" + height + ":(ow-iw)/2:(oh-ih)/2";
        var args = command("error");
        input(args, source);
        args.addAll(List.of("-map", "0:V:0", "-map", "0:a?", "-map_metadata", "0", "-map_chapters", "0", "-sn", "-dn",
                "-vf", filter, "-c:v", "libx264", "-preset", "fast", "-crf", "18", "-maxrate", "20M", "-bufsize", "40M",
                "-threads", "2", "-pix_fmt", "yuv420p",
                "-c:a", "copy", "-movflags", "+faststart+use_metadata_tags", "-fs", Long.toString(MAX_SOURCE_BYTES),
                "-f", "mp4", target.toAbsolutePath().normalize().toString()));
        run(args, NORMALIZE_TIMEOUT, false);

        Video result = inspect(target);
        if (result.width() != width || result.height() != height
                || !result.displayAspect().equals(Aspect.of(width, height))) {
            throw new IOException("Output video display ratio did not match requested frame");
        }
        validateLength(result, input.durationMs(), 120);
        return true;
    }

    private static Aspect parseAspect(String ratio) throws IOException {
        var match = ASPECT.matcher(ratio);
        if (!match.matches()) throw new IOException("Unknown video aspect ratio");
        int width = Integer.parseInt(match.group(1));
        int height = Integer.parseInt(match.group(2));
        if (Math.max(width, height) > 10 * Math.min(width, height)) throw new IOException("Video aspect ratio is out of range");
        return Aspect.of(width, height);
    }

    private static FrameSize outputSize(Aspect aspect, String quality) throws IOException {
        int budget = switch (quality) {
            case "480P" -> 854 * 480;
            case "720P" -> 1280 * 720;
            case "768P" -> 1366 * 768;
            case "1080P" -> 1920 * 1080;
            default -> throw new IOException("Unknown video resolution");
        };
        double scale = Math.min(4096.0 / Math.max(aspect.width(), aspect.height()),
                Math.sqrt((double) budget / (aspect.width() * aspect.height())));
        int multiplier = evenFloor(scale);
        // Custom reference ratios may have large coprime dimensions. Round to an even canvas near the pixel budget.
        if (multiplier == 0 || multiplier < scale * 0.96) {
            return new FrameSize(evenFloor(aspect.width() * scale), evenFloor(aspect.height() * scale));
        }
        return new FrameSize(Math.toIntExact(aspect.width() * multiplier), Math.toIntExact(aspect.height() * multiplier));
    }

    private static int evenFloor(double value) {
        return ((int) value / 2) * 2;
    }

    private record FrameSize(int width, int height) {}

    record Aspect(long width, long height) {
        static Aspect of(long width, long height) {
            long divisor = width;
            long remainder = height;
            while (remainder != 0) {
                long next = divisor % remainder;
                divisor = remainder;
                remainder = next;
            }
            return new Aspect(width / divisor, height / divisor);
        }
    }

    /** Crops the source before any supplier network request and excludes audio from the reference upload. */
    byte[] extract(Path source, Path clip, int startMs, int endMs) throws IOException, InterruptedException {
        Span span = selection(probe(source), startMs, endMs);
        var args = command("error");
        input(args, source);
        String filter = "fps=" + span.video().fps() + ",trim=start_frame=" + span.start()
                + ":end_frame=" + span.end() + ",setpts=PTS-STARTPTS,"
                + "scale='min(iw,1280)':'min(ih,1280)':force_original_aspect_ratio=decrease:force_divisible_by=2";
        args.addAll(List.of("-map", "0:V:0", "-an", "-sn", "-dn", "-vf", filter,
                "-map_metadata", "-1", "-map_chapters", "-1",
                "-c:v", "libx264", "-preset", "fast", "-crf", "20", "-maxrate", "2200k", "-bufsize", "3300k",
                "-threads", "2", "-pix_fmt", "yuv420p", "-movflags", "+faststart", "-fs",
                Integer.toString(MAX_CLIP_BYTES), "-f", "mp4", clip.toString()));
        run(args, TRIM_TIMEOUT, false);
        validateLength(probe(clip), span.lengthMs(), 80);
        try (var input = Files.newInputStream(clip, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_CLIP_BYTES + 1);
            if (bytes.length == 0 || bytes.length > MAX_CLIP_BYTES) throw new IOException("Selected clip exceeds upload bounds");
            return bytes;
        }
    }

    /** Builds a full-length candidate and stream-copies the original audio in its original timeline. */
    void splice(Path source, Path replacement, Path candidate, int startMs, int endMs)
            throws IOException, InterruptedException {
        Video video = probe(source);
        Span span = selection(video, startMs, endMs);
        Video edit = probe(replacement);
        // Models accept whole-second durations with a 2-second minimum. Sub-2s selections request
        // 2 seconds and trim back to the selected source frames; never stretch short outputs or accept over-long ones.
        int expectedSupplierMs = Math.max(2, (endMs - startMs + 999) / 1000) * 1000;
        if (edit.durationMs() < span.lengthMs() - 80 || edit.durationMs() > expectedSupplierMs + 120) {
            throw new IOException("Replacement clip duration is invalid");
        }
        var args = command("error");
        input(args, source);
        input(args, replacement);
        args.addAll(List.of("-filter_complex_threads", "2", "-filter_complex", spliceFilter(span),
                "-map", "[output]", "-map", "0:a?", "-map_metadata", "0", "-map_chapters", "0", "-sn", "-dn",
                "-c:v", "libx264", "-preset", "fast", "-crf", "18", "-threads", "2", "-c:a", "copy",
                "-movflags", "+faststart+use_metadata_tags", "-fs", Long.toString(MAX_SOURCE_BYTES), "-f", "mp4", candidate.toString()));
        run(args, SPLICE_TIMEOUT, false);
        validateLength(probe(candidate), video.durationMs(), 120);
    }

    private static String spliceFilter(Span span) {
        Video video = span.video();
        String format = "fps=" + video.fps() + ",setsar=1,format=yuv420p";
        boolean before = span.start() > 0;
        boolean after = span.end() < span.frames();
        var chain = new StringBuilder();
        if (before || after) {
            chain.append("[0:V:0]").append(format);
            if (before && after) chain.append(",split[beforeInput][afterInput];");
            else chain.append(before ? "[beforeInput];" : "[afterInput];");
        }
        if (before) chain.append("[beforeInput]trim=end_frame=").append(span.start()).append(",setpts=PTS-STARTPTS[before];");
        if (after) chain.append("[afterInput]trim=start_frame=").append(span.end()).append(":end_frame=")
                .append(span.frames()).append(",setpts=PTS-STARTPTS[after];");

        String size = video.width() + ":" + video.height();
        chain.append("[1:V:0]scale=").append(size).append(":force_original_aspect_ratio=decrease:force_divisible_by=2")
                .append(",pad=").append(size).append(":(ow-iw)/2:(oh-ih)/2,").append(format)
                .append(",tpad=stop_mode=clone:stop_duration=0.08,trim=end_frame=").append(span.end() - span.start())
                .append(",setpts=PTS-STARTPTS");
        int parts = 1 + (before ? 1 : 0) + (after ? 1 : 0);
        if (parts == 1) return chain.append("[output]").toString();
        return chain.append("[middle];").append(before ? "[before]" : "").append("[middle]")
                .append(after ? "[after]" : "").append("concat=n=").append(parts).append(":v=1:a=0[output]").toString();
    }

    private static Span selection(Video video, int startMs, int endMs) throws IOException {
        int duration = endMs - startMs;
        int frameTolerance = (int) Math.ceil(500 / video.fps());
        if (startMs < 0 || endMs <= startMs || endMs > video.durationMs() + 1 || duration < MIN_CLIP_MS - frameTolerance
                || duration > MAX_CLIP_MS + frameTolerance || video.durationMs() > MAX_ORIGINAL_MS) {
            throw new IOException("Selected range is outside the available video");
        }
        int frames = video.frameAt(video.durationMs());
        return new Span(video, video.frameAt(startMs), Math.min(video.frameAt(endMs), frames), frames);
    }

    private static void validateLength(Video output, int expectedMs, int toleranceMs) throws IOException {
        if (Math.abs(output.durationMs() - expectedMs) > toleranceMs) throw new IOException("Media duration did not match");
    }

    /**
     * Reads FFmpeg's stream summary without decoding a frame. This avoids requiring a separate ffprobe
     * binary and checks dimensions before handing uploaded provider results to the decoder.
     */
    Video probe(Path source) throws IOException, InterruptedException {
        Video video = inspect(source);
        if (video.width() % 2 != 0 || video.height() % 2 != 0 || video.fps() < 16 || video.fps() > 60) {
            throw new IOException("Video stream properties are outside editing bounds");
        }
        return video;
    }

    Video inspect(Path source) throws IOException, InterruptedException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                || Files.size(source) < 1 || Files.size(source) > MAX_SOURCE_BYTES) {
            throw new IOException("Expected a local bounded MP4 file");
        }
        var args = command("info");
        input(args, source);
        // The desktop poster build includes image2pipe. Discard the copied packet at the OS sink.
        String sink = File.separatorChar == '\\' ? "NUL" : "/dev/null";
        args.addAll(List.of("-map", "0:V:0", "-an", "-sn", "-dn", "-c:v", "copy", "-frames:v", "1",
                "-f", "image2pipe", sink));
        String summary = run(args, PROBE_TIMEOUT, true);
        var mapped = MAPPED_VIDEO.matcher(summary);
        int mappingStart = summary.indexOf("Stream mapping:");
        if (!mapped.find() || mappingStart < 0) throw new IOException("Missing video stream mapping");
        String input = summary.substring(0, mappingStart);
        var duration = DURATION.matcher(input);
        var video = VIDEO.matcher(input);
        boolean selected = false;
        while (video.find()) {
            if (video.group(1).equals(mapped.group(1))) {
                selected = true;
                break;
            }
        }
        if (!duration.find() || !selected) throw new IOException("Missing video duration or stream properties");
        double seconds = (Double.parseDouble(duration.group(1)) * 60 + Double.parseDouble(duration.group(2))) * 60
                + Double.parseDouble(duration.group(3));
        int width = Integer.parseInt(video.group(2));
        int height = Integer.parseInt(video.group(3));
        if (seconds <= 0 || seconds > 31 || width < 16 || height < 16 || width > 4096 || height > 4096
                || (long) width * height > 8_400_000) {
            throw new IOException("Video stream properties exceed supported bounds");
        }
        var frameRate = FPS.matcher(video.group(4));
        double fps = frameRate.find() ? Double.parseDouble(frameRate.group(1)) : 0;
        var sampleAspect = SAMPLE_ASPECT.matcher(video.group(4));
        int sarWidth = 1;
        int sarHeight = 1;
        if (sampleAspect.find()) {
            sarWidth = Integer.parseInt(sampleAspect.group(1));
            sarHeight = Integer.parseInt(sampleAspect.group(2));
            if (sarWidth == 0 || sarHeight == 0) throw new IOException("Invalid sample aspect ratio");
        }
        var nextStream = STREAM.matcher(input);
        int streamEnd = nextStream.find(video.end()) ? nextStream.start() : input.length();
        var rotation = ROTATION.matcher(input.substring(video.end(), streamEnd));
        boolean sideways = false;
        if (rotation.find()) {
            double degrees = Double.parseDouble(rotation.group(1));
            long turns = Math.round(degrees / 90);
            if (Math.abs(degrees - 90.0 * turns) > 0.1) throw new IOException("Unsupported video display rotation");
            sideways = turns % 2 != 0;
        }
        long displayWidth = (long) width * sarWidth;
        long displayHeight = (long) height * sarHeight;
        var aspect = sideways ? Aspect.of(displayHeight, displayWidth) : Aspect.of(displayWidth, displayHeight);
        return new Video((int) Math.round(seconds * 1000), width, height, fps, aspect, sideways, AUDIO.matcher(input).find());
    }

    List<String> command(String level) {
        return new ArrayList<>(List.of(ffmpeg, "-nostdin", "-hide_banner", "-y", "-loglevel", level,
                "-max_alloc", "67108864", "-filter_threads", "2"));
    }

    static void input(List<String> args, Path file) {
        args.addAll(LOCAL_MP4);
        args.addAll(List.of("-i", file.toAbsolutePath().normalize().toString()));
    }

    static String run(List<String> args, Duration timeout, boolean capture)
            throws IOException, InterruptedException {
        var builder = new ProcessBuilder(args).redirectErrorStream(true);
        if (!capture) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process process;
        try {
            process = builder.start();
        } catch (IOException unavailable) {
            throw new UnavailableException(unavailable);
        }
        FutureTask<String> output = null;
        try {
            process.getOutputStream().close();
            if (capture) {
                output = new FutureTask<>(() -> {
                    try (var stream = process.getInputStream()) {
                        byte[] summary = stream.readNBytes(64 * 1024);
                        stream.transferTo(java.io.OutputStream.nullOutputStream());
                        return new String(summary, StandardCharsets.UTF_8);
                    }
                });
                Thread.ofVirtual().start(output);
            }
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
                throw new IOException("FFmpeg could not process video media");
            }
            return output == null ? "" : output.get(1, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException unavailable) {
            throw new IOException("FFmpeg metadata unavailable", unavailable);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                try {
                    process.waitFor(250, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (output != null) output.cancel(true);
        }
    }

    record Video(int durationMs, int width, int height, double fps, Aspect displayAspect, boolean sideways, boolean hasAudio) {
        int frameAt(int milliseconds) { return (int) Math.round(milliseconds * fps / 1000); }
    }

    private record Span(Video video, int start, int end, int frames) {
        int lengthMs() { return (int) Math.round((end - start) * 1000 / video.fps()); }
    }

    static final class UnavailableException extends IOException {
        private UnavailableException(IOException cause) { super("Video editing FFmpeg is unavailable", cause); }
    }
}
