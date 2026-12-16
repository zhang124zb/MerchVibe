package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.ReleaseImageUpload;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("release")
class ReleaseCommerceLogoStore {
    private static final int ACTIVE_LOGO_LIMIT = 10;
    private static final int LOGO_EDGE_LIMIT = 512;

    private final JdbcTemplate db;

    ReleaseCommerceLogoStore(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional(timeout = 5)
    public UUID upload(UUID account, byte[] logo) {
        if (db.query("select account_id from studio_wallet where account_id = ? for update",
                (row, index) -> row.getObject(1, UUID.class), account).isEmpty()) {
            throw ReleaseInput.missing();
        }
        db.update("delete from studio_commerce_logo where account_id = ? and expires_at <= statement_timestamp()", account);
        int active = db.queryForObject("select count(*) from studio_commerce_logo where account_id = ?", Integer.class, account);
        if (active >= ACTIVE_LOGO_LIMIT) {
            throw new ApiException(429, "COMMERCE_LOGO_LIMIT", "已达到 10 个临时品牌标志的上限，请移除未使用的标志后再上传");
        }
        UUID id = UUID.randomUUID();
        db.update("insert into studio_commerce_logo (id, account_id, bytes) values (?, ?, ?)", id, account, logo);
        return id;
    }

    void requireOwned(UUID account, UUID logo) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_commerce_logo
            where id = ? and account_id = ? and expires_at > statement_timestamp())
            """, Boolean.class, logo, account))) throw ReleaseInput.missing();
    }

    void requireForComposition(UUID account, UUID logo, UUID sourceTask) {
        if (sourceTask != null && Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_task_commerce_logo l join studio_generation_task t on t.id = l.task_id
              where l.task_id = ? and t.account_id = ? and t.status = 'SUCCEEDED')
            """, Boolean.class, sourceTask, account))) return;
        requireOwned(account, logo);
    }

    byte[] read(UUID account, UUID logo) {
        return db.query("""
            select bytes from studio_commerce_logo
            where id = ? and account_id = ? and expires_at > statement_timestamp()
            """, (row, index) -> row.getBytes(1), logo, account).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    void delete(UUID account, UUID logo) {
        if (db.update("delete from studio_commerce_logo where id = ? and account_id = ?", logo, account) == 0) {
            throw ReleaseInput.missing();
        }
    }

    void attach(UUID task, UUID account, UUID logo) {
        if (db.update("""
            insert into studio_task_commerce_logo (task_id, bytes)
            select ?, bytes from studio_commerce_logo
            where id = ? and account_id = ? and expires_at > statement_timestamp()
            """, task, logo, account) != 1) throw ReleaseInput.missing();
    }

    void attachForComposition(UUID task, UUID account, UUID logo, UUID sourceTask) {
        if (sourceTask != null && Boolean.TRUE.equals(db.queryForObject(
            "select public.studio_copy_commerce_logo(?, ?)", Boolean.class, task, sourceTask))) return;
        attach(task, account, logo);
    }

    byte[] readForTask(UUID task, UUID lease) {
        return db.query("""
            select logo.bytes from studio_task_commerce_logo logo
            join studio_generation_task task on task.id = logo.task_id
            where task.id = ? and task.status = 'RUNNING' and task.lease_id = ?
              and task.lease_until > clock_timestamp()
            """, (row, index) -> row.getBytes(1), task, lease).stream().findFirst()
            .orElseThrow(() -> new ApiException(409, "COMMERCE_LOGO_UNAVAILABLE", "任务品牌标志已不可用"));
    }

    void detach(UUID task) {
        db.update("delete from studio_task_commerce_logo where task_id = ?", task);
    }

    void cleanExpired() {
        db.update("""
            delete from studio_commerce_logo where id in (
                select id from studio_commerce_logo where expires_at <= statement_timestamp() order by expires_at limit 200)
            """);
    }

    static byte[] normalize(ReleaseImageUpload.Image validated) throws IOException {
        BufferedImage source = ImageIO.read(new ByteArrayInputStream(validated.bytes()));
        if (source == null) throw ReleaseInput.invalid("请选择有效的品牌图片");
        try {
            double scale = Math.min(1, (double) LOGO_EDGE_LIMIT / Math.max(source.getWidth(), source.getHeight()));
            int width = Math.max(1, (int) Math.round(source.getWidth() * scale));
            int height = Math.max(1, (int) Math.round(source.getHeight() * scale));
            BufferedImage normalized = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            try {
                var graphics = normalized.createGraphics();
                try {
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    graphics.drawImage(source, 0, 0, width, height, null);
                } finally {
                    graphics.dispose();
                }
                var output = new ByteArrayOutputStream();
                if (!ImageIO.write(normalized, "png", output)) throw new IOException("PNG writer unavailable");
                return output.toByteArray();
            } finally {
                normalized.flush();
            }
        } finally {
            source.flush();
        }
    }
}
