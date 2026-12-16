package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.ReleaseImageUpload;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseSupportTickets.Attachment;
import com.guangxu.studio.release.core.ReleaseSupportTickets.StoredImage;
import com.guangxu.studio.release.core.ReleaseSupportTickets.TicketView;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.id;
import static com.guangxu.studio.release.core.ReleaseSupportTickets.References.USER;

@RestController
@Profile("release & user-api")
@RequestMapping(ReleaseSupportController.PATH)
class ReleaseSupportController {
    static final String PATH = "/api/v1/support/tickets";
    private final ReleaseIdentity identity;
    private final ReleaseSupportTickets tickets;
    private final Semaphore uploadSlots = new Semaphore(2);

    ReleaseSupportController(ReleaseIdentity identity, ReleaseSupportTickets tickets) {
        this.identity = identity;
        this.tickets = tickets;
    }

    record CreateRequest(String category, String subject, String message, String taskId) {}
    record ReplyRequest(String message) {}

    @GetMapping
    List<TicketView> list(HttpServletRequest request, @RequestParam(defaultValue = "0") int page) {
        return tickets.userList(identity.requireUser(request), page).stream().map(ticket -> tickets.summary(ticket, USER)).toList();
    }

    @PostMapping
    ResponseEntity<TicketView> create(HttpServletRequest request, @RequestBody CreateRequest body) {
        UUID owner = identity.requireUser(request);
        UUID task = body.taskId() == null ? null : id(body.taskId());
        var result = tickets.create(owner, body.category(), body.subject(), body.message(), task);
        TicketView detail = tickets.detail(result.ticket(), USER);
        return result.created() ? ResponseEntity.created(URI.create(PATH + "/" + detail.id())).body(detail)
            : ResponseEntity.ok(detail);
    }

    @GetMapping("/{ticketId}")
    TicketView detail(HttpServletRequest request, @PathVariable String ticketId) {
        return tickets.detail(tickets.owned(identity.requireUser(request), id(ticketId)), USER);
    }

    @PostMapping("/{ticketId}/messages")
    TicketView reply(HttpServletRequest request, @PathVariable String ticketId, @RequestBody ReplyRequest body) {
        return tickets.detail(tickets.userReply(identity.requireUser(request), id(ticketId), body.message()), USER);
    }

    @PostMapping(value = "/{ticketId}/attachments",
        consumes = { MediaType.APPLICATION_OCTET_STREAM_VALUE, MediaType.IMAGE_PNG_VALUE, MediaType.IMAGE_JPEG_VALUE })
    ResponseEntity<Attachment> upload(HttpServletRequest request, @PathVariable String ticketId) throws IOException {
        UUID owner = identity.requireUser(request);
        UUID ticket = id(ticketId);
        tickets.owned(owner, ticket);
        if (!uploadSlots.tryAcquire()) {
            throw new ApiException(429, "UPLOAD_BUSY", "截图正在上传，请稍后重试。");
        }
        try {
            Attachment file = tickets.upload(owner, ticket, ReleaseImageUpload.read(request.getInputStream()));
            return ResponseEntity.created(URI.create(PATH + "/" + ticket + "/attachments/" + file.id())).body(file);
        } finally {
            uploadSlots.release();
        }
    }

    @GetMapping("/{ticketId}/attachments/{attachmentId}")
    ResponseEntity<byte[]> read(HttpServletRequest request, @PathVariable String ticketId, @PathVariable String attachmentId,
                                @RequestParam(defaultValue = "false") boolean download) {
        return screenshot(tickets.attachment(identity.requireUser(request), id(ticketId), id(attachmentId)), download);
    }

    static ResponseEntity<byte[]> screenshot(StoredImage image, boolean download) {
        MediaType type = MediaType.parseMediaType(image.contentType());
        String filename = MediaType.IMAGE_PNG.equals(type) ? "support-screenshot.png" : "support-screenshot.jpg";
        ContentDisposition disposition = (download ? ContentDisposition.attachment() : ContentDisposition.inline())
            .filename(filename).build();
        return ResponseEntity.ok().contentType(type)
            .contentLength(image.content().length)
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
            .header("Cross-Origin-Resource-Policy", "same-origin")
            .header("X-Content-Type-Options", "nosniff")
            .body(image.content());
    }
}
