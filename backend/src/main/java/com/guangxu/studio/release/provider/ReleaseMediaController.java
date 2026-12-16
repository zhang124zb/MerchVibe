package com.guangxu.studio.release.provider;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseJobs;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("release & user-api")
final class ReleaseMediaController {
    private final ReleaseIdentity identity;
    private final ReleaseJobs jobs;
    private final ReleaseMediaStore media;

    ReleaseMediaController(ReleaseIdentity identity, ReleaseJobs jobs, ReleaseMediaStore media) {
        this.identity = identity;
        this.jobs = jobs;
        this.media = media;
    }

    @GetMapping("/api/v1/generation/tasks/{id}/media/{index}")
    ResponseEntity<Resource> read(HttpServletRequest request, @PathVariable UUID id, @PathVariable int index,
            @RequestParam(defaultValue = "false") boolean download) {
        if (!jobs.canReadMedia(identity.requireUser(request), id, index)) {
            throw new ApiException(404, "MEDIA_NOT_FOUND", "未找到作品文件");
        }
        var file = media.read(id, index);
        String filename = "guangxu-" + id + file.format().extension();
        var disposition = (download ? ContentDisposition.attachment() : ContentDisposition.inline()).filename(filename).build();
        return ResponseEntity.ok().contentType(MediaType.valueOf(file.format().contentType()))
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
            .body(new FileSystemResource(file.path()));
    }

    @GetMapping("/api/v1/generation/tasks/{id}/poster")
    ResponseEntity<Resource> poster(HttpServletRequest request, @PathVariable UUID id) {
        if (!jobs.canReadPoster(identity.requireUser(request), id)) {
            throw new ApiException(404, "MEDIA_NOT_FOUND", "未找到作品封面");
        }
        var file = media.readPoster(id);
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(new FileSystemResource(file.path()));
    }
}
