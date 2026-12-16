package com.guangxu.studio.release.core;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.ReleaseImageUpload;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import static com.guangxu.studio.release.core.ReleaseInput.*;

@Component
@Profile("release & (user-api | admin-api)")
class ReleaseSupportTickets {
    private static final Set<String> CATEGORIES = Set.of("GENERATION", "POINTS", "ACCOUNT", "WORKS", "OTHER");
    private static final Set<String> STATUSES = Set.of("OPEN", "IN_PROGRESS", "WAITING_USER", "RESOLVED");
    private static final int OWNER_LOCK = 715593257;
    private static final String COLUMNS = "id, account_id, task_id, category, subject, status, created_at, updated_at ";
    private static final String RESOLVED = "RESOLVED";
    static final int MAX_ATTACHMENTS = 3;
    private final JdbcTemplate db;

    ReleaseSupportTickets(JdbcTemplate db) {
        this.db = db;
    }

    List<Ticket> userList(UUID owner, int page) {
        return db.query("select " + COLUMNS + """
            from studio_support_ticket where account_id = ?
            order by (status = 'RESOLVED'), updated_at desc, id desc limit 100 offset ?
            """, (row, index) -> ticket(row), owner, offset(page));
    }

    List<Ticket> staffList(String status, int page) {
        int offset = offset(page);
        if (status == null || status.isBlank()) {
            return db.query("select " + COLUMNS + """
                from studio_support_ticket
                order by (status = 'RESOLVED'), updated_at desc, id desc limit 100 offset ?
                """, (row, index) -> ticket(row), offset);
        }
        String filter = validStatus(status);
        return db.query("select " + COLUMNS + """
            from studio_support_ticket where status = ? order by updated_at desc, id desc limit 100 offset ?
            """, (row, index) -> ticket(row), filter, offset);
    }

    private static int offset(int page) {
        if (page < 0 || page > 200) throw invalid("工单页码无效");
        return page * 100;
    }

    @Transactional(timeout = 5)
    public Creation create(UUID owner, String requestedCategory, String requestedSubject, String input, UUID taskId) {
        String category = choice(requestedCategory, CATEGORIES, "请选择问题分类");
        String subject = text(requestedSubject, 80, "请输入 80 字以内的工单标题");
        String message = message(input);
        lockOwner(owner);
        if (taskId != null) {
            if (!Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from studio_generation_task where id = ? and account_id = ?)
                """, Boolean.class, taskId, owner))) throw missing();
            var prior = db.query("select " + COLUMNS + """
                from studio_support_ticket where account_id = ? and task_id = ? and status <> 'RESOLVED'
                """, (row, index) -> ticket(row), owner, taskId).stream().findFirst();
            if (prior.isPresent()) return new Creation(prior.get(), false);
        }
        Integer count = db.queryForObject("""
            select count(*) from studio_support_ticket where account_id = ?
              and (status <> 'RESOLVED' or created_at >= statement_timestamp() - interval '1 day')
            """, Integer.class, owner);
        if (count != null && count >= 10) throw limited("当前工单较多，请补充已有工单或稍后重试。");
        UUID ticket = UUID.randomUUID();
        db.update("""
            insert into studio_support_ticket (id, account_id, task_id, category, subject) values (?, ?, ?, ?, ?)
            """, ticket, owner, taskId, category, subject);
        insertUserMessage(ticket, message);
        return new Creation(find(owner, ticket, false), true);
    }

    Ticket owned(UUID owner, UUID ticket) {
        return find(owner, ticket, false);
    }

    Ticket staffTicket(UUID ticket) {
        return find(null, ticket, false);
    }

    @Transactional(timeout = 5)
    public Ticket userReply(UUID owner, UUID id, String input) {
        String message = message(input);
        Ticket ticket = find(owner, id, true);
        requireOpen(ticket);
        requireMessageCapacity(id, "USER");
        insertUserMessage(id, message);
        String status = "WAITING_USER".equals(ticket.status()) ? "IN_PROGRESS" : ticket.status();
        touch(id, status);
        return find(owner, id, false);
    }

    @Transactional(timeout = 5)
    public Ticket staffReply(UUID staff, UUID id, String input, String requestedStatus) {
        String message = message(input);
        Ticket ticket = find(null, id, true);
        requireOpen(ticket);
        String status = requestedStatus == null ? replyStatus(ticket.status()) : validStatus(requestedStatus);
        requireMessageCapacity(id, "SUPPORT");
        UUID event = UUID.randomUUID();
        db.update("""
            insert into studio_support_message (id, ticket_id, author, staff_id, message)
            values (?, ?, 'SUPPORT', ?, ?)
            """, event, id, staff, message);
        touch(id, status);
        ReleaseNotificationEvents.supportUpdated(db, ticket.owner(), id, event, RESOLVED.equals(status));
        return find(null, id, false);
    }

    @Transactional(timeout = 5)
    public Ticket staffStatus(UUID id, String requestedStatus) {
        String status = validStatus(requestedStatus);
        Ticket ticket = find(null, id, true);
        if (status.equals(ticket.status())) return ticket;
        if (RESOLVED.equals(ticket.status()) && ticket.taskId() != null) {
            // An older ticket cannot reopen while a newer ticket for the same task is active.
            boolean exists = Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from studio_support_ticket
                    where account_id = ? and task_id = ? and status <> 'RESOLVED')
                """, Boolean.class, ticket.owner(), ticket.taskId()));
            if (exists) throw conflict("SUPPORT_TASK_ALREADY_OPEN", "该任务已有待处理工单。");
        }
        try {
            touch(id, status);
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            throw conflict("SUPPORT_TASK_ALREADY_OPEN", "该任务已有待处理工单。");
        }
        ReleaseNotificationEvents.supportUpdated(db, ticket.owner(), id, UUID.randomUUID(), RESOLVED.equals(status));
        return find(null, id, false);
    }

    @Transactional(timeout = 5)
    public Attachment upload(UUID owner, UUID id, ReleaseImageUpload.Image image) {
        lockOwner(owner);
        Ticket ticket = find(owner, id, true);
        requireOpen(ticket);
        Integer count = db.queryForObject("""
            select count(*) from studio_support_attachment where ticket_id = ?
            """, Integer.class, id);
        if (count != null && count >= MAX_ATTACHMENTS) throw conflict("SUPPORT_ATTACHMENT_LIMIT", "每个工单最多上传 3 张截图。");
        Long bytes = db.queryForObject("""
            select coalesce(sum(octet_length(a.bytes)), 0)
            from studio_support_attachment a join studio_support_ticket t on t.id = a.ticket_id
            where t.account_id = ?
            """, Long.class, owner);
        if (bytes != null && bytes + image.bytes().length > 50L * 1024 * 1024) {
            throw conflict("SUPPORT_ATTACHMENT_LIMIT", "账户的工单截图已达到容量上限。");
        }
        UUID file = UUID.randomUUID();
        String type = image.contentType().toString();
        OffsetDateTime created = db.queryForObject("""
            insert into studio_support_attachment (id, ticket_id, content_type, bytes)
            values (?, ?, ?, ?) returning created_at
            """, OffsetDateTime.class, file, id, type, image.bytes());
        touch(id, ticket.status());
        return new Attachment(file.toString(), type, image.bytes().length, created);
    }

    StoredImage attachment(UUID owner, UUID ticket, UUID file) {
        return db.query("""
            select a.content_type, a.bytes from studio_support_attachment a
            join studio_support_ticket t on t.id = a.ticket_id
            where a.id = ? and t.id = ? and (cast(? as uuid) is null or t.account_id = ?)
            """, (row, index) -> new StoredImage(row.getString(1), row.getBytes(2)), file, ticket, owner, owner)
            .stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    TicketView summary(Ticket ticket, References references) {
        return view(ticket, references, null, null, null);
    }

    TicketView detail(Ticket ticket, References references) {
        List<Message> messages = db.query("""
            select m.id, m.author, m.message, m.created_at
            from studio_support_message m join studio_support_ticket s on s.id = m.ticket_id
            where s.id = ? and s.account_id = ? order by m.created_at, m.id
            """, (row, index) -> new Message(row.getObject(1, UUID.class), row.getString(2),
                row.getString(3), row.getObject(4, OffsetDateTime.class)), ticket.id(), ticket.owner());
        List<Attachment> attachments = db.query("""
            select a.id, a.content_type, octet_length(a.bytes), a.created_at
            from studio_support_attachment a join studio_support_ticket s on s.id = a.ticket_id
            where s.id = ? and s.account_id = ? order by a.created_at, a.id
            """, (row, index) -> new Attachment(references.attachment().apply(row.getObject(1, UUID.class)),
                row.getString(2), row.getInt(3), row.getObject(4, OffsetDateTime.class)), ticket.id(), ticket.owner());
        Task task = ticket.taskId() == null ? null : task(ticket, references.task());
        return view(ticket, references, messages, attachments, task);
    }

    private Task task(Ticket ticket, Function<UUID, String> taskReference) {
        return db.query("""
            select t.id, m.type, m.name, t.status, q.generation_mode, t.processing_stage, t.error_code,
                q.points, s.settlement, t.created_at, t.completed_at
            from studio_generation_task t
            join studio_generation_quote q on q.id = t.quote_id
            join studio_model_revision m on m.id = q.model_id
            left join studio_support_ticket_settlement s on s.ticket_id = ? and s.account_id = t.account_id
            where t.id = ? and t.account_id = ?
            """, (row, index) -> new Task(taskReference.apply(row.getObject(1, UUID.class)), row.getString(2),
                row.getString(3), row.getString(4), row.getString(5), row.getString(6), safeCode(row.getString(7)),
                row.getBigDecimal(8), row.getString(9), row.getObject(10, OffsetDateTime.class),
                row.getObject(11, OffsetDateTime.class)), ticket.id(), ticket.taskId(), ticket.owner())
            .stream().findFirst().orElse(null);
    }

    private static String safeCode(String code) {
        return code != null && code.matches("[A-Z0-9_]{1,64}") ? code : null;
    }

    private static TicketView view(Ticket ticket, References references, List<Message> messages,
                                   List<Attachment> attachments, Task task) {
        String taskId = task != null ? task.id() : ticket.taskId() == null ? null : references.task().apply(ticket.taskId());
        return new TicketView(references.ticket().apply(ticket.id()), ticket.category(), ticket.subject(), ticket.status(),
            ticket.createdAt(), ticket.updatedAt(), taskId,
            messages, attachments, task);
    }

    private Ticket find(UUID owner, UUID ticket, boolean lock) {
        return db.query("select " + COLUMNS + """
            from studio_support_ticket where id = ? and (cast(? as uuid) is null or account_id = ?)
            """ + (lock ? "for update" : ""),
            (row, index) -> ticket(row), ticket, owner, owner).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    private static Ticket ticket(ResultSet row) throws SQLException {
        return new Ticket(row.getObject("id", UUID.class), row.getObject("account_id", UUID.class),
            row.getObject("task_id", UUID.class), row.getString("category"), row.getString("subject"), row.getString("status"),
            row.getObject("created_at", OffsetDateTime.class), row.getObject("updated_at", OffsetDateTime.class));
    }

    private void lockOwner(UUID owner) {
        db.queryForList("select pg_advisory_xact_lock(?, ?)", OWNER_LOCK, owner.hashCode());
    }

    private void touch(UUID id, String status) {
        db.update("update studio_support_ticket set status = ?, updated_at = clock_timestamp() where id = ?", status, id);
    }

    private void insertUserMessage(UUID ticket, String message) {
        db.update("""
            insert into studio_support_message (id, ticket_id, author, message) values (?, ?, 'USER', ?)
            """, UUID.randomUUID(), ticket, message);
    }

    private void requireMessageCapacity(UUID ticket, String author) {
        Integer count = db.queryForObject("""
            select count(*) from studio_support_message where ticket_id = ? and author = ?
            """, Integer.class, ticket, author);
        if (count != null && count >= 50) throw limited("此工单的消息数量已达到上限。");
    }

    private static void requireOpen(Ticket ticket) {
        if (RESOLVED.equals(ticket.status())) throw conflict("SUPPORT_RESOLVED", "该工单已解决。");
    }

    private static String replyStatus(String status) {
        return "OPEN".equals(status) ? "IN_PROGRESS" : status;
    }

    private static String validStatus(String status) {
        return choice(status, STATUSES, "工单状态无效");
    }

    private static String message(String input) {
        return text(input, 2000, "请输入 2000 字以内的问题描述或回复");
    }

    private static ApiException limited(String reason) {
        return new ApiException(429, "SUPPORT_LIMIT", reason);
    }

    record References(Function<UUID, String> ticket, Function<UUID, String> task, Function<UUID, String> attachment) {
        static final References USER = new References(UUID::toString, UUID::toString, UUID::toString);
    }
    record Ticket(UUID id, UUID owner, UUID taskId, String category, String subject, String status,
                  OffsetDateTime createdAt, OffsetDateTime updatedAt) {}
    record Creation(Ticket ticket, boolean created) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record TicketView(String id, String category, String subject, String status, OffsetDateTime createdAt,
                      OffsetDateTime updatedAt, String taskId, List<Message> messages, List<Attachment> attachments, Task task) {}
    record Message(UUID id, String author, String message, OffsetDateTime createdAt) {}
    record Attachment(String id, String contentType, int size, OffsetDateTime createdAt) {}
    record Task(String id, String type, String modelName, String status, String mode, String stage, String errorCode,
                java.math.BigDecimal points, String settlement, OffsetDateTime createdAt, OffsetDateTime completedAt) {}
    record StoredImage(String contentType, byte[] content) {}
}
