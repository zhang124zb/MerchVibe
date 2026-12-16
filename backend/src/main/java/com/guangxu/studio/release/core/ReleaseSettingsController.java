package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.*;

@RestController
@Profile("release & user-api")
@RequestMapping("/api/v1/settings")
class ReleaseSettingsController {
    private static final Set<String> WRITABLE = Set.of(
        "imageRatio", "imageQuality", "videoRatio", "videoQuality", "autoSave", "autoCleanup",
        "completionSound", "completionNotification", "queueNotification", "activityAnnouncement");
    private static final String COLUMNS = """
        image_ratio, image_quality, video_ratio, video_quality, auto_save, auto_cleanup,
        completion_sound, completion_notification, queue_notification, activity_announcement
        """;
    private static final Settings DEFAULTS = new Settings(null, null, null, null, true, true, false, true, false, false, false);

    private final ReleaseIdentity identity;
    private final JdbcTemplate db;

    ReleaseSettingsController(ReleaseIdentity identity, JdbcTemplate db) {
        this.identity = identity;
        this.db = db;
    }

    record Settings(String imageRatio, String imageQuality, String videoRatio, String videoQuality,
                    boolean autoSave, boolean autoCleanup, boolean completionSound,
                    boolean completionNotification, boolean queueNotification,
                    boolean activityAnnouncement, boolean marketingSms) {}

    @GetMapping
    public Settings read(HttpServletRequest request) {
        var account = identity.requireUser(request);
        return db.query("select " + COLUMNS + "from studio_user_settings where account_id = ?",
            (row, index) -> settings(row), account).stream().findFirst().orElse(DEFAULTS);
    }

    @PatchMapping
    @Transactional
    public Settings update(HttpServletRequest request, @RequestBody ObjectNode changes) {
        var account = identity.requireUser(request);
        if (changes.isEmpty()) throw invalid("请提供要保存的设置");
        var fields = changes.fieldNames();
        while (fields.hasNext()) {
            if (!WRITABLE.contains(fields.next())) throw invalid("含有暂不可修改的设置");
        }

        String imageRatio = option(changes, "imageRatio", IMAGE_RATIOS, "图片画面比例无效");
        String imageQuality = option(changes, "imageQuality", IMAGE_QUALITIES, "图片清晰度无效");
        String videoRatio = option(changes, "videoRatio", VIDEO_RATIOS, "视频画面比例无效");
        String videoQuality = option(changes, "videoQuality", VIDEO_QUALITIES, "视频清晰度无效");
        Boolean autoSave = toggle(changes, "autoSave");
        Boolean autoCleanup = toggle(changes, "autoCleanup");
        Boolean completionSound = toggle(changes, "completionSound");
        Boolean completionNotification = toggle(changes, "completionNotification");
        Boolean queueNotification = toggle(changes, "queueNotification");
        Boolean activityAnnouncement = toggle(changes, "activityAnnouncement");

        db.update("insert into studio_user_settings (account_id) values (?) on conflict (account_id) do nothing", account);
        return db.queryForObject("""
            update studio_user_settings set
                image_ratio = case when ? then ? else image_ratio end,
                image_quality = case when ? then ? else image_quality end,
                video_ratio = case when ? then ? else video_ratio end,
                video_quality = case when ? then ? else video_quality end,
                auto_save = coalesce(?, auto_save),
                auto_cleanup = coalesce(?, auto_cleanup),
                completion_sound = coalesce(?, completion_sound),
                completion_notification = coalesce(?, completion_notification),
                queue_notification = coalesce(?, queue_notification),
                activity_announcement = coalesce(?, activity_announcement)
            where account_id = ?
            returning
            """ + COLUMNS, (row, index) -> settings(row),
            changes.has("imageRatio"), imageRatio, changes.has("imageQuality"), imageQuality,
            changes.has("videoRatio"), videoRatio, changes.has("videoQuality"), videoQuality,
            autoSave, autoCleanup, completionSound, completionNotification, queueNotification, activityAnnouncement, account);
    }

    private static Settings settings(ResultSet row) throws SQLException {
        return new Settings(row.getString("image_ratio"), row.getString("image_quality"),
            row.getString("video_ratio"), row.getString("video_quality"),
            row.getBoolean("auto_save"), row.getBoolean("auto_cleanup"), row.getBoolean("completion_sound"),
            row.getBoolean("completion_notification"), row.getBoolean("queue_notification"), row.getBoolean("activity_announcement"), false);
    }

    private static String option(ObjectNode changes, String key, Set<String> accepted, String error) {
        JsonNode value = changes.get(key);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual() || !accepted.contains(value.textValue())) throw invalid(error);
        return value.textValue();
    }

    private static Boolean toggle(ObjectNode changes, String key) {
        JsonNode value = changes.get(key);
        if (value == null) return null;
        if (!value.isBoolean()) throw invalid("开关设置必须是布尔值");
        return value.booleanValue();
    }
}
