package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.ReleaseCanvasVideoUpload;
import com.guangxu.studio.release.ReleaseImageUpload;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("release & user-api")
@RequestMapping(ReleaseAssetLibraryController.PATH)
final class ReleaseAssetLibraryController {
    static final String PATH = "/api/v1/assets/projects";
    private final ReleaseIdentity identity;
    private final ReleaseAssetLibrary library;
    private final Semaphore uploadSlots = new Semaphore(2);

    ReleaseAssetLibraryController(ReleaseIdentity identity, ReleaseAssetLibrary library) {
        this.identity = identity;
        this.library = library;
    }

    record CreateRequest(String title, String kind, String category, String code, List<String> tags, String description,
                         String voiceId, List<ReleaseAssetLibrary.SourceInput> items) {}
    record UpdateRequest(String title, String kind, String category, String code, List<String> tags,
                         String description, JsonNode voiceId, JsonNode coverItemId) {}
    record AppendRequest(List<ReleaseAssetLibrary.SourceInput> items) {}
    record ModifyItem(String label, String role) {}
    record CopyRequest(String title) {}

    @GetMapping
    List<ReleaseAssetLibrary.Summary> list(HttpServletRequest request, @RequestParam(required = false) String kind) {
        return library.list(identity.requireUser(request), kind);
    }

    @PostMapping
    ResponseEntity<ReleaseAssetLibrary.Project> create(HttpServletRequest request, @RequestBody CreateRequest input) {
        var details = new ReleaseAssetLibrary.Details(input.title(), input.kind(), input.category(), input.code(), input.tags(),
            input.description(), input.voiceId());
        var project = library.create(identity.requireUser(request), details, input.items());
        return ResponseEntity.created(URI.create(PATH + "/" + project.summary().id())).body(project);
    }

    @GetMapping("/{project}")
    ReleaseAssetLibrary.Project read(HttpServletRequest request, @PathVariable UUID project) {
        return library.read(identity.requireUser(request), project);
    }

    @PutMapping("/{project}")
    ReleaseAssetLibrary.Project update(HttpServletRequest request, @PathVariable UUID project, @RequestBody UpdateRequest input) {
        JsonNode voice = input.voiceId();
        if (voice != null && !voice.isNull() && !voice.isTextual()) throw ReleaseInput.invalid("声线无效");
        var details = new ReleaseAssetLibrary.Details(input.title(), input.kind(), input.category(), input.code(), input.tags(),
            input.description(), voice == null ? null : voice.asText(""));
        return library.update(identity.requireUser(request), project, details, input.coverItemId());
    }

    @PostMapping("/{project}/copy")
    ResponseEntity<ReleaseAssetLibrary.Project> copy(HttpServletRequest request, @PathVariable UUID project,
                                                    @RequestBody(required = false) CopyRequest input) {
        var copied = library.copy(identity.requireUser(request), project, input == null ? null : input.title());
        return ResponseEntity.created(URI.create(PATH + "/" + copied.summary().id())).body(copied);
    }

    @PostMapping(value = "/{project}/uploads", consumes = {MediaType.APPLICATION_OCTET_STREAM_VALUE,
        MediaType.IMAGE_JPEG_VALUE, MediaType.IMAGE_PNG_VALUE, ReleaseCanvasVideoUpload.CONTENT_TYPE})
    ResponseEntity<ReleaseAssetLibrary.Project> upload(HttpServletRequest request, @PathVariable UUID project,
        @RequestParam(required = false) String role, @RequestParam(required = false) String label) throws IOException {
        UUID owner = identity.requireUser(request);
        library.read(owner, project);
        if (!uploadSlots.tryAcquire()) throw new ApiException(429, "UPLOAD_BUSY", "素材正在上传，请稍后重试");
        try {
            if (ReleaseCanvasVideoUpload.accepts(request.getContentType())) {
                return ResponseEntity.status(201).body(library.upload(owner, project, label, role,
                    ReleaseCanvasVideoUpload.CONTENT_TYPE, ReleaseCanvasVideoUpload.read(request.getInputStream())));
            }
            var image = ReleaseImageUpload.read(request.getInputStream());
            return ResponseEntity.status(201).body(library.upload(owner, project, label, role, image.contentType().toString(), image.bytes()));
        } finally {
            uploadSlots.release();
        }
    }

    @PostMapping("/{project}/items")
    ReleaseAssetLibrary.Project append(HttpServletRequest request, @PathVariable UUID project, @RequestBody AppendRequest input) {
        return library.append(identity.requireUser(request), project, input.items());
    }

    @PutMapping("/{project}/items/{item}")
    ReleaseAssetLibrary.Project updateItem(HttpServletRequest request, @PathVariable UUID project, @PathVariable UUID item,
                                           @RequestBody ModifyItem input) {
        return library.updateItem(identity.requireUser(request), project, item, input.label(), input.role());
    }

    @DeleteMapping("/{project}/items/{item}")
    ResponseEntity<Void> unlink(HttpServletRequest request, @PathVariable UUID project, @PathVariable UUID item) {
        library.unlink(identity.requireUser(request), project, item);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{project}")
    ResponseEntity<Void> delete(HttpServletRequest request, @PathVariable UUID project) {
        library.deleteProject(identity.requireUser(request), project);
        return ResponseEntity.noContent().build();
    }
}
