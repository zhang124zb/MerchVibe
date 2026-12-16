package com.guangxu.studio.release;

import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseAssetLibrary;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("release & user-api")
@ConditionalOnProperty(name = "studio.release.reference-image-upload", havingValue = "true")
@RequestMapping(ReferenceImageController.PATH)
final class ReferenceImageController {
    static final String PATH = "/api/v1/assets/reference-images";
    private final ReleaseIdentity identity;
    private final ReferenceImageStore images;
    private final ReleaseAssetLibrary library;

    ReferenceImageController(ReleaseIdentity identity, ReferenceImageStore images, ReleaseAssetLibrary library) {
        this.identity = identity;
        this.images = images;
        this.library = library;
    }

    @GetMapping
    List<ReferenceImage> list(HttpServletRequest request) {
        return images.list(identity.requireUser(request)).stream().map(ReferenceImage::from).toList();
    }

    @PostMapping(consumes = { MediaType.APPLICATION_OCTET_STREAM_VALUE, MediaType.IMAGE_PNG_VALUE, MediaType.IMAGE_JPEG_VALUE })
    ResponseEntity<ReferenceImage> upload(HttpServletRequest request) throws IOException {
        UUID owner = identity.requireUser(request);
        ReferenceImage image = ReferenceImage.from(images.save(owner, request.getInputStream()));
        return ResponseEntity.created(URI.create(image.url())).body(image);
    }

    @GetMapping("/{id}")
    ResponseEntity<Resource> read(HttpServletRequest request, @PathVariable UUID id) {
        var image = images.read(identity.requireUser(request), id);
        var disposition = ContentDisposition.inline().filename(image.path().getFileName().toString()).build();
        Resource resource = new AbstractResource() {
            @Override public String getDescription() { return "Reference image " + id; }
            @Override public long contentLength() { return image.size(); }
            @Override public InputStream getInputStream() throws IOException {
                return Files.newInputStream(image.path(), LinkOption.NOFOLLOW_LINKS);
            }
        };
        return ResponseEntity.ok()
                .contentType(image.format().mediaType())
                .contentLength(image.size())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("Cross-Origin-Resource-Policy", "same-origin")
                .body(resource);
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> delete(HttpServletRequest request, @PathVariable UUID id) {
        UUID owner = identity.requireUser(request);
        library.deleteReferenceImage(owner, id, () -> images.delete(owner, id));
        return ResponseEntity.noContent().build();
    }

    record ReferenceImage(UUID id, String url, String contentType) {
        static ReferenceImage from(ReferenceImageStore.Image image) {
            return new ReferenceImage(image.id(), PATH + "/" + image.id(), image.format().mediaType().toString());
        }
    }
}
