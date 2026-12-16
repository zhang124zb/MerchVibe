package com.guangxu.studio.release.core;

import static com.guangxu.studio.release.core.ReleaseInput.conflict;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;
import static com.guangxu.studio.release.core.ReleaseInput.missing;

import com.guangxu.studio.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("release & user-api")
public class ReleaseBilling {
    private static final List<Integer> STANDARD_YUAN = List.of(10, 50, 100, 500, 1000);
    private static final int ENTERPRISE_YUAN = 5000;
    private static final String OPEN = "ENTERPRISE_OPEN";
    private static final String RECHARGE = "RECHARGE";
    private static final String REFILL = "ENTERPRISE_REFILL";
    private final JdbcTemplate db;
    private final boolean sandbox;
    private final int enterpriseTermDays;
    private final String enterprisePlan;
    private final List<Integer> refillAmounts;
    private final Map<String, BigDecimal> gifts;

    record Order(UUID id, String kind, int amountFen, BigDecimal basePoints, BigDecimal giftPoints,
                 String status, OffsetDateTime createdAt, OffsetDateTime expiresAt,
                 OffsetDateTime paidAt, String paymentRef) {}
    record Offer(String kind, int amountYuan, BigDecimal basePoints, BigDecimal giftPoints) {}
    record Lot(long id, BigDecimal points, int oldPriceFen, BigDecimal issued) {
        int refundFen() {
            return BigDecimal.valueOf(oldPriceFen).multiply(points).divide(issued, 0, RoundingMode.DOWN).intValueExact();
        }
    }
    record Wallet(String plan, BigDecimal available, BigDecimal held) {}
    record Entitlement(UUID openingOrder, OffsetDateTime endsAt, boolean oldBalanceSettled) {}
    record Refund(UUID id, UUID openingOrderId, long lotId, BigDecimal points, int amountFen, String status) {}

    ReleaseBilling(JdbcTemplate db,
        @Value("${STUDIO_BILLING_SANDBOX_ENABLED:false}") boolean sandbox,
        @Value("${STUDIO_ENTERPRISE_TERM_DAYS:365}") int enterpriseTermDays,
        @Value("${STUDIO_ENTERPRISE_GENERATION_PLAN:FLAGSHIP}") String enterprisePlan,
        @Value("${STUDIO_ENTERPRISE_REFILL_YUAN:500,1000,5000}") String refillAmounts,
        @Value("${STUDIO_BILLING_GIFTS:}") String giftConfig) {
        this.db = db;
        this.sandbox = sandbox;
        if (enterpriseTermDays < 1 || enterpriseTermDays > 3650) throw new IllegalArgumentException("Invalid enterprise term");
        this.enterpriseTermDays = enterpriseTermDays;
        if (!List.of("PRO","FLAGSHIP").contains(enterprisePlan)) throw new IllegalArgumentException("Invalid enterprise generation plan");
        this.enterprisePlan = enterprisePlan;
        this.refillAmounts = List.of(refillAmounts.split(",")).stream().map(String::strip).map(Integer::valueOf)
            .peek(value -> { if (value < 10 || value > 100000) throw new IllegalArgumentException("Invalid enterprise refill"); })
            .distinct().sorted().toList();
        var configuredGifts = new HashMap<String, BigDecimal>();
        if (!giftConfig.isBlank()) {
            for (String setting : giftConfig.split(",")) {
                String[] fields = setting.strip().split(":");
                if (fields.length != 3 || !List.of("FREE", "BASIC", "PRO", "FLAGSHIP").contains(fields[0])
                    || !STANDARD_YUAN.contains(Integer.parseInt(fields[1]))) {
                    throw new IllegalArgumentException("Gift format is PLAN:AMOUNT_YUAN:GIFT_POINTS");
                }
                BigDecimal gift = new BigDecimal(fields[2]).setScale(2, RoundingMode.UNNECESSARY);
                if (gift.signum() < 0 || gift.compareTo(new BigDecimal("100000")) > 0
                    || configuredGifts.put(fields[0] + ":" + fields[1], gift) != null) {
                    throw new IllegalArgumentException("Invalid or duplicate billing gift");
                }
            }
        }
        gifts = Map.copyOf(configuredGifts);
    }

    public static boolean enterprise(JdbcTemplate db, UUID account) {
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists (select 1 from studio_billing_enterprise where account_id=? and ends_at>clock_timestamp())
            """, Boolean.class, account));
    }

    public static void expire(JdbcTemplate db, UUID account) {
        db.queryForObject("select studio_billing_expire(?)", Integer.class, account);
    }

    boolean sandboxEnabled() {
        return sandbox;
    }

    @Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT1M")
    @Transactional
    public void cleanUp() {
        db.query("""
            select w.account_id from studio_wallet w where
                exists(select 1 from studio_billing_order where account_id=w.account_id
                    and status='PENDING' and expires_at<=clock_timestamp())
                or exists(select 1 from studio_billing_lot where account_id=w.account_id and upgrade_id is null
                    and available>0 and expires_at<=clock_timestamp())
            order by w.account_id limit 50 for update of w skip locked
            """, (row,n)->row.getObject(1,UUID.class)).forEach(this::prepare);
    }

    @Transactional
    public Map<String, Object> overview(UUID account) {
        Wallet wallet = prepare(account);
        Entitlement entitlement = entitlement(account);
        var offers = new ArrayList<Offer>();
        if (entitlement == null) {
            STANDARD_YUAN.forEach(amount -> offers.add(offer(RECHARGE, amount, wallet.plan())));
            offers.add(offer(OPEN, ENTERPRISE_YUAN, wallet.plan()));
        } else {
            refillAmounts.forEach(amount -> offers.add(offer(REFILL, amount, wallet.plan())));
        }
        var view = new LinkedHashMap<String, Object>();
        view.put("sandbox", sandbox);
        view.put("plan", wallet.plan());
        view.put("offers", offers);
        view.put("enterprise", entitlement);
        view.put("available", wallet.available());
        view.put("held", wallet.held());
        view.put("upgradeLocked", db.queryForObject("""
            select coalesce(sum(available),0) from studio_billing_lot where account_id=? and upgrade_id is not null
            """, BigDecimal.class, account));
        view.put("estimatedRefundFen", previewLots(account).stream().mapToLong(Lot::refundFen).sum());
        view.put("lots", db.queryForList("""
            select origin, available, reserved, expires_at as "expiresAt", upgrade_id is not null as "upgradeLocked"
            from studio_billing_lot where account_id=? and (available>0 or reserved>0) order by expires_at,id limit 100
            """, account));
        view.put("events", db.queryForList("""
            select kind, points, occurred_at as "occurredAt"
            from studio_billing_event where account_id=? order by id desc limit 40
            """, account));
        view.put("orders", db.query("""
            select * from studio_billing_order where account_id=? order by created_at desc,id desc limit 50
            """, (row, n) -> readOrder(row), account));
        view.put("refunds", db.query("""
            select r.* from studio_billing_refund r join studio_billing_order o on o.id=r.opening_order_id
            where o.account_id=? order by r.created_at desc,r.id desc limit 50
            """, (row, n) -> readRefund(row), account));
        return view;
    }

    @Transactional
    public Order create(UUID account, UUID key, String kind, int yuan, boolean upgrade, boolean oldBalanceConsent) {
        requireSandbox();
        if (key == null || kind == null) throw invalid("缺少订单类型或请求标识");
        Wallet wallet = prepare(account);
        var prior = db.query("""
            select * from studio_billing_order where account_id=? and request_key=?
            """, (row, n) -> readOrder(row), account, key);
        if (!prior.isEmpty()) {
            Order existing = prior.getFirst();
            if (!existing.kind().equals(kind) || existing.amountFen() / 100 != yuan) {
                throw conflict("IDEMPOTENCY_CONFLICT", "提交标识已用于其他订单");
            }
            return existing;
        }
        boolean enterprise = entitlement(account) != null;
        if (OPEN.equals(kind)) {
            if (!upgrade || yuan != ENTERPRISE_YUAN || enterprise) throw invalid("企业开通须明确选择并一次支付 5000 元");
            if (wallet.held().signum() > 0) throw conflict("BILLING_HOLD_ACTIVE", "请先结清正在冻结积分的任务或订单");
            if (wallet.available().signum() > 0 && !oldBalanceConsent) {
                throw conflict("OLD_BALANCE_CONFIRMATION_REQUIRED", "请确认旧积分锁定和开通后退款处理");
            }
            requireNoPending(account);
        } else {
            if (enterprise ? !REFILL.equals(kind) || !refillAmounts.contains(yuan)
                : !RECHARGE.equals(kind) || !STANDARD_YUAN.contains(yuan)) throw invalid("当前账户不支持此充值档位");
            requireNoPending(account);
        }
        Offer offer = offer(kind, yuan, wallet.plan());
        UUID id = UUID.randomUUID();
        db.update("""
            insert into studio_billing_order(id,account_id,request_key,kind,amount_fen,base_points,gift_points)
            values (?,?,?,?,?,?,?)
            """, id,account,key,kind,Math.multiplyExact(yuan,100),offer.basePoints(),offer.giftPoints());
        if (OPEN.equals(kind) && wallet.available().signum() > 0) {
            db.update("""
                with locked as (update studio_billing_lot set upgrade_id=?
                    where account_id=? and available>0 and upgrade_id is null returning id,available)
                insert into studio_billing_event(account_id,lot_id,kind,points)
                select ?,id,'UPGRADE_LOCK',available from locked
                """,id,account,account);
            db.update("update studio_wallet set held=held+? where account_id=?",wallet.available(),account);
        }
        return order(account,id);
    }

    @Transactional
    public Order sandboxPay(UUID account, UUID id) {
        requireSandbox();
        prepare(account);
        Order order = order(account,id);
        return accept(account,order,order.amountFen(),"sandbox:" + id);
    }

    @Transactional
    public Order sandboxCallback(UUID id, int amountFen, String paymentRef) {
        requireSandbox();
        if (id == null || paymentRef == null || !paymentRef.matches("[a-zA-Z0-9:_-]{1,100}")) {
            throw invalid("支付回执无效");
        }
        UUID account = db.query("select account_id from studio_billing_order where id=?",
            (row,n) -> row.getObject(1,UUID.class),id).stream().findFirst().orElseThrow(ReleaseInput::missing);
        prepare(account);
        return accept(account,order(account,id),amountFen,paymentRef);
    }

    private Order accept(UUID account, Order order, int amount, String reference) {
        if (amount != order.amountFen()) throw invalid("支付金额与订单不符");
        if ("PAID".equals(order.status())) {
            if (!reference.equals(order.paymentRef())) throw conflict("PAYMENT_REFERENCE_CONFLICT", "此订单已绑定其他支付回执");
            return order;
        }
        if (!"PENDING".equals(order.status())) throw conflict("ORDER_CLOSED", "订单已关闭");
        db.queryForObject("select 1 from pg_advisory_xact_lock(hashtextextended(?, 981444))", Integer.class, reference);
        OffsetDateTime confirmed = db.queryForObject("select clock_timestamp()",OffsetDateTime.class);
        if (!confirmed.isBefore(order.expiresAt())) throw conflict("ORDER_CLOSED","订单已到期");
        int changed = db.update("""
            update studio_billing_order set status='PAID',paid_at=?,payment_ref=?
            where id=? and status='PENDING' and not exists(select 1 from studio_billing_order where payment_ref=?)
            """,confirmed,reference,order.id(),reference);
        if (changed != 1) throw conflict("PAYMENT_REFERENCE_CONFLICT", "支付回执已使用");
        if (OPEN.equals(order.kind())) {
            db.update("""
                insert into studio_billing_enterprise(opening_order_id,account_id,started_at,ends_at,generation_plan,old_balance_settled)
                values(?,?,?,?,?,not exists(select 1 from studio_billing_lot where upgrade_id=? and available>0))
                """,order.id(),account,confirmed,confirmed.plusDays(enterpriseTermDays),enterprisePlan,order.id());
            expireLocked(account,order.id(),confirmed);
        }
        BigDecimal issued = order.basePoints().add(order.giftPoints());
        Long lot = db.queryForObject("""
            insert into studio_billing_lot(account_id,purchase_id,origin,issued,available,credited_at,expires_at)
            values(?,?,'PURCHASE',?,?,?,studio_billing_year(?)) returning id
            """,Long.class,account,order.id(),issued,issued,confirmed,confirmed);
        db.update("update studio_wallet set credits=credits+? where account_id=?",issued,account);
        event(account,lot,"RECHARGE",issued);
        ReleaseNotificationEvents.rechargeCredited(db,account,order.id(),issued);
        return order(account,order.id());
    }

    @Transactional
    public Order cancel(UUID account, UUID id) {
        requireSandbox();
        prepare(account);
        Order order = order(account,id);
        if ("PAID".equals(order.status())) throw conflict("ORDER_PAID","已支付订单不能取消");
        if ("PENDING".equals(order.status())) close(account, order);
        return order(account,id);
    }

    @Transactional
    public List<Refund> requestRefund(UUID account, UUID opening) {
        requireSandbox();
        prepare(account);
        Order order = order(account,opening);
        if (!OPEN.equals(order.kind()) || !"PAID".equals(order.status())) throw conflict("ENTERPRISE_PAYMENT_REQUIRED","企业实收开通后才能申请旧积分退款");
        for (Lot lot : lockedLots(opening)) {
            db.update("""
                insert into studio_billing_refund(id,opening_order_id,lot_id,points,amount_fen)
                values(?,?,?,?,?) on conflict(lot_id) do nothing
                """,UUID.randomUUID(),opening,lot.id(),lot.points(),lot.refundFen());
        }
        for (Refund refund : refunds(opening)) {
            if (refund.amountFen() == 0 && "PENDING".equals(refund.status())) complete(account,refund,"zero:" + refund.id());
        }
        finishOldBalance(opening);
        return refunds(opening);
    }

    @Transactional
    public List<Refund> sandboxRefund(UUID account, UUID opening) {
        requireSandbox();
        prepare(account);
        Order order = order(account,opening);
        if (!OPEN.equals(order.kind()) || !"PAID".equals(order.status())) throw conflict("ENTERPRISE_PAYMENT_REQUIRED","企业实收开通后才能确认旧积分退款");
        List<Refund> refunds = refunds(opening);
        if (refunds.isEmpty() && !lockedLots(opening).isEmpty()) {
            throw conflict("REFUND_REQUEST_REQUIRED", "请先申请旧积分退款");
        }
        for (Refund refund : refunds) {
            if ("PENDING".equals(refund.status())) complete(account,refund,"sandbox-refund:" + refund.id());
        }
        finishOldBalance(opening);
        return refunds(opening);
    }

    private void complete(UUID account, Refund refund, String reference) {
        int changed = db.update("""
            update studio_billing_refund set status='REFUNDED',refunded_at=clock_timestamp(),provider_ref=?
            where id=? and status='PENDING'
            """,reference,refund.id());
        if (changed == 0) return;
        int lots = db.update("""
            update studio_billing_lot set available=0,upgrade_id=null
            where id=? and account_id=? and upgrade_id=? and available=?
            """,refund.lotId(),account,refund.openingOrderId(),refund.points());
        if (lots != 1) throw new IllegalStateException("Refund credit lot changed");
        db.update("update studio_wallet set held=held-?,credits=credits-? where account_id=?",
            refund.points(),refund.points(),account);
        event(account,refund.lotId(),"REFUND",refund.points());
    }

    private void expireLocked(UUID account, UUID opening, OffsetDateTime confirmed) {
        BigDecimal expired = db.queryForObject("""
            with due as (select id,available from studio_billing_lot where upgrade_id=? and expires_at<=? and available>0),
            expired as (update studio_billing_lot l set available=0,upgrade_id=null from due
                where l.id=due.id returning l.id,due.available),
            logged as (insert into studio_billing_event(account_id,lot_id,kind,points)
                select ?,id,'EXPIRE',available from expired returning points)
            select coalesce(sum(points),0) from logged
            """,BigDecimal.class,opening,confirmed,account);
        db.update("update studio_wallet set held=held-?,credits=credits-? where account_id=?",expired,expired,account);
        finishOldBalance(opening);
    }

    private void finishOldBalance(UUID opening) {
        db.update("""
            update studio_billing_enterprise set old_balance_settled=true where opening_order_id=?
            and not exists (select 1 from studio_billing_lot where upgrade_id=? and available>0)
            """,opening,opening);
    }

    private void close(UUID account, Order order) {
        if (db.update("update studio_billing_order set status='CANCELED' where id=? and status='PENDING'",order.id()) != 1) return;
        if (!OPEN.equals(order.kind())) return;
        BigDecimal released = db.queryForObject("""
            with unlocked as (update studio_billing_lot set upgrade_id=null
                where upgrade_id=? and available>0 returning id,available),
            logged as (insert into studio_billing_event(account_id,lot_id,kind,points)
                select ?,id,'UPGRADE_RELEASE',available from unlocked returning points)
            select coalesce(sum(points),0) from logged
            """,BigDecimal.class,order.id(),account);
        db.update("update studio_wallet set held=held-? where account_id=?",released,account);
    }

    private Wallet prepare(UUID account) {
        db.query("select account_id from studio_wallet where account_id=? for update",(row,n) -> row.getObject(1,UUID.class),account)
            .stream().findFirst().orElseThrow(ReleaseInput::missing);
        db.query("select * from studio_billing_order where account_id=? and status='PENDING' and expires_at<=clock_timestamp()",
            (row,n) -> readOrder(row),account).forEach(order->close(account,order));
        expire(db,account);
        return db.queryForObject("select plan,credits-held,held from studio_wallet where account_id=?",
            (row,n) -> new Wallet(row.getString(1),row.getBigDecimal(2),row.getBigDecimal(3)),account);
    }

    private Entitlement entitlement(UUID account) {
        return db.query("""
            select opening_order_id,ends_at,old_balance_settled from studio_billing_enterprise
            where account_id=? and ends_at>clock_timestamp() order by ends_at desc limit 1
            """,(row,n) -> new Entitlement(row.getObject(1,UUID.class),row.getObject(2,OffsetDateTime.class),row.getBoolean(3)),
            account).stream().findFirst().orElse(null);
    }

    private void requireNoPending(UUID account) {
        boolean pending = Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_billing_order where account_id=? and status='PENDING')
            """,Boolean.class,account));
        if (pending) throw conflict("BILLING_ORDER_PENDING","请先处理当前待支付订单");
    }

    private List<Lot> previewLots(UUID account) {
        return db.query("""
            select l.id,l.available,coalesce(o.amount_fen,0),l.issued
            from studio_billing_lot l left join studio_billing_order o on o.id=l.purchase_id
            where l.account_id=? and l.upgrade_id is null and l.available>0 order by l.expires_at,l.id
            """,(row,n)-> new Lot(row.getLong(1),row.getBigDecimal(2),row.getInt(3),row.getBigDecimal(4)),account);
    }

    private List<Lot> lockedLots(UUID opening) {
        return db.query("""
            select l.id,l.available,coalesce(o.amount_fen,0),l.issued
            from studio_billing_lot l left join studio_billing_order o on o.id=l.purchase_id
            where l.upgrade_id=? and l.available>0 order by l.expires_at,l.id
            """,(row,n)-> new Lot(row.getLong(1),row.getBigDecimal(2),row.getInt(3),row.getBigDecimal(4)),opening);
    }

    private List<Refund> refunds(UUID opening) {
        return db.query("""
            select * from studio_billing_refund where opening_order_id=? order by created_at,id
            """,(row,n)->readRefund(row),opening);
    }

    private Offer offer(String kind, int yuan, String plan) {
        BigDecimal gift = RECHARGE.equals(kind) ? gifts.getOrDefault(plan + ":" + yuan,BigDecimal.ZERO) : BigDecimal.ZERO;
        return new Offer(kind,yuan,BigDecimal.valueOf(yuan).multiply(BigDecimal.TEN),gift);
    }

    private Order order(UUID account,UUID id) {
        return db.query("select * from studio_billing_order where id=? and account_id=?",
            (row,n)->readOrder(row),id,account).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    private void event(UUID account,long lot,String event,BigDecimal amount) {
        db.update("insert into studio_billing_event(account_id,lot_id,kind,points) values(?,?,?,?)",account,lot,event,amount);
    }

    private void requireSandbox() {
        if (!sandbox) throw new ApiException(403,"PAYMENT_UNAVAILABLE","当前部署未启用沙箱支付");
    }

    private static Order readOrder(java.sql.ResultSet row) throws java.sql.SQLException {
        return new Order(row.getObject("id",UUID.class),row.getString("kind"),row.getInt("amount_fen"),
            row.getBigDecimal("base_points"),row.getBigDecimal("gift_points"),row.getString("status"),
            row.getObject("created_at",OffsetDateTime.class),row.getObject("expires_at",OffsetDateTime.class),
            row.getObject("paid_at",OffsetDateTime.class),row.getString("payment_ref"));
    }

    private static Refund readRefund(java.sql.ResultSet row) throws java.sql.SQLException {
        return new Refund(row.getObject("id",UUID.class),row.getObject("opening_order_id",UUID.class),
            row.getLong("lot_id"),row.getBigDecimal("points"),row.getInt("amount_fen"),row.getString("status"));
    }
}

