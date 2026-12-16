package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.ReleaseCanvasVideoUpload;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("release & user-api")
class ReleaseCanvasAssets {
    private static final int MAX_ASSETS = 50;
    private static final long MAX_TOTAL_BYTES = 100L * 1024 * 1024;
    private static final long MAX_LIBRARY_BYTES = 500L * 1024 * 1024;
    private static final String PROJECT_UPLOADS = """
        from studio_canvas_asset a join studio_canvas_project p on p.id = ? and p.account_id = a.account_id
        where a.account_id = ? and (a.project_id = p.id
            or p.items @> jsonb_build_array(jsonb_build_object('sourceType', 'UPLOAD', 'sourceId', a.id::text))
            or exists (
                select 1 from studio_canvas_image_version v
                where v.project_id = p.id and v.account_id = p.account_id
                    and v.source_type = 'UPLOAD' and v.source_id = a.id
                    and p.items @> jsonb_build_array(jsonb_build_object('id', v.item_id::text))
            ))
        """;

    private final JdbcTemplate db;
    private final ReleaseCanvasProjects projects;

    ReleaseCanvasAssets(JdbcTemplate db, ReleaseCanvasProjects projects) {
        this.db = db;
        this.projects = projects;
    }

    void requireProject(UUID owner, UUID project) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_canvas_project where id = ? and account_id = ?)
            """, Boolean.class, project, owner))) throw ReleaseInput.missing();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public Asset save(UUID owner, UUID project, String contentType, byte[] bytes) {
        projects.lock(owner);
        requireProject(owner, project);
        Usage usage = db.queryForObject("""
            select count(*) as count, coalesce(sum(octet_length(bytes)), 0) as size
            from studio_canvas_asset where project_id = ? and account_id = ?
            """, (row, ignored) -> new Usage(row.getInt("count"), row.getLong("size")), project, owner);
        int size = bytes.length;
        if (usage.count() >= MAX_ASSETS || usage.size() + size > MAX_TOTAL_BYTES) {
            throw ReleaseInput.conflict("CANVAS_ASSET_LIMIT", "每个项目最多保存 50 个本地素材且总计不超过 100 MiB");
        }

        return store(owner, project, contentType, bytes);
    }

    Asset saveLibraryUpload(UUID owner, String contentType, byte[] bytes) {
        long used = db.queryForObject("""
            select coalesce(sum(octet_length(bytes)), 0)
            from studio_canvas_asset where project_id is null and account_id = ?
            """, Long.class, owner);
        if (used + bytes.length > MAX_LIBRARY_BYTES) {
            throw ReleaseInput.conflict("ASSET_LIBRARY_STORAGE_LIMIT", "资产库的直接上传空间已满");
        }
        return store(owner, null, contentType, bytes);
    }

    private Asset store(UUID owner, UUID project, String contentType, byte[] bytes) {
        UUID id = UUID.randomUUID();
        db.update("""
            insert into studio_canvas_asset (id, project_id, account_id, content_type, bytes) values (?, ?, ?, ?, ?)
            """, id, project, owner, contentType, bytes);
        return new Asset(id, contentType, bytes.length);
    }

    void deleteUnusedLibraryUpload(UUID owner, UUID id) {
        db.update("""
            delete from studio_canvas_asset where project_id is null and account_id = ? and id = ?
                and not public.studio_media_referenced(account_id, 'UPLOAD', id)
            """, owner, id);
    }

    List<Asset> list(UUID owner, UUID project) {
        requireProject(owner, project);
        return db.query("""
            select a.id, a.content_type, octet_length(a.bytes) as size
            """ + PROJECT_UPLOADS + """
            order by a.created_at desc, a.id
            """, (row, ignored) -> new Asset(row.getObject("id", UUID.class), row.getString("content_type"),
                row.getInt("size")), project, owner);
    }

    void requireOwned(UUID owner, UUID project, UUID asset) {
        if (!Boolean.TRUE.equals(db.queryForObject("select exists(select 1 " + PROJECT_UPLOADS + """
            and a.id = ? and a.content_type in ('image/jpeg', 'image/png'))
            """, Boolean.class, project, owner, asset))) throw missingAsset();
    }

    void requireOwned(UUID owner, UUID asset, String type) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_canvas_asset where account_id = ? and id = ?
                and (content_type = ?) = ?)
            """, Boolean.class, owner, asset, ReleaseCanvasVideoUpload.CONTENT_TYPE, "VIDEO".equals(type)))) throw missingAsset();
    }

    StoredMedia read(UUID owner, UUID project, UUID asset) {
        return db.query("select a.content_type, a.bytes " + PROJECT_UPLOADS + " and a.id = ?",
            (row, ignored) -> new StoredMedia(row.getString("content_type"), row.getBytes("bytes")),
            project, owner, asset).stream().findFirst().orElseThrow(ReleaseCanvasAssets::missingAsset);
    }

    StoredMedia read(UUID owner, UUID asset) {
        return db.query("""
            select content_type, bytes from studio_canvas_asset where account_id = ? and id = ?
            """, (row, ignored) -> new StoredMedia(row.getString("content_type"), row.getBytes("bytes")),
              owner, asset).stream().findFirst().orElseThrow(ReleaseCanvasAssets::missingAsset);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public void delete(UUID owner, UUID project, UUID asset) {
        projects.lock(owner);
        if (!Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_canvas_asset where project_id = ? and account_id = ? and id = ?)
            """, Boolean.class, project, owner, asset))) throw missingAsset();
        if (ReleaseAssetLibrary.isReferenced(db, owner, "UPLOAD", asset)) {
            throw ReleaseInput.conflict("CANVAS_ASSET_IN_USE", "素材仍被画布、历史版本或资产项目引用，请先移除引用");
        }
        db.update("delete from studio_canvas_asset where project_id = ? and account_id = ? and id = ?", project, owner, asset);
    }

    private static ApiException missingAsset() {
        return new ApiException(404, "CANVAS_ASSET_NOT_FOUND", "未找到项目素材");
    }

    record Asset(UUID id, String contentType, int size) {}
    record StoredMedia(String contentType, byte[] content) {}
    private record Usage(int count, long size) {}
}
