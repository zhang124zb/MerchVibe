package com.guangxu.studio.release.provider;

import java.io.IOException;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Private-file metadata only. The controller must authorize the source task before invoking this service. */
@Component
@Profile("release & user-api")
public final class VideoEditMedia {
    public static final int MIN_CLIP_MS = 1_000;
    public static final int MAX_CLIP_MS = 12_000;
    public static final int MAX_SOURCE_MS = 30_100;

    private final ReleaseMediaStore media;
    private final VideoSegmentProcessor videos;

    VideoEditMedia(ReleaseMediaStore media,
            @Value("${STUDIO_VIDEO_EDIT_FFMPEG_BIN:${studio.release.ffmpeg-bin:ffmpeg}}") String ffmpeg) {
        this.media = media;
        this.videos = new VideoSegmentProcessor(ffmpeg);
    }

    public record Metadata(int durationMs, int width, int height, double fps) {}
    public record Selection(Metadata metadata, int startMs, int endMs, int startFrame, int endFrame) {}

    public Metadata inspect(UUID taskId) throws IOException, InterruptedException {
        var video = videos.probe(media.posterSource(taskId));
        if (video.durationMs() < MIN_CLIP_MS || video.durationMs() > MAX_SOURCE_MS) {
            throw new IOException("The source video is outside editing duration bounds");
        }
        return new Metadata(video.durationMs(), video.width(), video.height(), video.fps());
    }

    public Selection select(UUID taskId, int startMs, int endMs) throws IOException, InterruptedException {
        Metadata metadata = inspect(taskId);
        if (startMs < 0 || endMs > metadata.durationMs() || endMs <= startMs
                || endMs - startMs < MIN_CLIP_MS || endMs - startMs > MAX_CLIP_MS) {
            throw new IOException("The selected interval is outside source bounds");
        }
        int frames = (int) Math.round(metadata.durationMs() * metadata.fps() / 1000);
        int startFrame = (int) Math.round(startMs * metadata.fps() / 1000);
        int endFrame = Math.min(frames, (int) Math.round(endMs * metadata.fps() / 1000));
        int minFrames = (int) Math.ceil(MIN_CLIP_MS * metadata.fps() / 1000);
        int maxFrames = (int) Math.floor(MAX_CLIP_MS * metadata.fps() / 1000);
        if (frames < minFrames) throw new IOException("Source contains too few frames");
        if (endFrame - startFrame < minFrames) {
            endFrame = Math.min(frames, startFrame + minFrames);
            startFrame = Math.max(0, endFrame - minFrames);
        }
        if (endFrame - startFrame > maxFrames) endFrame = startFrame + maxFrames;
        int start = (int) Math.round(startFrame * 1000 / metadata.fps());
        int end = Math.min(metadata.durationMs(), (int) Math.round(endFrame * 1000 / metadata.fps()));
        if (endFrame <= startFrame) throw new IOException("The selected interval contains no frames");
        return new Selection(metadata, start, end, startFrame, endFrame);
    }
}
