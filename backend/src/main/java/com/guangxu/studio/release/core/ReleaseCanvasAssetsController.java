package com.guangxu.studio.release.core;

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
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("release & user-api")
final class ReleaseCanvasAssetsController {
    static final String MEDIA_PATH = "/api/v1/assets/canvas-media";
    private static final String PROJECT_ASSETS = ReleaseCanvasController.PATH + "/{projectId}/assets";
    private final ReleaseIdentity identity;
    private final ReleaseCanvasAssets assets;
    private final Semaphore uploadSlots = new Semaphore(2);

    ReleaseCanvasAssetsController(ReleaseIdentity identity, ReleaseCanvasAssets assets) {
        this.identity = identity;
        this.assets = assets;
    }

    @GetMapping(PROJECT_ASSETS)
    List<AssetView> list(HttpServletRequest request, @PathVariable String projectId) {
        UUID owner = identity.requireUser(request);
        UUID project = ReleaseInput.id(projectId);
        return assets.list(owner, project).stream().map(asset -> AssetView.from(project, asset)).toList();
    }

    @PostMapping(value = PROJECT_ASSETS, consumes = {
        MediaType.APPLICATION_OCTET_STREAM_VALUE, MediaType.IMAGE_PNG_VALUE, MediaType.IMAGE_JPEG_VALUE,
        ReleaseCanvasVideoUpload.CONTENT_TYPE })
    ResponseEntity<AssetView> upload(HttpServletRequest request, @PathVariable String projectId) throws IOException {
        UUID owner = identity.requireUser(request);
        UUID project = ReleaseInput.id(projectId);
        assets.requireProject(owner, project);
        if (!uploadSlots.tryAcquire()) {
            throw new ApiException(429, "UPLOAD_BUSY", "项目素材正在上传，请稍后重试");
        }
        try {
            ReleaseCanvasAssets.Asset stored;
            if (ReleaseCanvasVideoUpload.accepts(request.getContentType())) {
                byte[] bytes = ReleaseCanvasVideoUpload.read(request.getInputStream());
                stored = assets.save(owner, project, ReleaseCanvasVideoUpload.CONTENT_TYPE, bytes);
            } else {
                var image = ReleaseImageUpload.read(request.getInputStream());
                stored = assets.save(owner, project, image.contentType().toString(), image.bytes());
            }
            var asset = AssetView.from(project, stored);
            return ResponseEntity.created(URI.create(asset.url())).body(asset);
        } finally {
            uploadSlots.release();
        }
    }

    @GetMapping(PROJECT_ASSETS + "/{assetId}")
    ResponseEntity<Resource> read(HttpServletRequest request, @PathVariable String projectId, @PathVariable UUID assetId) {
        UUID owner = identity.requireUser(request);
        return response(assetId, assets.read(owner, ReleaseInput.id(projectId), assetId));
    }

    @GetMapping(MEDIA_PATH + "/{assetId}")
    ResponseEntity<Resource> read(HttpServletRequest request, @PathVariable UUID assetId) {
        return response(assetId, assets.read(identity.requireUser(request), assetId));
    }

    private static ResponseEntity<Resource> response(UUID assetId, ReleaseCanvasAssets.StoredMedia media) {
        String extension = switch (media.contentType()) {
            case MediaType.IMAGE_PNG_VALUE -> ".png";
            case ReleaseCanvasVideoUpload.CONTENT_TYPE -> ".mp4";
            default -> ".jpg";
        };
        String disposition = ContentDisposition.inline().filename(assetId + extension).build().toString();
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType(media.contentType()))
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
            .header("Cross-Origin-Resource-Policy", "same-origin")
            .body(new ByteArrayResource(media.content()));
    }

    @DeleteMapping(PROJECT_ASSETS + "/{assetId}")
    ResponseEntity<Void> delete(HttpServletRequest request, @PathVariable String projectId, @PathVariable String assetId) {
        assets.delete(identity.requireUser(request), ReleaseInput.id(projectId), ReleaseInput.id(assetId));
        return ResponseEntity.noContent().build();
    }

    record AssetView(UUID id, String url, String contentType, int size) {
        static AssetView from(UUID project, ReleaseCanvasAssets.Asset asset) {
            String url = ReleaseCanvasController.PATH + "/" + project + "/assets/" + asset.id();
            return new AssetView(asset.id(), url, asset.contentType(), asset.size());
        }
    }
}
