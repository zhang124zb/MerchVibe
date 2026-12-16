package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseCanvasProjects.ImageSource;
import com.guangxu.studio.release.core.ReleaseCanvasProjects.Project;
import com.guangxu.studio.release.core.ReleaseJobs.Rect;
import com.guangxu.studio.release.core.ReleaseJobs.RegionEdit;
import com.guangxu.studio.release.core.ReleaseJobs.RegionGeneration;
import com.guangxu.studio.release.provider.RegionImageTools;
import com.guangxu.studio.release.provider.ReleaseMediaStore;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.choice;
import static com.guangxu.studio.release.core.ReleaseInput.conflict;
import static com.guangxu.studio.release.core.ReleaseInput.id;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;

@RestController
@Profile("release & user-api")
@RequestMapping(ReleaseCanvasController.PATH + "/{projectId}/image-edits")
class ReleaseCanvasEdits {
    private static final int MAX_AXIS = 4096;
    private static final String RECT_ERROR = "请选择原图范围内的有效矩形区域";

    private final ReleaseIdentity identity;
    private final ReleaseCanvasProjects projects;
    private final ReleaseJobs jobs;
    private final ReleaseCatalog catalog;
    private final ReleaseMediaStore media;

    ReleaseCanvasEdits(ReleaseIdentity identity, ReleaseCanvasProjects projects, ReleaseJobs jobs,
                       ReleaseCatalog catalog, ReleaseMediaStore media) {
        this.identity = identity;
        this.projects = projects;
        this.jobs = jobs;
        this.catalog = catalog;
        this.media = media;
    }

    record QuoteRequest(String itemId, String sourceType, String sourceId, JsonNode mediaIndex,
                        JsonNode rect, String instruction, String modelId, String mode) {}
    record ApplyRequest(JsonNode version, String action) {}
    record UndoRequest(JsonNode version, String itemId, String expectedTaskId) {}
    record Edits(List<Map<String, Object>> items, ImageSource previousSource) {}

    @GetMapping("/models")
    ReleaseCatalog.LocalEditModels models(HttpServletRequest request, @PathVariable String projectId,
                                         @RequestParam(required = false) String mode,
                                         @RequestParam(required = false) String itemId) {
        UUID owner = identity.requireUser(request);
        Project project = projects.owned(owner, id(projectId));
        RegionGeneration origin = itemId == null ? new RegionGeneration(null, null, null, null)
            : jobs.regionSource(owner, project.id(), projects.imageSource(project, id(itemId)));
        return catalog.localEditModels(owner, origin.mode() == null ? mode : origin.mode(), origin.modelId(), origin.quality());
    }

    @GetMapping
    Edits list(HttpServletRequest request, @PathVariable String projectId, @RequestParam(required = false) String itemId) {
        UUID owner = identity.requireUser(request);
        Project project = projects.owned(owner, id(projectId));
        UUID item = itemId == null ? null : id(itemId);
        return new Edits(jobs.projectEdits(owner, project.id(), item),
            item == null ? null : projects.previousSource(owner, project, item));
    }

    @PostMapping("/quotes")
    Map<String, Object> quote(HttpServletRequest request, @PathVariable String projectId, @RequestBody QuoteRequest input) {
        UUID owner = identity.requireUser(request);
        String sourceType = choice(input.sourceType(), Set.of("TASK", "REFERENCE", "UPLOAD"), "图片来源无效");
        int index = input.mediaIndex() == null || input.mediaIndex().isNull() ? 0
            : integer(input.mediaIndex(), 0, "TASK".equals(sourceType) ? 49 : 0, "图片序号无效");
        RegionEdit edit = new RegionEdit(id(projectId), id(input.itemId()), sourceType, id(input.sourceId()), index, rect(input.rect()), true);
        jobs.requireRegionSource(owner, edit);
        try {
            if ("TASK".equals(sourceType)) RegionImageTools.validateInput(media.openStoredImage(edit.sourceId(), index), edit.rect());
            else RegionImageTools.validateInput(
                jobs.regionInputSnapshot(owner, edit.projectId(), sourceType, edit.sourceId()).bytes(), edit.rect());
        } catch (IOException failure) {
            throw new ApiException(400, "CANVAS_EDIT_INPUT_INVALID", "原图不可读取、超出大小限制，或选区与原图尺寸不匹配");
        }
        return jobs.quoteRegion(owner, input.mode(), input.modelId(), input.instruction(), edit);
    }

    @PostMapping("/{taskId}/apply")
    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public Project apply(HttpServletRequest request, @PathVariable String projectId, @PathVariable String taskId,
                         @RequestBody ApplyRequest input) {
        UUID owner = identity.requireUser(request);
        String plan = jobs.lockStoragePlan(owner);
        Project project = checkedProject(owner, projectId, input.version());
        boolean add = choice(input.action(), Set.of("REPLACE", "ADD"), "请选择应用到当前卡片或新建卡片").equals("ADD");
        var candidate = jobs.editCandidate(owner, project.id(), id(taskId));
        if (!"SUCCEEDED".equals(candidate.status())) {
            throw conflict("CANVAS_EDIT_RESULT_NOT_READY", "候选图尚未完成，暂时无法应用");
        }
        requireAvailable(owner, project.id(), new ImageSource("TASK", candidate.id(), 0));
        Project saved = projects.applyRegion(owner, project, candidate.regionEdit(), candidate.id(), add);
        jobs.promoteRegionCandidate(owner, plan, candidate);
        return projects.withImageVersions(owner, saved);
    }

    @PostMapping("/undo")
    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public Project undo(HttpServletRequest request, @PathVariable String projectId, @RequestBody UndoRequest input) {
        UUID owner = identity.requireUser(request);
        Project project = checkedProject(owner, projectId, input.version());
        UUID item = id(input.itemId());
        ImageSource previous = projects.previousSource(owner, project, item);
        if (previous != null) requireAvailable(owner, project.id(), previous);
        return projects.withImageVersions(owner, projects.undoRegion(owner, project, item, id(input.expectedTaskId()), previous));
    }

    private Project checkedProject(UUID owner, String projectId, JsonNode version) {
        int expected = integer(version, 1, Integer.MAX_VALUE - 1, "画布版本无效");
        projects.lock(owner);
        Project project = projects.owned(owner, id(projectId));
        if (expected != project.version()) throw ReleaseCanvasProjects.versionConflict();
        return project;
    }

    private void requireAvailable(UUID owner, UUID project, ImageSource source) {
        if (!"TASK".equals(source.sourceType())) {
            jobs.regionInputSnapshot(owner, project, source.sourceType(), source.sourceId());
            return;
        }
        if (!jobs.lockViewableImage(owner, source.sourceId(), source.mediaIndex())) throw unavailable();
        try {
            media.openStoredImage(source.sourceId(), source.mediaIndex());
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException(404, "CANVAS_EDIT_MEDIA_UNAVAILABLE", "此版本的图片文件已失效或被删除");
    }

    static Rect rect(JsonNode rect) {
        if (rect == null || !rect.isObject()) throw invalid(RECT_ERROR);
        int imageWidth = integer(rect.get("imageWidth"), 1, MAX_AXIS, RECT_ERROR);
        int imageHeight = integer(rect.get("imageHeight"), 1, MAX_AXIS, RECT_ERROR);
        int x = integer(rect.get("x"), 0, imageWidth - 1, RECT_ERROR);
        int y = integer(rect.get("y"), 0, imageHeight - 1, RECT_ERROR);
        int width = integer(rect.get("width"), 1, imageWidth - x, RECT_ERROR);
        int height = integer(rect.get("height"), 1, imageHeight - y, RECT_ERROR);
        return new Rect(x, y, width, height, imageWidth, imageHeight);
    }

    static int integer(JsonNode value, int minimum, int maximum, String message) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()
            || value.intValue() < minimum || value.intValue() > maximum) throw invalid(message);
        return value.intValue();
    }
}
