package com.guangxu.studio.release.core;

import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("release & admin-api")
class ReleaseAdminBillingController {
    private final JdbcTemplate db;
    private final ReleaseIdentity identity;
    private final ReleaseAdminReferences refs;

    ReleaseAdminBillingController(JdbcTemplate db, ReleaseIdentity identity, ReleaseAdminReferences refs) {
        this.db = db;
        this.identity = identity;
        this.refs = refs;
    }

    record BillingOrder(String id, String account, String kind, int amountFen, String status,
                         OffsetDateTime createdAt, OffsetDateTime paidAt, Boolean oldBalanceSettled) {}
    record BillingRefund(String id, String order, String account, int amountFen, String status, OffsetDateTime createdAt) {}

    @GetMapping("/api/admin/v1/billing")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> billing(HttpServletRequest request, @RequestParam(defaultValue = "0") int page) {
        identity.requireAdmin(request);
        if (page < 0 || page > 100000) throw ReleaseInput.invalid("分页超出范围");
        int offset = page * 50;
        var orders = db.query("""
            select o.id,o.account_id,o.kind,o.amount_fen,o.status,o.created_at,o.paid_at,e.old_balance_settled
            from studio_billing_order o left join studio_billing_enterprise e on e.opening_order_id=o.id
            order by o.created_at desc,o.id desc limit 50 offset ?
            """,(row,n)->new BillingOrder(refs.encode("billing-order",row.getObject(1,UUID.class)),
                refs.encode("account",row.getObject(2,UUID.class)),row.getString(3),row.getInt(4),row.getString(5),
                row.getObject(6,OffsetDateTime.class),row.getObject(7,OffsetDateTime.class),row.getObject(8,Boolean.class)),offset);
        var refunds = db.query("""
            select r.id,o.id,o.account_id,r.amount_fen,r.status,r.created_at
            from studio_billing_refund r join studio_billing_order o on o.id=r.opening_order_id
            order by r.created_at desc,r.id desc limit 50 offset ?
            """,(row,n)->new BillingRefund(refs.encode("billing-refund",row.getObject(1,UUID.class)),
                refs.encode("billing-order",row.getObject(2,UUID.class)),refs.encode("account",row.getObject(3,UUID.class)),
                row.getInt(4),row.getString(5),row.getObject(6,OffsetDateTime.class)),offset);
        var totals = db.queryForMap("""
            select (select coalesce(sum(amount_fen),0) from studio_billing_order where status='PAID') as "paidFen",
                (select coalesce(sum(amount_fen),0) from studio_billing_refund where status='REFUNDED') as "refundedFen",
                (select count(*) from studio_billing_refund where status='PENDING') as "pendingRefunds",
                (select count(*) from studio_billing_enterprise where not old_balance_settled) as "pendingUpgrades"
            """);
        return Map.of("orders",orders,"refunds",refunds,"totals",totals);
    }
}

