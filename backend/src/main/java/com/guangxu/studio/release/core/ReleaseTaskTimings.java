package com.guangxu.studio.release.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile("release & worker")
public class ReleaseTaskTimings {
    private final JdbcTemplate db;

    ReleaseTaskTimings(JdbcTemplate db) {
        this.db = db;
    }

    public boolean startPreparation(UUID id, UUID lease) {
        return mark(id, lease, "preparation_started_at");
    }

    public boolean startDelivery(UUID id, UUID lease) {
        return mark(id, lease, "delivery_started_at");
    }

    private boolean mark(UUID id, UUID lease, String column) {
        return db.update("""
            update studio_generation_task set %1$s = coalesce(%1$s, clock_timestamp()),
                lease_until = clock_timestamp() + interval '3 minutes'
            where id = ? and status = 'RUNNING' and lease_id = ? and lease_until > clock_timestamp()
            """.formatted(column), id, lease) == 1;
    }

    static Map<String, Long> read(ResultSet row) throws SQLException {
        var timings = new LinkedHashMap<String, Long>();
        var started = row.getObject("generation_started_at", OffsetDateTime.class);
        var delivery = row.getObject("delivery_started_at", OffsetDateTime.class);
        duration(timings, "queueMs", row.getObject("created_at", OffsetDateTime.class),
            row.getObject("first_claimed_at", OffsetDateTime.class));
        duration(timings, "productPreparationMs", row.getObject("preparation_started_at", OffsetDateTime.class), started);
        duration(timings, "providerGenerationMs", started, delivery);
        if ("SUCCEEDED".equals(row.getString("status"))) {
            duration(timings, "deliveryMs", delivery, row.getObject("completed_at", OffsetDateTime.class));
        }
        return timings;
    }

    private static void duration(Map<String, Long> timings, String name, OffsetDateTime from, OffsetDateTime to) {
        if (from != null && to != null && !to.isBefore(from)) {
            timings.put(name, Duration.between(from, to).toMillis());
        }
    }
}
