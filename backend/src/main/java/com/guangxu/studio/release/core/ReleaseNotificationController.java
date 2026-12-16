package com.guangxu.studio.release.core;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.choice;
import static com.guangxu.studio.release.core.ReleaseInput.id;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;
import static com.guangxu.studio.release.core.ReleaseInput.missing;

@RestController
@Profile("release & user-api")
@RequestMapping("/api/v1/notifications")
class ReleaseNotificationController {
    private static final Set<String> CATEGORIES = Set.of("GENERATION", "QUEUE", "POINTS", "MEMBERSHIP", "ACTIVITY", "MAINTENANCE", "SUPPORT");
    private static final int MAX_PAGE_SIZE = 50;
    private static final int CURSOR_BYTES = Long.BYTES * 3 + Integer.BYTES;
    private static final int CURSOR_LENGTH = (CURSOR_BYTES * 8 + 5) / 6;
    private static final Base64.Encoder CURSOR_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder CURSOR_DECODER = Base64.getUrlDecoder();
    private static final String VISIBLE = """
        a.withdrawn_at is null and a.publish_at <= transaction_timestamp()
        and (a.expires_at is null or a.expires_at > transaction_timestamp())
        """;
    private static final String FEED = """
        select * from (
            select n.id, n.category, n.event_type, n.title, n.body, n.created_at, n.read_at is not null as is_read,
                case when n.category in ('GENERATION', 'QUEUE') then n.source_id end as task_id, n.support_ticket_id,
                null::timestamptz as maintenance_starts_at, null::timestamptz as maintenance_ends_at,
                null::text as affected_features
            from studio_notification n
            where n.account_id = ?
            union all
            select a.id, a.kind, null::text, a.title, a.body, a.publish_at, r.announcement_id is not null,
                null::uuid, null::uuid, a.maintenance_starts_at, a.maintenance_ends_at, a.affected_features
            from studio_announcement a
            left join studio_announcement_receipt r on r.announcement_id = a.id and r.account_id = ?
            where %s
        ) messages
        where true
        """.formatted(VISIBLE);
    private static final String UNREAD = """
        select (select count(*) from studio_notification where account_id = ? and read_at is null)
            + (select count(*) from studio_announcement a where %s
            and not exists (
                select 1 from studio_announcement_receipt r
                where r.account_id = ? and r.announcement_id = a.id
            ))
        """.formatted(VISIBLE);
    private static final String READ_ONE = """
        with own_notification as (
            select id from studio_notification where account_id = ? and id = ?
        ), visible_announcement as (
            select a.id from studio_announcement a where a.id = ? and %s
        ), mark_personal as (
            update studio_notification set read_at = statement_timestamp()
            where id in (select id from own_notification) and read_at is null
        ), mark_shared as (
            insert into studio_announcement_receipt (account_id, announcement_id, read_at)
            select ?, id, statement_timestamp() from visible_announcement
            on conflict (account_id, announcement_id) do nothing
        )
        select exists (select 1 from own_notification) or exists (select 1 from visible_announcement)
        """.formatted(VISIBLE);
    // A single SQL statement gives personal records and shared receipts the same visibility snapshot.
    private static final String READ_ALL = """
        with mark_personal as (
            update studio_notification set read_at = statement_timestamp()
            where account_id = ? and read_at is null
        )
        insert into studio_announcement_receipt (account_id, announcement_id, read_at)
        select ?, a.id, statement_timestamp() from studio_announcement a
        where %s
        and not exists (
            select 1 from studio_announcement_receipt r
            where r.account_id = ? and r.announcement_id = a.id
        )
        order by a.id
        on conflict (account_id, announcement_id) do nothing
        """.formatted(VISIBLE);

    private final ReleaseIdentity identity;
    private final JdbcTemplate db;

    ReleaseNotificationController(ReleaseIdentity identity, JdbcTemplate db) {
        this.identity = identity;
        this.db = db;
    }

    record Item(UUID id, String category, String title, String body, OffsetDateTime createdAt, boolean read, UUID taskId,
                @JsonInclude(JsonInclude.Include.NON_NULL) UUID resourceId,
                OffsetDateTime maintenanceStartsAt, OffsetDateTime maintenanceEndsAt, String affectedFeatures) {}
    record Feed(List<Item> items, long unreadCount, String nextCursor) {}
    record Activity(UUID id, String title, OffsetDateTime createdAt) {}
    record Unread(long unreadCount, Activity latestActivity) {}
    private record Cursor(OffsetDateTime createdAt, UUID id) {}

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Feed feed(HttpServletRequest request, @RequestParam(required = false) String category,
                     @RequestParam(defaultValue = "20") int limit, @RequestParam(required = false) String before) {
        UUID account = identity.requireUser(request);
        if (limit < 1 || limit > MAX_PAGE_SIZE) throw invalid("每页通知须为 1 到 50 条");
        var where = new StringBuilder(FEED);
        List<Object> args = new ArrayList<>(List.of(account, account));
        if (category != null) {
            where.append(" and category = ?");
            args.add(choice(category, CATEGORIES, "通知分类无效"));
        }
        if (before != null) {
            Cursor cursor = decodeCursor(before);
            where.append(" and (created_at, id) < (?, ?)");
            args.add(cursor.createdAt());
            args.add(cursor.id());
        }
        where.append(" order by created_at desc, id desc limit ?");
        args.add(limit + 1);
        List<Item> items = db.query(where.toString(), ReleaseNotificationController::item, args.toArray());
        int count = Math.min(items.size(), limit);
        String next = null;
        if (items.size() > limit) {
            Item last = items.get(count - 1);
            next = encodeCursor(new Cursor(last.createdAt(), last.id()));
        }
        return new Feed(items.subList(0, count), unreadCount(account), next);
    }

    @GetMapping("/unread")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Unread unread(HttpServletRequest request) {
        UUID account = identity.requireUser(request);
        Activity activity = db.query("""
            select a.id, a.title, a.publish_at from studio_announcement a
            where a.kind = 'ACTIVITY' and %s
            order by a.publish_at desc, a.id desc limit 1
            """.formatted(VISIBLE), (row, index) -> new Activity(row.getObject("id", UUID.class), row.getString("title"),
                row.getObject("publish_at", OffsetDateTime.class))).stream().findFirst().orElse(null);
        return new Unread(unreadCount(account), activity);
    }

    @PostMapping("/{notificationId}/read")
    @Transactional
    public Map<String, Boolean> read(HttpServletRequest request, @PathVariable String notificationId) {
        UUID account = identity.requireUser(request);
        UUID notification = id(notificationId);
        if (!Boolean.TRUE.equals(db.queryForObject(READ_ONE, Boolean.class, account, notification, notification, account))) {
            throw missing();
        }
        return Map.of("ok", true);
    }

    @PostMapping("/read-all")
    @Transactional
    public Map<String, Boolean> readAll(HttpServletRequest request) {
        UUID account = identity.requireUser(request);
        db.update(READ_ALL, account, account, account);
        return Map.of("ok", true);
    }

    private long unreadCount(UUID account) {
        return db.queryForObject(UNREAD, Long.class, account, account);
    }

    private static Item item(ResultSet row, int index) throws SQLException {
        String event = row.getString("event_type");
        String title = row.getString("title");
        String body = row.getString("body");
        if (event != null) {
            switch (event) {
                case "POINTS_GRANTED", "RECHARGE_CREDITED" -> {
                    if ("积分入账".equals(title)) title = "余额入账";
                    body = body.replaceFirst("^已到账 ([0-9]+) 积分。$", "已到账 $1.00。");
                }
                case "SIGNUP_BONUS" -> {
                    if ("注册赠送 1 积分".equals(title)) title = "注册赠送余额 1.00";
                    if ("欢迎加入 MerchVibe，注册赠送的 1 积分已到账。".equals(body)) {
                        body = "欢迎加入 MerchVibe，注册赠送的 1.00 余额已到账。";
                    }
                }
                case "TASK_FAILED" -> {
                    if ("任务未完成，冻结的积分已释放。可查看任务详情。".equals(body)) {
                        body = "任务未完成，冻结余额已释放。可查看任务详情。";
                    }
                }
                default -> { }
            }
        }
        return new Item(row.getObject("id", UUID.class), row.getString("category"), title, body,
            row.getObject("created_at", OffsetDateTime.class), row.getBoolean("is_read"), row.getObject("task_id", UUID.class),
            row.getObject("support_ticket_id", UUID.class), row.getObject("maintenance_starts_at", OffsetDateTime.class),
            row.getObject("maintenance_ends_at", OffsetDateTime.class), row.getString("affected_features"));
    }

    private static String encodeCursor(Cursor cursor) {
        Instant time = cursor.createdAt().toInstant();
        byte[] bytes = ByteBuffer.allocate(CURSOR_BYTES).putLong(time.getEpochSecond()).putInt(time.getNano())
            .putLong(cursor.id().getMostSignificantBits()).putLong(cursor.id().getLeastSignificantBits()).array();
        return CURSOR_ENCODER.encodeToString(bytes);
    }

    private static Cursor decodeCursor(String value) {
        if (value.length() == CURSOR_LENGTH) {
            try {
                ByteBuffer bytes = ByteBuffer.wrap(CURSOR_DECODER.decode(value));
                long seconds = bytes.getLong();
                int nanos = bytes.getInt();
                var createdAt = OffsetDateTime.ofInstant(Instant.ofEpochSecond(seconds, nanos), ZoneOffset.UTC);
                var cursor = new Cursor(createdAt, new UUID(bytes.getLong(), bytes.getLong()));
                if (createdAt.getYear() >= 1970 && createdAt.getYear() <= 9999 && encodeCursor(cursor).equals(value)) return cursor;
            } catch (IllegalArgumentException | DateTimeException | ArithmeticException malformed) {
                // Report all malformed cursor values consistently.
            }
        }
        throw invalid("通知分页位置无效，请刷新后重试");
    }
}
