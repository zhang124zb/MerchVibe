package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseJobs.AssetReference;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/generation")
@Profile("release & user-api")
class ReleaseGenerationController {
    private final ReleaseIdentity identity;
    private final ReleaseCatalog catalog;
    private final ReleaseJobs jobs;

    ReleaseGenerationController(ReleaseIdentity identity, ReleaseCatalog catalog, ReleaseJobs jobs) {
        this.identity = identity;
        this.catalog = catalog;
        this.jobs = jobs;
    }

    record QuoteRequest(String type, String mode, String modelId, String prompt, Map<String, Object> params,
                        UUID referenceImageId, UUID referenceAssetProjectId, UUID referenceAssetId,
                        UUID referenceTaskId, Integer referenceTaskMediaIndex, boolean optimizePrompt) {}
    record SubmitRequest(String quoteId, Boolean createCanvasProject, String canvasProjectId,
                         String canvasTargetItemId, String sessionId) {}
    record ModeRequest(String mode) {}

    @GetMapping("/access")
    ReleaseCatalog.GenerationAccess access(HttpServletRequest request) {
        return catalog.generationAccess(optionalUser(request));
    }

    @PutMapping("/mode")
    ReleaseCatalog.GenerationAccess mode(HttpServletRequest request, @RequestBody ModeRequest input) {
        return catalog.setGenerationMode(identity.requireUser(request), input.mode());
    }

    @GetMapping("/models")
    List<Map<String, Object>> models(HttpServletRequest request, @RequestParam(defaultValue = "VIDEO") String type,
                                     @RequestParam(required = false) String mode) {
        return catalog.publicModels(type, mode, optionalUser(request));
    }

    private UUID optionalUser(HttpServletRequest request) {
        try {
            return identity.requireUser(request);
        } catch (ApiException exception) {
            if (exception.status() != 401) throw exception;
            return null;
        }
    }

    @PostMapping("/quotes")
    Map<String, Object> quote(HttpServletRequest request, @RequestBody QuoteRequest input) {
        return jobs.quote(identity.requireUser(request), input.type(), input.mode(), input.modelId(), input.prompt(),
                input.params(), input.referenceImageId(),
                assetReference(input.referenceImageId(), input.referenceAssetProjectId(), input.referenceAssetId(),
                    input.referenceTaskId(), input.referenceTaskMediaIndex()), input.optimizePrompt());
    }

    @GetMapping("/pricing")
    ReleaseJobs.Price pricing(HttpServletRequest request, @RequestParam String type, @RequestParam(required = false) String mode,
                              @RequestParam String modelId, @RequestParam(required = false) UUID referenceImageId,
                              @RequestParam(required = false) UUID referenceAssetProjectId,
                              @RequestParam(required = false) UUID referenceAssetId,
                              @RequestParam(required = false) UUID referenceTaskId,
                              @RequestParam(required = false) Integer referenceTaskMediaIndex,
                              @RequestParam(required = false) String quality,
                              @RequestParam(required = false) Integer duration,
                              @RequestParam(defaultValue = "false") boolean optimizePrompt) {
        return jobs.estimatePrice(identity.requireUser(request), type, mode, modelId, referenceImageId,
            assetReference(referenceImageId, referenceAssetProjectId, referenceAssetId, referenceTaskId, referenceTaskMediaIndex),
            quality, duration, optimizePrompt);
    }

    private static AssetReference assetReference(UUID referenceImageId, UUID projectId, UUID assetId, UUID taskId, Integer index) {
        if (projectId == null && assetId == null && taskId == null && index == null) return null;
        if (referenceImageId != null || (assetId == null) == (taskId == null) || (assetId != null && projectId == null)
                || (index != null && (taskId == null || index < 0 || index > 49))) {
            throw ReleaseInput.invalid("请选择一个有效的参考图");
        }
        return taskId == null ? new AssetReference(projectId, assetId)
            : new AssetReference(projectId, taskId, index == null ? 0 : index);
    }

    @PostMapping("/tasks")
    ResponseEntity<Map<String, Object>> submit(HttpServletRequest request, @RequestBody SubmitRequest input,
                                               @RequestHeader("Idempotency-Key") String key) {
        UUID user = identity.requireUser(request);
        UUID project = input.canvasProjectId() == null ? null : ReleaseInput.id(input.canvasProjectId());
        UUID targetItem = input.canvasTargetItemId() == null ? null : ReleaseInput.id(input.canvasTargetItemId());
        UUID session = input.sessionId() == null ? null : ReleaseInput.id(input.sessionId());
        return ResponseEntity.accepted().body(jobs.submit(user, input.quoteId(), key,
            Boolean.TRUE.equals(input.createCanvasProject()), project, targetItem, session));
    }

    @GetMapping("/tasks")
    List<Map<String, Object>> tasks(HttpServletRequest request, @RequestParam(required = false) String storage) {
        UUID user = identity.requireUser(request);
        return jobs.userTasks(user, savedOnly(storage));
    }

    @GetMapping("/sessions")
    ReleaseJobs.SessionPage sessions(HttpServletRequest request, @RequestParam(required = false) String before,
            @RequestParam(required = false) String storage, @RequestParam(required = false) String type) {
        return jobs.userSessions(identity.requireUser(request), before == null ? null : ReleaseInput.id(before),
            savedOnly(storage), type == null ? null : ReleaseInput.type(type));
    }

    @GetMapping("/sessions/{id}/tasks")
    ReleaseJobs.SessionTasks sessionTasks(HttpServletRequest request, @PathVariable String id,
            @RequestParam(required = false) String before, @RequestParam(required = false) String storage,
            @RequestParam(required = false) String type) {
        return jobs.sessionTasks(identity.requireUser(request), ReleaseInput.id(id),
            before == null ? null : ReleaseInput.id(before), savedOnly(storage), type == null ? null : ReleaseInput.type(type));
    }

    private static boolean savedOnly(String storage) {
        if (storage != null && !"saved".equals(storage)) throw ReleaseInput.invalid("无效的作品存储状态");
        return storage != null;
    }

    @GetMapping("/storage")
    ReleaseJobs.WorkStorage storage(HttpServletRequest request) {
        return jobs.workStorage(identity.requireUser(request));
    }

    @GetMapping("/image-history")
    ReleaseJobs.ImageHistory imageHistory(HttpServletRequest request, @RequestParam(required = false) String status,
            @RequestParam(required = false) String model, @RequestParam(required = false, name = "q") String query,
            @RequestParam(required = false) String before, @RequestParam(required = false) String projectId) {
        return jobs.imageHistory(identity.requireUser(request), status, model, query,
            before == null ? null : ReleaseInput.id(before), projectId == null ? null : ReleaseInput.id(projectId));
    }

    @GetMapping("/video-history")
    ReleaseJobs.ImageHistory videoHistory(HttpServletRequest request, @RequestParam(required = false) String status,
            @RequestParam(required = false) String model, @RequestParam(required = false, name = "q") String query,
            @RequestParam(required = false) String before, @RequestParam(required = false) String projectId) {
        return jobs.mediaHistory(identity.requireUser(request), "VIDEO", status, model, query,
            before == null ? null : ReleaseInput.id(before), projectId == null ? null : ReleaseInput.id(projectId));
    }

    @GetMapping("/tasks/{id}")
    Map<String, Object> task(HttpServletRequest request, @PathVariable String id) {
        return jobs.userTask(identity.requireUser(request), ReleaseInput.id(id));
    }

    @DeleteMapping("/tasks/{id}/media")
    Map<String, Boolean> deleteMedia(HttpServletRequest request, @PathVariable String id) {
        jobs.deleteUserMedia(identity.requireUser(request), ReleaseInput.id(id));
        return Map.of("ok", true);
    }

    @PostMapping("/tasks/{id}/cancel")
    Map<String, Object> cancel(HttpServletRequest request, @PathVariable String id) {
        return jobs.cancelUser(identity.requireUser(request), ReleaseInput.id(id));
    }
}
