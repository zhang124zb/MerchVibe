package com.guangxu.studio.release.core;

import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.guangxu.studio.release.core.ReleaseInput.ECONOMY;

final class ReleaseNotificationEvents {
    private ReleaseNotificationEvents() {}

    static void taskSubmitted(JdbcTemplate db, UUID account, UUID task, String mode, String type) {
        String media = mediaName(type);
        if (ECONOMY.equals(mode)) {
            insert(db, account, "QUEUE", "ECONOMY_SUBMITTED", task, media + "任务已排队",
                "任务已加入特价模式队列，可在任务详情查看进度。");
        } else {
            insert(db, account, "GENERATION", "HIGH_SPEED_SUBMITTED", task, media + "任务已受理",
                "高速模式已受理任务，可在任务详情查看进度。");
        }
    }

    static void taskStarted(JdbcTemplate db, UUID account, UUID task, String mode, String type) {
        String media = mediaName(type);
        if (ECONOMY.equals(mode)) {
            insert(db, account, "QUEUE", "ECONOMY_STARTED", task, media + "任务已开始生成",
                "任务已离开特价模式队列，正在生成。");
        } else {
            insert(db, account, "GENERATION", "HIGH_SPEED_STARTED", task, media + "任务已开始生成",
                "高速模式正在生成，可在任务详情查看进度。");
        }
    }

    static void taskFinished(JdbcTemplate db, UUID account, UUID task, String type, boolean succeeded) {
        String media = mediaName(type);
        if (succeeded) {
            insert(db, account, "GENERATION", "TASK_SUCCEEDED", task, media + "生成完成", "可在任务详情查看生成结果。");
        } else {
            insert(db, account, "GENERATION", "TASK_FAILED", task, media + "生成失败", "任务未完成，冻结余额已释放。可查看任务详情。");
        }
    }

    static void pointsGranted(JdbcTemplate db, UUID account, UUID adjustment, BigDecimal credits) {
        insert(db, account, "POINTS", "POINTS_GRANTED", adjustment, "余额入账", "已到账 " + ReleaseAmount.display(credits) + "。");
    }

    static void supportUpdated(JdbcTemplate db, UUID account, UUID ticket, UUID eventId, boolean resolved) {
        db.update("""
            insert into studio_notification (account_id, category, event_type, source_id, support_ticket_id, title, body)
            values (?, 'SUPPORT', ?, ?, ?, ?, ?) on conflict do nothing
            """, account, resolved ? "SUPPORT_RESOLVED" : "SUPPORT_UPDATED", eventId, ticket,
            resolved ? "客服工单已解决" : "客服工单有更新", "可在我的工单中查看回复和处理进度。");
    }

    static void membershipChanged(JdbcTemplate db, UUID account, UUID adjustment, String previous, String current) {
        insert(db, account, "MEMBERSHIP", "MEMBERSHIP_CHANGED", adjustment, "会员等级已变更",
            "你的会员等级已从" + planLabel(previous) + "调整为" + planLabel(current) + "。");
    }

    private static String planLabel(String plan) {
        return switch (plan) {
            case "FREE" -> "免费";
            case "BASIC" -> "基础";
            case "PRO" -> "专业";
            case "FLAGSHIP" -> "旗舰";
            default -> throw new IllegalArgumentException("Unknown membership plan");
        };
    }

    // A future payment handler calls this in the transaction that posts a verified recharge credit.
    static void rechargeCredited(JdbcTemplate db, UUID account, UUID credit, BigDecimal credits) {
        if (credits.signum() <= 0) throw new IllegalArgumentException("A recharge credit must be positive");
        insert(db, account, "POINTS", "RECHARGE_CREDITED", credit, "充值到账", "已到账 " + ReleaseAmount.display(credits) + "。");
    }

    private static String mediaName(String type) {
        return "VIDEO".equals(type) ? "视频" : "图片";
    }

    private static void insert(JdbcTemplate db, UUID account, String category, String event, UUID source, String title, String body) {
        db.update("""
            insert into studio_notification (account_id, category, event_type, source_id, title, body)
            values (?, ?, ?, ?, ?, ?) on conflict do nothing
            """, account, category, event, source, title, body);
    }
}
