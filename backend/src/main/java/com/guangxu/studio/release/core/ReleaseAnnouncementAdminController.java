package com.guangxu.studio.release.core;

import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.*;

@RestController
@Profile("release & admin-api")
@RequestMapping("/api/admin/v1/announcements")
class ReleaseAnnouncementAdminController {
    private static final String ACTIVITY = "ACTIVITY";
    private static final String MAINTENANCE = "MAINTENANCE";
    private static final String SCOPE = "announcement";
    private static final String COLUMNS = """
        id, kind, title, body, publish_at, expires_at, maintenance_starts_at, maintenance_ends_at, affected_features,
        case when withdrawn_at is not null then 'WITHDRAWN'
             when expires_at <= statement_timestamp() then 'EXPIRED'
             when publish_at > statement_timestamp() then 'SCHEDULED'
             else 'PUBLISHED' end as status
        """;

    private final ReleaseIdentity identity;
    private final ReleaseAdminOperations admin;
    private final ReleaseAdminReferences references;
    private final ReleaseJson json;
    private final JdbcTemplate db;

    ReleaseAnnouncementAdminController(ReleaseIdentity identity, ReleaseAdminOperations admin,
                                        ReleaseAdminReferences references, ReleaseJson json, JdbcTemplate db) {
        this.identity = identity;
        this.admin = admin;
        this.references = references;
        this.json = json;
        this.db = db;
    }

    record Publication(String kind, String title, String body, String publishAt, String expiresAt,
                       String maintenanceStartsAt, String maintenanceEndsAt, String affectedFeatures) {}

    private record PublicationInput(String kind, String title, String body, OffsetDateTime publishAt, OffsetDateTime expiresAt,
                                    OffsetDateTime maintenanceStartsAt, OffsetDateTime maintenanceEndsAt, String affectedFeatures) {}

    record Announcement(String id, String kind, String title, String body, OffsetDateTime publishAt, OffsetDateTime expiresAt,
                        OffsetDateTime maintenanceStartsAt, OffsetDateTime maintenanceEndsAt, String affectedFeatures, String status) {}

    @GetMapping
    public List<Announcement> list(HttpServletRequest request) {
        identity.requireAdmin(request);
        return db.query("select " + COLUMNS + """
            from studio_announcement
            order by (withdrawn_at is null and (expires_at is null or expires_at > statement_timestamp())) desc,
                created_at desc, id desc limit 200
            """, (row, index) -> view(row));
    }

    @PostMapping
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Announcement publish(HttpServletRequest request, @RequestBody Publication body,
                                @RequestHeader("Idempotency-Key") String key) {
        UUID actor = identity.requireAdmin(request);
        UUID requestKey = id(key);
        PublicationInput input = validate(body);
        byte[] hash = signature(input);
        var prior = replay(actor, requestKey, hash);
        if (prior.isPresent()) return prior.get();

        OffsetDateTime now = db.queryForObject("select statement_timestamp()", OffsetDateTime.class);
        OffsetDateTime publishAt = input.publishAt() == null ? now : input.publishAt();
        if (input.expiresAt() != null && (!input.expiresAt().isAfter(publishAt) || !input.expiresAt().isAfter(now))) {
            throw invalid("展示截止时间须晚于当前时间和发布时间");
        }
        if (input.maintenanceEndsAt() != null && (!input.maintenanceEndsAt().isAfter(publishAt) || !input.maintenanceEndsAt().isAfter(now))) {
            throw invalid("维护结束时间须晚于当前时间和公告发布时间");
        }

        UUID announcement = UUID.randomUUID();
        int inserted = db.update("""
            insert into studio_announcement (id, kind, title, body, publish_at, expires_at, maintenance_starts_at,
                maintenance_ends_at, affected_features, created_by, request_key, request_hash)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict (created_by, request_key) do nothing
            """, announcement, input.kind(), input.title(), input.body(), publishAt, input.expiresAt(),
            input.maintenanceStartsAt(), input.maintenanceEndsAt(), input.affectedFeatures(), actor, requestKey, hash);
        if (inserted == 0) return replay(actor, requestKey, hash).orElseThrow(ReleaseInput::missing);

        admin.audit(actor, "ANNOUNCEMENT_PUBLISHED", SCOPE, announcement, "发布站内公告",
            Map.of("kind", input.kind(), "publishAt", publishAt));
        return find(announcement);
    }

    @PostMapping("/{id}/withdraw")
    @Transactional
    public Announcement withdraw(HttpServletRequest request, @PathVariable String id) {
        UUID actor = identity.requireAdmin(request);
        UUID announcement = references.decode(SCOPE, id);
        int changed = db.update("""
            update studio_announcement set withdrawn_at = clock_timestamp()
            where id = ? and withdrawn_at is null
            """, announcement);
        Announcement result = find(announcement);
        if (changed == 1) admin.audit(actor, "ANNOUNCEMENT_WITHDRAWN", SCOPE, announcement, "撤回站内公告",
            Map.of("kind", result.kind()));
        return result;
    }

    private Announcement find(UUID id) {
        return db.query("select " + COLUMNS + "from studio_announcement where id = ?",
            (row, index) -> view(row), id).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    private Optional<Announcement> replay(UUID actor, UUID key, byte[] hash) {
        return db.query("select " + COLUMNS + """
            , request_hash from studio_announcement where created_by = ? and request_key = ?
            """, (row, index) -> {
                if (!MessageDigest.isEqual(hash, row.getBytes("request_hash"))) {
                    throw conflict("IDEMPOTENCY_CONFLICT", "此发布标识已用于另一份公告");
                }
                return view(row);
            }, actor, key).stream().findFirst();
    }

    private Announcement view(ResultSet row) throws SQLException {
        return new Announcement(references.encode(SCOPE, row.getObject("id", UUID.class)), row.getString("kind"),
            row.getString("title"), row.getString("body"), row.getObject("publish_at", OffsetDateTime.class),
            row.getObject("expires_at", OffsetDateTime.class), row.getObject("maintenance_starts_at", OffsetDateTime.class),
            row.getObject("maintenance_ends_at", OffsetDateTime.class), row.getString("affected_features"), row.getString("status"));
    }

    private byte[] signature(PublicationInput input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(json.encode(input).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    private static PublicationInput validate(Publication body) {
        String kind = choice(body.kind(), Set.of(ACTIVITY, MAINTENANCE), "请选择活动公告或系统维护");
        String title = text(body.title(), 100, "请输入 100 字以内的公告标题");
        String content = text(body.body(), 2000, "请输入 2000 字以内的公告内容");
        OffsetDateTime publishAt = parseTime(body.publishAt(), "发布时间格式无效");
        OffsetDateTime expiresAt = parseTime(body.expiresAt(), "展示截止时间格式无效");
        OffsetDateTime maintenanceStart = parseTime(body.maintenanceStartsAt(), "维护开始时间格式无效");
        OffsetDateTime maintenanceEnd = parseTime(body.maintenanceEndsAt(), "维护结束时间格式无效");
        String affected = body.affectedFeatures();
        if (MAINTENANCE.equals(kind)) {
            if (maintenanceStart == null || maintenanceEnd == null || !maintenanceEnd.isAfter(maintenanceStart)) {
                throw invalid("请选择有效的维护起止时间");
            }
            affected = text(affected, 200, "请输入 200 字以内的受影响功能");
        } else if (maintenanceStart != null || maintenanceEnd != null || affected != null) {
            throw invalid("活动公告只需填写展示时间");
        }
        return new PublicationInput(kind, title, content, publishAt, expiresAt, maintenanceStart, maintenanceEnd, affected);
    }

    private static OffsetDateTime parseTime(String value, String message) {
        if (value == null) return null;
        try {
            var parsed = OffsetDateTime.parse(text(value, 40, message)).withOffsetSameInstant(ZoneOffset.UTC);
            if (parsed.getYear() < 1970 || parsed.getYear() > 9999) throw invalid(message);
            return parsed;
        } catch (DateTimeParseException malformed) {
            throw invalid(message);
        }
    }
}
