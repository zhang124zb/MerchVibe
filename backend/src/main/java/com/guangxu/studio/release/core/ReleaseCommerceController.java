package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.ReleaseImageUpload;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/generation/commerce")
@Profile("release & user-api")
class ReleaseCommerceController {
    private final ReleaseIdentity identity;
    private final ReleaseCommerce commerce;
    private final ReleaseCommerceLogoStore logos;
    private final Semaphore uploadSlots = new Semaphore(2);

    ReleaseCommerceController(ReleaseIdentity identity, ReleaseCommerce commerce, ReleaseCommerceLogoStore logos) {
        this.identity = identity;
        this.commerce = commerce;
        this.logos = logos;
    }

    record Logo(UUID id, String thumbnailUrl) {}

    @GetMapping("/options")
    ReleaseCommerce.Options options() {
        return commerce.options();
    }

    @PostMapping(value = "/logo",
        consumes = { MediaType.APPLICATION_OCTET_STREAM_VALUE, MediaType.IMAGE_PNG_VALUE, MediaType.IMAGE_JPEG_VALUE })
    ResponseEntity<Logo> upload(HttpServletRequest request) throws IOException {
        UUID account = identity.requireUser(request);
        if (!uploadSlots.tryAcquire()) {
            throw new ApiException(429, "UPLOAD_BUSY", "品牌标志正在处理中，请稍后重试");
        }
        try {
            byte[] image = ReleaseCommerceLogoStore.normalize(ReleaseImageUpload.read(request.getInputStream()));
            UUID id = logos.upload(account, image);
            String thumbnail = "/api/v1/generation/commerce/logo/" + id;
            return ResponseEntity.created(URI.create(thumbnail)).body(new Logo(id, thumbnail));
        } finally {
            uploadSlots.release();
        }
    }

    @GetMapping(value = "/logo/{id}", produces = MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<byte[]> thumbnail(HttpServletRequest request, @PathVariable UUID id) {
        byte[] image = logos.read(identity.requireUser(request), id);
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
            .contentLength(image.length)
            .header("Cross-Origin-Resource-Policy", "same-origin")
            .body(image);
    }

    @DeleteMapping("/logo/{id}")
    ResponseEntity<Void> delete(HttpServletRequest request, @PathVariable UUID id) {
        logos.delete(identity.requireUser(request), id);
        return ResponseEntity.noContent().build();
    }

    @Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT1M")
    void cleanExpired() {
        logos.cleanExpired();
    }
}
