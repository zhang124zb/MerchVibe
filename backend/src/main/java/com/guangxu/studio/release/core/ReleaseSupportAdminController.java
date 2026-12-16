package com.guangxu.studio.release.core;

import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseSupportTickets.References;
import com.guangxu.studio.release.core.ReleaseSupportTickets.TicketView;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("release & admin-api")
@RequestMapping("/api/admin/v1/support/tickets")
class ReleaseSupportAdminController {
    private static final String TICKET = "support-ticket";
    private static final String ATTACHMENT = "support-attachment";
    private final ReleaseIdentity identity;
    private final ReleaseSupportTickets tickets;
    private final ReleaseAdminReferences references;
    private final ReleaseAdminOperations operations;
    private final References views;

    ReleaseSupportAdminController(ReleaseIdentity identity, ReleaseSupportTickets tickets,
                                  ReleaseAdminReferences references, ReleaseAdminOperations operations) {
        this.identity = identity;
        this.tickets = tickets;
        this.references = references;
        this.operations = operations;
        this.views = new References(value -> references.encode(TICKET, value), value -> references.encode("task", value),
            value -> references.encode(ATTACHMENT, value));
    }

    record ReplyRequest(String message, String status) {}
    record StatusRequest(String status) {}

    @GetMapping
    List<TicketView> list(HttpServletRequest request, @RequestParam(required = false) String status,
                          @RequestParam(defaultValue = "0") int page) {
        identity.requireSupport(request);
        return tickets.staffList(status, page).stream().map(ticket -> tickets.summary(ticket, views)).toList();
    }

    @GetMapping("/{ticketId}")
    TicketView detail(HttpServletRequest request, @PathVariable String ticketId) {
        identity.requireSupport(request);
        return tickets.detail(tickets.staffTicket(references.decode(TICKET, ticketId)), viewFor(ticketId));
    }

    @PostMapping("/{ticketId}/messages")
    @Transactional(timeout = 5)
    public TicketView reply(HttpServletRequest request, @PathVariable String ticketId, @RequestBody ReplyRequest body) {
        UUID actor = identity.requireSupport(request);
        UUID id = references.decode(TICKET, ticketId);
        var ticket = tickets.staffReply(actor, id, body.message(), body.status());
        operations.audit(actor, "SUPPORT_REPLIED", TICKET, id, "回复客服工单", Map.of("status", ticket.status()));
        return tickets.detail(ticket, viewFor(ticketId));
    }

    @PostMapping("/{ticketId}/status")
    @Transactional(timeout = 5)
    public TicketView status(HttpServletRequest request, @PathVariable String ticketId, @RequestBody StatusRequest body) {
        UUID actor = identity.requireSupport(request);
        UUID id = references.decode(TICKET, ticketId);
        var ticket = tickets.staffStatus(id, body.status());
        operations.audit(actor, "SUPPORT_STATUS_UPDATED", TICKET, id, "更新客服工单状态", Map.of("status", ticket.status()));
        return tickets.detail(ticket, viewFor(ticketId));
    }

    private References viewFor(String ticket) {
        return new References(ignored -> ticket, views.task(), views.attachment());
    }

    @GetMapping("/{ticketId}/attachments/{attachmentId}")
    ResponseEntity<byte[]> read(HttpServletRequest request, @PathVariable String ticketId, @PathVariable String attachmentId) {
        identity.requireSupport(request);
        UUID ticket = references.decode(TICKET, ticketId);
        UUID file = references.decode(ATTACHMENT, attachmentId);
        return ReleaseSupportController.screenshot(tickets.attachment(null, ticket, file), false);
    }
}
