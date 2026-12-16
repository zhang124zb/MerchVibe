package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseJobs.VideoEdit;
import com.guangxu.studio.release.provider.VideoEditMedia;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("release & user-api")
@RequestMapping("/api/v1/generation/tasks/{taskId}/video-edit")
final class ReleaseStandaloneVideoEdits {
    private final ReleaseIdentity identity;
    private final ReleaseJobs jobs;
    private final ReleaseCatalog catalog;
    private final VideoEditMedia media;

    ReleaseStandaloneVideoEdits(ReleaseIdentity identity, ReleaseJobs jobs, ReleaseCatalog catalog, VideoEditMedia media) {
        this.identity = identity;
        this.jobs = jobs;
        this.catalog = catalog;
        this.media = media;
    }

    record QuoteRequest(JsonNode startMs, JsonNode endMs, String instruction, String modelId, String mode) {}

    @GetMapping("/models")
    Map<String, Object> models(HttpServletRequest request, @PathVariable UUID taskId) {
        UUID owner = identity.requireUser(request);
        var source = jobs.requireViewableVideo(owner, taskId, false);
        var metadata = inspect(taskId);
        var models = catalog.videoEditModels(owner, source.sourceGenerationMode(), source);
        var result = new LinkedHashMap<String, Object>();
        result.put("items", models.items());
        result.put("mode", models.mode());
        result.put("modelLocked", false);
        result.put("durationMs", metadata.durationMs());
        result.put("frameRate", metadata.fps());
        result.put("fps", metadata.fps());
        result.put("width", metadata.width());
        result.put("height", metadata.height());
        result.put("minClipMs", VideoEditMedia.MIN_CLIP_MS);
        result.put("maxClipMs", VideoEditMedia.MAX_CLIP_MS);
        return result;
    }

    @PostMapping("/quotes")
    Map<String, Object> quote(HttpServletRequest request, @PathVariable UUID taskId, @RequestBody QuoteRequest input) {
        UUID owner = identity.requireUser(request);
        jobs.requireViewableVideo(owner, taskId, false);
        String message = "请选择有效的视频修改起止时间";
        int start = ReleaseCanvasEdits.integer(input.startMs(), 0, VideoEditMedia.MAX_SOURCE_MS, message);
        int end = ReleaseCanvasEdits.integer(input.endMs(), 0, VideoEditMedia.MAX_SOURCE_MS, message);
        if (end - start < VideoEditMedia.MIN_CLIP_MS || end - start > VideoEditMedia.MAX_CLIP_MS) {
            throw ReleaseInput.invalid("请选择 1 到 12 秒的片段");
        }
        VideoEditMedia.Selection selection;
        try {
            selection = media.select(taskId, start, end);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException invalid) {
            throw new ApiException(400, "VIDEO_EDIT_INPUT_INVALID", "视频不可读取或选择的时间范围与原视频不匹配");
        }
        return jobs.quoteStandaloneVideoEdit(owner, input.mode(), input.modelId(), input.instruction(),
            new VideoEdit(null, null, taskId, selection.startMs(), selection.endMs()),
            selection.metadata().durationMs(), selection.metadata().fps());
    }

    private VideoEditMedia.Metadata inspect(UUID taskId) {
        try {
            return media.inspect(taskId);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException(404, "VIDEO_EDIT_SOURCE_UNAVAILABLE", "原视频已失效或暂不支持片段修改");
    }
}
