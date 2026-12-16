package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.conflict;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;
import static com.guangxu.studio.release.core.ReleaseInput.reason;
import static com.guangxu.studio.release.core.ReleaseInput.text;

@RestController
@Profile("release & admin-api")
@RequestMapping("/api/admin/v1/support-accounts")
class ReleaseSupportAccountAdminController {
    private static final String ACCOUNT_SCOPE = "support-account";
    private static final String PAGE_SCOPE = "support-account-page";
    private static final int MAX_PAGE_SIZE = 50;

    private final ReleaseIdentity identity;
    private final ReleaseAdminOperations admin;
    private final ReleaseAdminReferences references;
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);

    ReleaseSupportAccountAdminController(ReleaseIdentity identity, ReleaseAdminOperations admin,
                                         ReleaseAdminReferences references, JdbcTemplate db,
                                         PlatformTransactionManager transactionManager) {
        this.identity = identity;
        this.admin = admin;
        this.references = references;
        this.db = db;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    record Account(String id, String email, String name, boolean enabled, boolean mustChangePassword,
                   OffsetDateTime temporaryPasswordExpiresAt, OffsetDateTime createdAt) {}
    record Page(List<Account> items, String nextCursor) {}
    record CreateAccount(String email, String name, String reason) {}
    record TemporaryCredentials(Account account, String temporaryPassword, OffsetDateTime temporaryPasswordExpiresAt) {
        @Override
        public String toString() {
            return "TemporaryCredentials[redacted]";
        }
    }

    private record AccountRow(UUID id, String email, String name, boolean enabled, boolean mustChangePassword,
                              OffsetDateTime temporaryPasswordExpiresAt, OffsetDateTime createdAt) {}

    @GetMapping
    public Page list(HttpServletRequest request, @RequestParam(required = false) String q,
                     @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "25") int limit) {
        identity.requireAdmin(request);
        if (limit < 1 || limit > MAX_PAGE_SIZE) throw invalid("每页账号数量须为 1 至 50");
        String query = q == null || q.isBlank() ? "" : text(q, 254, "搜索内容须在 254 个字符以内");
        UUID before = pageCursor(cursor);
        List<AccountRow> rows = db.query("""
            select a.id, a.email, a.name, a.enabled, a.must_change_password, a.temporary_password_expires_at, a.created_at
            from studio_admin_account a
            where a.role = 'SUPPORT' and (strpos(lower(a.email), lower(?)) > 0 or strpos(lower(a.name), lower(?)) > 0)
                and (cast(? as uuid) is null or (a.created_at, a.id) <
                    (select p.created_at, p.id from studio_admin_account p where p.id = ? and p.role = 'SUPPORT'))
            order by a.created_at desc, a.id desc limit ?
            """, ReleaseSupportAccountAdminController::row, query, query, before, before, limit + 1);
        int count = Math.min(rows.size(), limit);
        String next = rows.size() > limit ? references.encode(PAGE_SCOPE, rows.get(count - 1).id()) : null;
        return new Page(rows.subList(0, count).stream().map(this::view).toList(), next);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TemporaryCredentials create(HttpServletRequest request, @RequestBody CreateAccount body) {
        UUID actor = identity.requireAdmin(request);
        String email = ReleaseIdentity.normalizeEmail(body.email());
        String name = ReleaseIdentity.normalizeName(body.name());
        String note = reason(body.reason());
        identity.limitUserAccountCredentialWrites(actor);
        String password = ReleaseTemporaryPasswords.generate();
        String hash = passwords.encode(password);
        return transactions.execute(status -> {
            UUID accountId = UUID.randomUUID();
            AccountRow created = db.query("""
                select id, email, name, enabled, must_change_password, temporary_password_expires_at, created_at
                from public.studio_create_support_account(?, ?, ?, ?, ?)
                """, ReleaseSupportAccountAdminController::row, actor, accountId, email, name, hash)
                .stream().findFirst().orElseThrow(() -> conflict("SUPPORT_ACCOUNT_EXISTS", "该邮箱已关联管理端账号"));
            admin.audit(actor, "SUPPORT_ACCOUNT_CREATED", ACCOUNT_SCOPE, accountId, note, Map.of());
            return new TemporaryCredentials(view(created), password, created.temporaryPasswordExpiresAt());
        });
    }

    private UUID pageCursor(String cursor) {
        if (cursor == null) return null;
        try {
            return references.decode(PAGE_SCOPE, cursor);
        } catch (ApiException malformed) {
            throw invalid("客服账号列表分页位置无效");
        }
    }

    private static AccountRow row(ResultSet result, int index) throws SQLException {
        return new AccountRow(result.getObject("id", UUID.class), result.getString("email"), result.getString("name"),
            result.getBoolean("enabled"), result.getBoolean("must_change_password"),
            result.getObject("temporary_password_expires_at", OffsetDateTime.class),
            result.getObject("created_at", OffsetDateTime.class));
    }

    private Account view(AccountRow row) {
        return new Account(references.encode(ACCOUNT_SCOPE, row.id()), row.email(), row.name(), row.enabled(),
            row.mustChangePassword(), row.temporaryPasswordExpiresAt(), row.createdAt());
    }
}
