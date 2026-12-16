package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseCanvasProjects.Project;
import com.guangxu.studio.release.core.ReleaseJobs.VideoEdit;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.conflict;
import static com.guangxu.studio.release.core.ReleaseInput.id;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;

@RestController
@Profile("release & user-api")
@RequestMapping(ReleaseCanvasController.PATH + "/{projectId}/video-edits")
class ReleaseCanvasVideoEdits {
    private static final int MAX_SOURCE_MS = 31_000;
    private static final int MIN_CLIP_MS = 4_000;
    private static final int MAX_CLIP_MS = 12_000;

    private final ReleaseIdentity identity;
    private final ReleaseCanvasProjects projects;
    private final ReleaseJobs jobs;

    ReleaseCanvasVideoEdits(ReleaseIdentity identity, ReleaseCanvasProjects projects, ReleaseJobs jobs) {
        this.identity = identity;
        this.projects = projects;
        this.jobs = jobs;
    }

    record QuoteRequest(String itemId, String sourceId, JsonNode startMs, JsonNode endMs, String instruction) {}
    record ApplyRequest(JsonNode version) {}
    record UndoRequest(JsonNode version, String itemId, String expectedTaskId) {}

    @PostMapping("/quotes")
    Map<String, Object> quote(HttpServletRequest request, @PathVariable String projectId, @RequestBody QuoteRequest input) {
        UUID owner = identity.requireUser(request);
        String message = "请选择有效的视频修改起止时间";
        int start = integer(input.startMs(), 0, MAX_SOURCE_MS, message);
        int end = integer(input.endMs(), 0, MAX_SOURCE_MS, message);
        if (end - start < MIN_CLIP_MS || end - start > MAX_CLIP_MS) throw invalid("请选择 4 到 12 秒的片段");
        return jobs.quoteVideoEdit(owner, input.instruction(), new VideoEdit(id(projectId), id(input.itemId()),
            id(input.sourceId()), start, end));
    }

    @PostMapping("/{taskId}/apply")
    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public Project apply(HttpServletRequest request, @PathVariable String projectId, @PathVariable String taskId,
                         @RequestBody ApplyRequest input) {
        UUID owner = identity.requireUser(request);
        String plan = jobs.lockStoragePlan(owner);
        Project project = checkedProject(owner, projectId, input.version());
        var candidate = jobs.videoEditCandidate(owner, project.id(), id(taskId));
        if (!"SUCCEEDED".equals(candidate.status())) throw conflict("CANVAS_VIDEO_RESULT_NOT_READY", "候选视频尚未完成");
        jobs.requireViewableVideo(owner, candidate.id(), true);
        // The candidate contains the entire video. Recheck the source card in applyVideo
        // even if the previous media reached the end of its retention period.
        var saved = projects.applyVideo(owner, project, candidate.videoEdit(), candidate.id());
        jobs.promoteRegionCandidate(owner, plan, candidate);
        return projects.withImageVersions(owner, saved);
    }

    @PostMapping("/undo")
    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public Project undo(HttpServletRequest request, @PathVariable String projectId, @RequestBody UndoRequest input) {
        UUID owner = identity.requireUser(request);
        Project project = checkedProject(owner, projectId, input.version());
        UUID item = id(input.itemId());
        var previous = projects.previousSource(owner, project, item, "VIDEO");
        if (previous != null) jobs.requireViewableVideo(owner, previous.sourceId(), true);
        return projects.withImageVersions(owner, projects.undoVersion(owner, project, item, id(input.expectedTaskId()), previous, "VIDEO"));
    }

    private Project checkedProject(UUID owner, String projectId, JsonNode version) {
        int expected = integer(version, 1, Integer.MAX_VALUE - 1, "画布版本无效");
        projects.lock(owner);
        Project project = projects.owned(owner, id(projectId));
        if (expected != project.version()) throw ReleaseCanvasProjects.versionConflict();
        return project;
    }

    private static int integer(JsonNode value, int min, int max, String message) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()
                || value.intValue() < min || value.intValue() > max) throw invalid(message);
        return value.intValue();
    }
}
