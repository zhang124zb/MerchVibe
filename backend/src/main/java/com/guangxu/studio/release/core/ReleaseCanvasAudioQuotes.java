package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.provider.VideoVoiceDraftMedia;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.id;

@RestController
@Profile("release & user-api")
@RequestMapping(ReleaseCanvasController.PATH + "/{projectId}/audio/quotes")
class ReleaseCanvasAudioQuotes {
    private final ReleaseIdentity identity;
    private final ReleaseJobs jobs;
    private final VideoVoiceDraftMedia draftMedia;

    ReleaseCanvasAudioQuotes(ReleaseIdentity identity, ReleaseJobs jobs, VideoVoiceDraftMedia draftMedia) {
        this.identity = identity;
        this.jobs = jobs;
        this.draftMedia = draftMedia;
    }

    record Request(String itemId, String sourceId, String operation, String musicTrack,
                   UUID musicAssetId, UUID voiceAssetId, Boolean muteOriginal) {}

    @PostMapping
    Map<String, Object> quote(HttpServletRequest request, @PathVariable String projectId, @RequestBody Request input) {
        UUID owner = identity.requireUser(request);
        UUID project = id(projectId);
        UUID item = id(input.itemId());
        UUID source = id(input.sourceId());
        Integer durationMs = null;
        if ("VOICE".equals(input.operation()) && input.voiceAssetId() != null) {
            jobs.requireVoiceVideo(owner, project, item, source);
            try {
                durationMs = draftMedia.durationMs(source);
            } catch (IOException mediaProblem) {
                throw new ApiException(409, "VIDEO_AUDIO_UNAVAILABLE", "无法读取视频时长，请重新选择视频。");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ApiException(503, "VIDEO_AUDIO_UNAVAILABLE", "暂时无法计算口播时长，请稍后重试。");
            }
        }
        return jobs.quoteAudio(owner, project, item, source, input.operation(), input.musicTrack(),
            input.musicAssetId(), input.voiceAssetId(), input.muteOriginal(), durationMs);
    }
}
