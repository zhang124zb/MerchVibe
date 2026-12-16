package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.choice;
import static com.guangxu.studio.release.core.ReleaseInput.conflict;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;
import static com.guangxu.studio.release.core.ReleaseInput.missing;
import static com.guangxu.studio.release.core.ReleaseInput.plan;
import static com.guangxu.studio.release.core.ReleaseInput.reason;
import static com.guangxu.studio.release.core.ReleaseInput.text;

@RestController
@Profile("release & admin-api")
@RequestMapping("/api/admin/v1/user-accounts")
class ReleaseUserAccountAdminController {
    private static final String ACCOUNT_SCOPE = "user-account";
    private static final String PAGE_SCOPE = "user-account-page";
    private static final int MAX_PAGE_SIZE = 50;
    private static final Set<String> STATUSES = Set.of("ACTIVE", "DISABLED");
    private static final String ACCOUNT_ROWS = """
        select a.id, a.email, a.name, a.enabled, a.created_at, a.must_change_password, a.registration_source, a.email_verified_at,
            w.plan, w.credits - w.held as available
        from studio_account a join studio_wallet w on w.account_id = a.id
        """;

    private final ReleaseIdentity identity;
    private final ReleaseAdminOperations admin;
    private final ReleaseAdminReferences references;
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);

    ReleaseUserAccountAdminController(ReleaseIdentity identity, ReleaseAdminOperations admin,
                                      ReleaseAdminReferences references, JdbcTemplate db,
                                      PlatformTransactionManager transactionManager) {
        this.identity = identity;
        this.admin = admin;
        this.references = references;
        this.db = db;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    record Account(String id, String email, String name, boolean enabled, String plan, String available,
                   OffsetDateTime createdAt, boolean mustChangePassword, String registrationSource, OffsetDateTime emailVerifiedAt) {}
    record Page(List<Account> items, String nextCursor) {}
    record CreateAccount(String email, String name, String reason) {}
    record StatusChange(Boolean enabled, String reason) {}
    record ResetPassword(String reason) {}
    record AccountChange(Account account) {}
    record TemporaryCredentials(Account account, String temporaryPassword, OffsetDateTime temporaryPasswordExpiresAt) {
        @Override
        public String toString() {
            return "TemporaryCredentials[redacted]";
        }
    }

    private record AccountRow(UUID id, String email, String name, boolean enabled, String plan, String available,
                              OffsetDateTime createdAt, boolean mustChangePassword, String registrationSource, OffsetDateTime emailVerifiedAt) {}

    @GetMapping
    public Page list(HttpServletRequest request, @RequestParam(required = false) String q,
                     @RequestParam(name = "plan", required = false) String requestedPlan,
                     @RequestParam(required = false) String status,
                     @RequestParam(defaultValue = "25") int limit, @RequestParam(required = false) String before) {
        identity.requireAdmin(request);
        if (limit < 1 || limit > MAX_PAGE_SIZE) throw invalid("每页账号数量须为 1 至 50");

        StringBuilder sql = new StringBuilder(ACCOUNT_ROWS).append("where true");
        List<Object> args = new ArrayList<>();
        if (q != null && !q.isBlank()) {
            String query = text(q, 254, "搜索内容须在 254 个字符以内");
            sql.append(" and (strpos(lower(a.email), lower(?)) > 0 or strpos(lower(a.name), lower(?)) > 0)");
            args.add(query);
            args.add(query);
        }
        if (requestedPlan != null) {
            sql.append(" and w.plan = ?");
            args.add(plan(requestedPlan));
        }
        if (status != null) {
            sql.append(" and a.enabled = ?");
            args.add("ACTIVE".equals(choice(status, STATUSES, "账户状态无效")));
        }
        if (before != null) {
            sql.append(" and (a.created_at, a.id) < (select p.created_at, p.id from studio_account p where p.id = ?)");
            try {
                args.add(references.decode(PAGE_SCOPE, before));
            } catch (ApiException malformed) {
                throw invalid("账号列表分页位置无效");
            }
        }
        sql.append(" order by a.created_at desc, a.id desc limit ?");
        args.add(limit + 1);
        List<AccountRow> rows = db.query(sql.toString(), ReleaseUserAccountAdminController::row, args.toArray());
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
            OffsetDateTime expires = db.query("""
                insert into studio_account (id, email, name, password_hash, must_change_password, temporary_password_expires_at)
                values (?, ?, ?, ?, true, clock_timestamp() + interval '24 hours')
                on conflict (email) do nothing
                returning temporary_password_expires_at
                """, (rs, index) -> rs.getObject(1, OffsetDateTime.class), accountId, email, name, hash)
                    .stream().findFirst().orElseThrow(() -> conflict("USER_ACCOUNT_EXISTS", "该邮箱已创建用户账号"));
            db.update("insert into studio_wallet (account_id) values (?)", accountId);
            admin.audit(actor, "USER_ACCOUNT_CREATED", ACCOUNT_SCOPE, accountId, note, Map.of());
            return new TemporaryCredentials(get(accountId), password, expires);
        });
    }

    @PostMapping("/{id}/status")
    @Transactional
    public AccountChange status(HttpServletRequest request, @PathVariable String id, @RequestBody StatusChange body) {
        UUID actor = identity.requireAdmin(request);
        UUID accountId = references.decode(ACCOUNT_SCOPE, id);
        if (body.enabled() == null) throw invalid("请选择账户状态");
        String note = reason(body.reason());
        boolean previous = lockAccount(accountId);
        boolean enabled = body.enabled();
        if (previous != enabled) {
            db.update("update studio_account set enabled = ? where id = ?", enabled, accountId);
            if (!enabled) revokeSessions(accountId);
            admin.audit(actor, enabled ? "USER_ACCOUNT_ENABLED" : "USER_ACCOUNT_DISABLED", ACCOUNT_SCOPE, accountId, note, Map.of());
        }
        return new AccountChange(get(accountId));
    }

    @PostMapping("/{id}/reset-password")
    public TemporaryCredentials reset(HttpServletRequest request, @PathVariable String id, @RequestBody ResetPassword body) {
        UUID actor = identity.requireAdmin(request);
        UUID accountId = references.decode(ACCOUNT_SCOPE, id);
        String note = reason(body.reason());
        identity.limitUserAccountCredentialWrites(actor);
        String password = ReleaseTemporaryPasswords.generate();
        String hash = passwords.encode(password);
        return transactions.execute(status -> {
            lockAccount(accountId);
            OffsetDateTime expires = db.queryForObject("""
                update studio_account
                set password_hash = ?, must_change_password = true, temporary_password_expires_at = clock_timestamp() + interval '24 hours'
                where id = ? returning temporary_password_expires_at
                """, (rs, index) -> rs.getObject(1, OffsetDateTime.class), hash, accountId);
            revokeSessions(accountId);
            admin.audit(actor, "USER_PASSWORD_RESET", ACCOUNT_SCOPE, accountId, note, Map.of());
            return new TemporaryCredentials(get(accountId), password, expires);
        });
    }

    private Account get(UUID accountId) {
        return db.query(ACCOUNT_ROWS + "where a.id = ?", ReleaseUserAccountAdminController::row, accountId)
            .stream().findFirst().map(this::view).orElseThrow(ReleaseInput::missing);
    }

    private boolean lockAccount(UUID accountId) {
        // Login and user password changes acquire this same account-row lock before mutating sessions.
        return db.query("select enabled from studio_account where id = ? for no key update",
                (rs, index) -> rs.getBoolean(1), accountId).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    private void revokeSessions(UUID accountId) {
        db.update("delete from studio_user_session where account_id = ?", accountId);
    }

    private static AccountRow row(ResultSet rs, int ignored) throws SQLException {
        return new AccountRow(rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("name"),
            rs.getBoolean("enabled"), rs.getString("plan"), ReleaseAmount.text(rs.getBigDecimal("available")),
            rs.getObject("created_at", OffsetDateTime.class), rs.getBoolean("must_change_password"),
            rs.getString("registration_source"), rs.getObject("email_verified_at", OffsetDateTime.class));
    }

    private Account view(AccountRow row) {
        return new Account(references.encode(ACCOUNT_SCOPE, row.id()), row.email(), row.name(), row.enabled(),
            row.plan(), row.available(), row.createdAt(), row.mustChangePassword(), row.registrationSource(), row.emailVerifiedAt());
    }
}
