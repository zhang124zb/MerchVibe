package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseJobs.RegionEdit;
import com.guangxu.studio.release.core.ReleaseJobs.RegionGeneration;
import com.guangxu.studio.release.provider.RegionImageTools;
import com.guangxu.studio.release.provider.ReleaseMediaStore;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("release & user-api")
@RequestMapping("/api/v1/generation/tasks/{taskId}/image-edit")
final class ReleaseStandaloneImageEdits {
    private final ReleaseIdentity identity;
    private final ReleaseJobs jobs;
    private final ReleaseCatalog catalog;
    private final ReleaseMediaStore media;

    ReleaseStandaloneImageEdits(ReleaseIdentity identity, ReleaseJobs jobs, ReleaseCatalog catalog, ReleaseMediaStore media) {
        this.identity = identity;
        this.jobs = jobs;
        this.catalog = catalog;
        this.media = media;
    }

    record QuoteRequest(JsonNode mediaIndex, JsonNode rect, String instruction, String modelId, String mode) {}

    @GetMapping("/models")
    ReleaseCatalog.LocalEditModels models(HttpServletRequest request, @PathVariable UUID taskId,
                                          @RequestParam(defaultValue = "0") int mediaIndex) {
        UUID owner = identity.requireUser(request);
        RegionGeneration origin = origin(owner, taskId, checkedIndex(mediaIndex));
        try {
            media.openStoredImage(taskId, mediaIndex);
        } catch (IOException failure) {
            throw unavailable();
        }
        return catalog.localEditModels(owner, origin.mode(), origin.modelId(), origin.quality());
    }

    @PostMapping("/quotes")
    Map<String, Object> quote(HttpServletRequest request, @PathVariable UUID taskId, @RequestBody QuoteRequest input) {
        UUID owner = identity.requireUser(request);
        int index = input.mediaIndex() == null || input.mediaIndex().isNull() ? 0
            : ReleaseCanvasEdits.integer(input.mediaIndex(), 0, 49, "图片序号无效");
        RegionEdit edit = new RegionEdit(null, null, "TASK", taskId, index, ReleaseCanvasEdits.rect(input.rect()), true);
        RegionGeneration origin = requireNativeModel(jobs.requireRegionSource(owner, edit));
        try {
            RegionImageTools.validateInput(media.openStoredImage(taskId, index), edit.rect());
        } catch (IOException failure) {
            throw new ApiException(400, "IMAGE_EDIT_INPUT_INVALID", "原图不可读取、超出大小限制，或选区与原图尺寸不匹配");
        }
        return jobs.quoteRegion(owner, input.mode() == null ? origin.mode() : input.mode(),
            input.modelId() == null ? origin.modelId().toString() : input.modelId(), input.instruction(), edit);
    }

    private RegionGeneration origin(UUID owner, UUID task, int index) {
        return requireNativeModel(jobs.regionSource(owner, null, new ReleaseCanvasProjects.ImageSource("TASK", task, index)));
    }

    private static RegionGeneration requireNativeModel(RegionGeneration origin) {
        if (origin.modelId() == null) {
            throw ReleaseInput.conflict("IMAGE_EDIT_MODEL_UNAVAILABLE", "原图的生成模型暂不支持局部修改");
        }
        return origin;
    }

    private static int checkedIndex(int index) {
        if (index < 0 || index > 49) throw ReleaseInput.invalid("图片序号无效");
        return index;
    }

    private static ApiException unavailable() {
        return new ApiException(404, "IMAGE_EDIT_SOURCE_UNAVAILABLE", "原图已失效或无法使用");
    }
}
