package com.guangxu.studio.release.auth;

import java.util.UUID;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("release & provision-user")
final class ProvisionReleaseUser implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final Environment environment;
    private final TransactionTemplate transactions;

    ProvisionReleaseUser(JdbcTemplate jdbc, Environment environment, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.environment = environment;
        transactions = new TransactionTemplate(manager);
    }

    @Override
    public void run(ApplicationArguments args) {
        String email = ReleaseIdentity.normalizeEmail(environment.getRequiredProperty("STUDIO_BOOTSTRAP_USER_EMAIL"));
        String name = ReleaseIdentity.normalizeName(environment.getRequiredProperty("STUDIO_BOOTSTRAP_USER_NAME"));
        String hash = ProvisionPasswords.readHash(environment, "STUDIO_BOOTSTRAP_USER_PASSWORD_HASH");
        transactions.executeWithoutResult(status -> {
            UUID account = UUID.randomUUID();
            int inserted = jdbc.update("""
                INSERT INTO studio_account (id, email, name, password_hash) VALUES (?, ?, ?, ?)
                ON CONFLICT (email) DO NOTHING
                """, account, email, name, hash);
            if (inserted == 1) {
                jdbc.update("INSERT INTO studio_wallet (account_id) VALUES (?)", account);
            } else if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT a.name = ? AND a.password_hash = ? AND a.enabled AND w.account_id IS NOT NULL
                FROM studio_account a LEFT JOIN studio_wallet w ON w.account_id = a.id WHERE a.email = ?
                """, Boolean.class, name, hash, email))) {
                throw new IllegalStateException("An internal account with different settings already uses this email");
            }
        });
    }
}
