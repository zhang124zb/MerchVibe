package com.guangxu.studio.release.provider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release & user-api")
public class AudioMediaProbe {
    private static final int MAX_MS = 600_000;
    private static final Pattern DECODED_TIME = Pattern.compile("(?m)^out_time_us=([0-9]+)\\r?$");
    private final String ffmpeg;

    public AudioMediaProbe(@Value("${STUDIO_VIDEO_EDIT_FFMPEG_BIN:${STUDIO_FFMPEG_BIN:ffmpeg}}") String ffmpeg) {
        this.ffmpeg = ffmpeg;
    }

    public record Audio(String contentType, int durationMs) {}

    public Audio uploadedMusic(byte[] bytes) throws IOException, InterruptedException {
        boolean wav = bytes.length >= 12 && starts(bytes, 0, "RIFF") && starts(bytes, 8, "WAVE");
        boolean mp3 = bytes.length >= 4 && (starts(bytes, 0, "ID3")
            || (Byte.toUnsignedInt(bytes[0]) == 0xff && (Byte.toUnsignedInt(bytes[1]) & 0xe0) == 0xe0));
        if (!wav && !mp3) throw new IOException("Unsupported audio container");
        String format = wav ? "wav" : "mp3";
        Path temp = Files.createTempFile("merchvibe-audio-upload-", "." + format);
        try {
            Files.write(temp, bytes);
            String output = VideoSegmentProcessor.run(List.of(ffmpeg, "-hide_banner", "-nostdin", "-v", "error", "-xerror",
                "-stats_period", "60", "-progress", "pipe:1", "-protocol_whitelist", "file", "-f", format,
                "-i", temp.toAbsolutePath().toString(), "-map", "0:a:0", "-vn", "-sn", "-dn", "-t", "601",
                "-f", "null", "-"), Duration.ofSeconds(18), true);
            var times = DECODED_TIME.matcher(output);
            long decoded = 0;
            while (times.find()) decoded = Math.max(decoded, Long.parseLong(times.group(1)));
            long ms = (decoded + 999) / 1000;
            if (ms < 1 || ms > MAX_MS) throw new IOException("Unsupported audio duration");
            return new Audio(wav ? "audio/wav" : "audio/mpeg", (int) ms);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static boolean starts(byte[] bytes, int offset, String magic) {
        for (int i = 0; i < magic.length(); i++) if (bytes[offset + i] != magic.charAt(i)) return false;
        return true;
    }
}
