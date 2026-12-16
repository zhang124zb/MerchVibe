package com.guangxu.studio.release.auth;

import java.util.UUID;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile("release & provision-admin")
class ProvisionReleaseAdmin implements ApplicationRunner {

    private final JdbcTemplate jdbc;
    private final Environment environment;

    ProvisionReleaseAdmin(JdbcTemplate jdbc, Environment environment) {
        this.jdbc = jdbc;
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments args) {
        String email = ReleaseIdentity.normalizeEmail(environment.getRequiredProperty("STUDIO_BOOTSTRAP_ADMIN_EMAIL"));
        String name = ReleaseIdentity.normalizeName(environment.getRequiredProperty("STUDIO_BOOTSTRAP_ADMIN_NAME"));
        String requestedRole = environment.getProperty("STUDIO_BOOTSTRAP_ADMIN_ROLE", "").strip();
        String role = requestedRole.isEmpty() ? null : requestedRole;
        if (role != null && !role.equals("ADMIN") && !role.equals("PUBLISHER") && !role.equals("SUPPORT")) {
            throw new IllegalStateException("STUDIO_BOOTSTRAP_ADMIN_ROLE must be ADMIN, PUBLISHER or SUPPORT");
        }
        String hash = ProvisionPasswords.readHash(environment, "STUDIO_BOOTSTRAP_ADMIN_PASSWORD_HASH");
        int inserted = jdbc.update("""
                INSERT INTO studio_admin_account (id, email, name, password_hash, role)
                VALUES (?, ?, ?, ?, COALESCE(?, 'ADMIN')) ON CONFLICT (email) DO NOTHING
                """, UUID.randomUUID(), email, name, hash, role);
        if (inserted == 0 && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT name = ? AND password_hash = ? AND enabled AND role = COALESCE(?, role)
                FROM studio_admin_account WHERE email = ?
                """, Boolean.class, name, hash, role, email))) {
            throw new IllegalStateException("An administrator with different settings already uses this email");
        }
    }
}
