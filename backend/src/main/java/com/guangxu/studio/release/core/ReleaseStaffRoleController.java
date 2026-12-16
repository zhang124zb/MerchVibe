package com.guangxu.studio.release.core;

import static com.guangxu.studio.release.core.ReleaseInput.*;

import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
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
@RequestMapping("/api/admin/v1/admin-accounts")
class ReleaseStaffRoleController {
    private static final String SCOPE = "staff-account";
    private static final Set<String> MANAGED_ROLES = Set.of("ADMIN", "PUBLISHER");
    private final ReleaseIdentity identity;
    private final ReleaseAdminReferences refs;
    private final ReleaseAdminOperations operations;
    private final JdbcTemplate db;

    ReleaseStaffRoleController(ReleaseIdentity identity, ReleaseAdminReferences refs,
            ReleaseAdminOperations operations, JdbcTemplate db) {
        this.identity = identity;
        this.refs = refs;
        this.operations = operations;
        this.db = db;
    }

    record Account(String id, String name, String email, String role, boolean enabled, boolean editable) {}
    record Change(String expectedRole, String role, String reason) {}

    @GetMapping
    List<Account> list(HttpServletRequest request, @RequestParam(defaultValue = "") String q) {
        UUID actor = identity.requireAdmin(request);
        String search = q.isBlank() ? "" : text(q, 254, "搜索内容须在 254 个字符以内");
        return db.query("""
            select id, name, email, role, enabled, provisioned_by is null and not must_change_password as staff
            from studio_admin_account
            where strpos(lower(email), lower(?)) > 0 or strpos(lower(name), lower(?)) > 0
            order by created_at desc, id limit 100
            """, (row, index) -> {
                UUID id = row.getObject("id", UUID.class);
                String role = row.getString("role");
                boolean enabled = row.getBoolean("enabled");
                return new Account(refs.encode(SCOPE, id), row.getString("name"), row.getString("email"), role, enabled,
                    enabled && !id.equals(actor) && row.getBoolean("staff") && MANAGED_ROLES.contains(role));
            }, search, search);
    }

    @PostMapping("/{id}/role")
    @Transactional
    Map<String, Object> change(HttpServletRequest request, @PathVariable String id, @RequestBody Change body) {
        UUID actor = identity.requireAdmin(request);
        UUID target = refs.decode(SCOPE, id);
        identity.lockAdminRoleChange(request, actor, target);
        String expected = choice(body.expectedRole(), MANAGED_ROLES, "请选择当前后台角色");
        String next = choice(body.role(), MANAGED_ROLES, "请选择管理员或发布员角色");
        String note = reason(body.reason());
        if (expected.equals(next)) throw invalid("请选择不同的角色");
        if (!Boolean.TRUE.equals(db.queryForObject("select public.studio_change_release_admin_role(?, ?, ?, ?)",
                Boolean.class, actor, target, expected, next))) {
            throw conflict("STAFF_ROLE_CHANGE_CONFLICT", "账号的角色、状态或权限已变化，请刷新后再操作");
        }
        operations.audit(actor, "STAFF_ROLE_CHANGED", SCOPE, target, note, Map.of("previousRole", expected, "newRole", next));
        return Map.of("role", next);
    }
}
