package com.guangxu.studio.release.core;

import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.invalid;
import static com.guangxu.studio.release.core.ReleaseInput.missing;

@RestController
@Profile("release & user-api")
class ReleaseWalletController {
    private static final int MAX_PAGE_SIZE = 30;
    private static final String ENTRIES = """
        select l.id, l.operation, l.amount, l.created_at,
               case when l.prompt_usage_id is not null then 'PROMPT' else m.type end as generation_type
        from studio_wallet_ledger l
        left join studio_generation_task t on t.id = l.task_id and t.account_id = l.account_id
        left join studio_generation_quote q on q.id = t.quote_id and q.account_id = l.account_id
        left join studio_model_revision m on m.id = q.model_id
        where l.account_id = ? and l.operation in ('GRANT', 'CAPTURE', 'SIGNUP_BONUS')
        """;
    private static final String ORDER = " order by l.created_at desc, l.id desc limit ?";
    private static final Base64.Encoder CURSOR_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder CURSOR_DECODER = Base64.getUrlDecoder();

    private final ReleaseIdentity identity;
    private final JdbcTemplate db;

    ReleaseWalletController(ReleaseIdentity identity, JdbcTemplate db) {
        this.identity = identity;
        this.db = db;
    }

    record Entry(String id, String kind, String points, OffsetDateTime createdAt, String generationType) {}
    record Page(String available, String held, List<Entry> entries, String nextCursor) {}
    private record Balance(String available, String held) {}

    @GetMapping("/api/v1/wallet")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page wallet(HttpServletRequest request, @RequestParam(defaultValue = "3") int limit,
                       @RequestParam(required = false) String before) {
        var account = identity.requireUser(request);
        if (limit < 1 || limit > MAX_PAGE_SIZE) throw invalid("每页余额明细须为 1 到 30 条");
        var balance = db.query("""
            select w.credits - w.held - coalesce((
                select sum(l.available) from studio_billing_lot l where l.account_id=w.account_id
                    and l.upgrade_id is null and l.expires_at<=clock_timestamp()
            ),0) as available, w.held
            from studio_wallet w where w.account_id = ?
            """,
            (row, index) -> new Balance(ReleaseAmount.text(row.getBigDecimal("available")),
                ReleaseAmount.text(row.getBigDecimal("held"))), account)
            .stream().findFirst().orElseThrow(ReleaseInput::missing);
        List<Entry> entries;
        if (before == null) {
            entries = db.query(ENTRIES + ORDER, this::entry, account, limit + 1);
        } else {
            long id = decodeCursor(before);
            // Resolve the cursor inside this account and the visible entries only.
            var anchor = db.query("""
                select created_at from studio_wallet_ledger
                where id = ? and account_id = ? and operation in ('GRANT', 'CAPTURE', 'SIGNUP_BONUS')
                """, (row, index) -> row.getObject("created_at", OffsetDateTime.class), id, account)
                .stream().findFirst().orElseThrow(() -> invalid("余额明细分页位置无效，请刷新后重试"));
            entries = db.query(ENTRIES + " and (l.created_at, l.id) < (?, ?)" + ORDER,
                this::entry, account, anchor, id, limit + 1);
        }
        int count = Math.min(entries.size(), limit);
        String next = entries.size() > limit ? entries.get(count - 1).id() : null;
        return new Page(balance.available(), balance.held(), entries.subList(0, count), next);
    }

    private Entry entry(ResultSet row, int ignored) throws SQLException {
        return new Entry(encodeCursor(row.getLong("id")), "CAPTURE".equals(row.getString("operation")) ? "CONSUMPTION" : "CREDIT",
            ReleaseAmount.text(row.getBigDecimal("amount")), row.getObject("created_at", OffsetDateTime.class),
            row.getString("generation_type"));
    }

    private static String encodeCursor(long id) {
        return CURSOR_ENCODER.encodeToString(ByteBuffer.allocate(Long.BYTES).putLong(id).array());
    }

    private static long decodeCursor(String cursor) {
        if (cursor.length() == 11) {
            try {
                var bytes = CURSOR_DECODER.decode(cursor);
                if (bytes.length == Long.BYTES) {
                    long id = ByteBuffer.wrap(bytes).getLong();
                    if (id > 0 && encodeCursor(id).equals(cursor)) return id;
                }
            } catch (IllegalArgumentException malformed) {
                // Use the same response for every malformed cursor.
            }
        }
        throw invalid("余额明细分页位置无效，请刷新后重试");
    }
}
