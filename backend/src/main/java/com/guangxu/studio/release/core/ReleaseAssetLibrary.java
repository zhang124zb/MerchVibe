package com.guangxu.studio.release.core;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.guangxu.studio.release.ReferenceImageStore;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import static com.guangxu.studio.release.core.ReleaseInput.conflict;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;
import static com.guangxu.studio.release.core.ReleaseInput.missing;

@Component
@Profile("release & user-api")
public class ReleaseAssetLibrary {
    private static final int MAX_PROJECTS = 100;
    private static final int MAX_ITEMS = 100;
    private static final Set<String> SOURCES = Set.of("TASK", "UPLOAD", "REFERENCE");
    private static final Set<String> KINDS = Set.of("PRODUCT", "PERSON");
    private static final Set<String> PRODUCT_ROLES = Set.of("MAIN", "DETAIL", "REFERENCE_VIDEO", "OTHER");
    private static final Set<String> PERSON_ROLES = Set.of("FRONT", "SIDE", "BACK", "MULTIVIEW", "EXPRESSION", "DETAIL", "OTHER");
    private static final TypeReference<List<String>> TAGS = new TypeReference<>() {};
    private static final String SUMMARY = """
        select p.id, p.title, p.updated_at, p.kind, p.category, p.code, p.tags::text,
               p.description, p.voice_id, p.cover_item_id, c.type as cover_type,
               c.source_type, c.source_id, c.media_index,
               (select count(*) from studio_asset_project_item i where i.project_id = p.id) as item_count
        from studio_asset_project p
        left join lateral (
            select i.type, i.source_type, i.source_id, i.media_index
            from studio_asset_project_item i where i.project_id = p.id
            order by (i.id = p.cover_item_id) desc nulls last, (i.role = 'MAIN' or i.role = 'FRONT') desc,
                     (i.type = 'IMAGE') desc, i.created_at, i.id
            limit 1
        ) c on true
        """;

    record SourceInput(String type, String sourceType, String sourceId, Integer mediaIndex, String label, String role) {}
    record SourceKey(String sourceType, UUID sourceId, int mediaIndex) {}
    private record Source(SourceKey key, String type, String label, String role) {}
    record Item(UUID id, String type, String sourceType, UUID sourceId, int mediaIndex, String label, String url, String role) {}
    record Summary(UUID id, String title, OffsetDateTime updatedAt, long itemCount, String kind, String category,
                   String code, List<String> tags, String description, String voiceId, UUID coverItemId,
                   String coverType, String coverUrl) {}
    record Project(@JsonUnwrapped Summary summary, List<Item> items) {}
    record Details(String title, String kind, String category, String code, List<String> tags, String description, String voiceId) {}

    private final JdbcTemplate db;
    private final ReleaseJobs jobs;
    private final ReleaseCanvasProjects canvases;
    private final ReleaseCanvasAssets uploads;
    private final ObjectProvider<ReferenceImageStore> references;
    private final ReleaseJson json;

    ReleaseAssetLibrary(JdbcTemplate db, ReleaseJobs jobs, ReleaseCanvasProjects canvases,
                        ReleaseCanvasAssets uploads, ObjectProvider<ReferenceImageStore> references, ReleaseJson json) {
        this.db = db;
        this.jobs = jobs;
        this.canvases = canvases;
        this.uploads = uploads;
        this.references = references;
        this.json = json;
    }

    List<Summary> list(UUID owner, String kind) {
        String filter = kind == null ? null : ReleaseInput.choice(kind, KINDS, "资产类型无效");
        return db.query(SUMMARY + """
            where p.account_id = ? and (cast(? as text) is null or p.kind = ?)
            order by p.updated_at desc, p.id
            """, this::summary, owner, filter, filter);
    }

    private Summary summary(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        UUID source = row.getObject("source_id", UUID.class);
        return new Summary(row.getObject("id", UUID.class), row.getString("title"), row.getObject("updated_at", OffsetDateTime.class),
            row.getLong("item_count"), row.getString("kind"), row.getString("category"), row.getString("code"),
            json.decode(row.getString("tags"), TAGS), row.getString("description"), row.getString("voice_id"),
            row.getObject("cover_item_id", UUID.class), row.getString("cover_type"),
            source == null ? null : url(new SourceKey(row.getString("source_type"), source, row.getInt("media_index"))));
    }

    Project read(UUID owner, UUID project) {
        Summary summary = db.query(SUMMARY + "where p.id = ? and p.account_id = ?", this::summary,
            project, owner).stream().findFirst().orElseThrow(ReleaseInput::missing);
        List<Item> items = db.query("""
            select id, type, source_type, source_id, media_index, label, role
            from studio_asset_project_item where project_id = ? and account_id = ? order by created_at, id
            """, (row, ignored) -> {
            var key = new SourceKey(row.getString(3), row.getObject(4, UUID.class), row.getInt(5));
            return new Item(row.getObject(1, UUID.class), row.getString(2), key.sourceType(), key.sourceId(),
                key.mediaIndex(), row.getString(6), url(key), row.getString(7));
        }, project, owner);
        return new Project(summary, items);
    }

    @Transactional(timeout = 8)
    public Project create(UUID owner, Details details, List<SourceInput> inputs) {
        canvases.lock(owner);
        Details values = validate(details);
        UUID id = createRecord(owner, values);
        addSources(owner, id, values.kind(), inputs == null ? List.of() : inputs, List.of());
        return read(owner, id);
    }

    private UUID createRecord(UUID owner, Details details) {
        int count = db.queryForObject("select count(*) from studio_asset_project where account_id = ?", Integer.class, owner);
        if (count >= MAX_PROJECTS) throw conflict("ASSET_PROJECT_LIMIT", "最多创建 100 个资产项目");
        UUID id = UUID.randomUUID();
        db.update("""
            insert into studio_asset_project(id, account_id, title, kind, category, code, tags, description, voice_id)
            values (?, ?, ?, ?, ?, ?, cast(? as jsonb), ?, ?)
            """, id, owner, details.title(), details.kind(), details.category(), details.code(), json.encode(details.tags()),
            details.description(), details.voiceId());
        return id;
    }

    @Transactional(timeout = 8)
    public Project update(UUID owner, UUID id, Details details, JsonNode cover) {
        canvases.lock(owner);
        Project current = read(owner, id);
        Summary old = current.summary();
        if (details.kind() != null && !old.kind().equals(details.kind())) throw invalid("已建档案的资产类型不可更改");
        Details values = validate(new Details(details.title() == null ? old.title() : details.title(), old.kind(),
            details.category() == null ? old.category() : details.category(), details.code() == null ? old.code() : details.code(),
            details.tags() == null ? old.tags() : details.tags(), details.description() == null ? old.description() : details.description(),
            details.voiceId() == null ? old.voiceId() : details.voiceId()));
        UUID coverId = cover == null ? old.coverItemId() : cover.isNull() ? null : ReleaseInput.id(cover.asText());
        if (coverId != null && current.items().stream().noneMatch(i -> i.id().equals(coverId))) throw invalid("请选择该档案内的封面");
        db.update("""
            update studio_asset_project set title = ?, category = ?, code = ?, tags = cast(? as jsonb), description = ?,
                voice_id = ?, cover_item_id = ?, updated_at = clock_timestamp()
            where account_id = ? and id = ?
            """, values.title(), values.category(), values.code(), json.encode(values.tags()), values.description(),
            values.voiceId(), coverId, owner, id);
        return read(owner, id);
    }

    @Transactional(timeout = 8)
    public Project copy(UUID owner, UUID id, String title) {
        canvases.lock(owner);
        Project current = read(owner, id);
        Summary old = current.summary();
        String newTitle = title == null ? old.title().substring(0, old.title().offsetByCodePoints(0,
            Math.min(35, old.title().codePointCount(0, old.title().length())))) + "（副本）" : title;
        UUID copyId = createRecord(owner, validate(new Details(newTitle, old.kind(), old.category(), old.code(),
            old.tags(), old.description(), old.voiceId())));
        for (Item item : current.items()) {
            UUID newItem = insert(owner, copyId, new Source(new SourceKey(item.sourceType(), item.sourceId(), item.mediaIndex()),
                item.type(), item.label(), item.role()));
            if (item.id().equals(old.coverItemId())) {
                db.update("update studio_asset_project set cover_item_id = ? where id = ? and account_id = ?", newItem, copyId, owner);
            }
        }
        return read(owner, copyId);
    }

    @Transactional(timeout = 8)
    public Project append(UUID owner, UUID project, List<SourceInput> inputs) {
        canvases.lock(owner);
        Project current = read(owner, project);
        if (inputs == null || inputs.isEmpty()) throw invalid("请选择要加入的素材");
        if (!addSources(owner, project, current.summary().kind(), inputs, current.items())) return current;
        return read(owner, project);
    }

    @Transactional(timeout = 10)
    public Project upload(UUID owner, UUID project, String label, String role, String contentType, byte[] bytes) {
        canvases.lock(owner);
        Project current = read(owner, project);
        UUID id = UUID.randomUUID();
        String type = contentType.startsWith("image/") ? "IMAGE" : "VIDEO";
        Source source = source(new SourceInput(type, "UPLOAD", id.toString(), 0, label, role));
        requireCapacity(current.summary().kind(), current.items(), List.of(source));
        db.update("""
            insert into studio_canvas_asset(id, account_id, content_type, bytes) values (?, ?, ?, ?)
            """, id, owner, contentType, bytes);
        insert(owner, project, source);
        touch(owner, project);
        return read(owner, project);
    }

    @Transactional(timeout = 5)
    public Project updateItem(UUID owner, UUID project, UUID id, String label, String role) {
        canvases.lock(owner);
        Project current = read(owner, project);
        Item item = current.items().stream().filter(i -> i.id().equals(id)).findFirst().orElseThrow(ReleaseInput::missing);
        Source source = source(new SourceInput(item.type(), item.sourceType(), item.sourceId().toString(), item.mediaIndex(),
            label == null ? item.label() : label, role == null ? item.role() : role));
        requireCapacity(current.summary().kind(), current.items().stream().filter(i -> !i.id().equals(id)).toList(), List.of(source));
        db.update("update studio_asset_project_item set label = ?, role = ? where account_id = ? and id = ? and project_id = ?",
            source.label(), source.role(), owner, id, project);
        touch(owner, project);
        return read(owner, project);
    }

    @Transactional(timeout = 5)
    public void unlink(UUID owner, UUID project, UUID item) {
        canvases.lock(owner);
        List<UUID> ownedUploads = db.query("""
            delete from studio_asset_project_item where account_id = ? and project_id = ? and id = ?
            returning case when source_type = 'UPLOAD' then source_id end
            """, (row, index) -> row.getObject(1, UUID.class), owner, project, item);
        if (!ownedUploads.isEmpty()) touch(owner, project);
        reapUploads(owner, ownedUploads);
    }

    @Transactional(timeout = 5)
    public void deleteProject(UUID owner, UUID project) {
        canvases.lock(owner);
        List<UUID> ownedUploads = db.query("""
            select source_id from studio_asset_project_item where account_id = ? and project_id = ? and source_type = 'UPLOAD'
            """, (row, index) -> row.getObject(1, UUID.class), owner, project);
        db.update("delete from studio_asset_project where account_id = ? and id = ?", owner, project);
        reapUploads(owner, ownedUploads);
    }

    private void reapUploads(UUID owner, List<UUID> uploads) {
        for (UUID id : uploads) {
            if (id != null) db.update("""
                delete from studio_canvas_asset where project_id is null and account_id = ? and id = ?
                    and not public.studio_media_referenced(account_id, 'UPLOAD', id)
                """, owner, id);
        }
    }

    @Transactional(timeout = 5)
    public void deleteReferenceImage(UUID owner, UUID id, Runnable deleteFile) {
        canvases.lock(owner);
        if (isReferenced(db, owner, "REFERENCE", id)) {
            throw conflict("REFERENCE_IMAGE_IN_USE", "这张参考图仍被资产项目或画布引用，请先移除引用");
        }
        deleteFile.run();
    }

    static boolean isReferenced(JdbcTemplate db, UUID owner, String type, UUID source) {
        return Boolean.TRUE.equals(db.queryForObject("select public.studio_media_referenced(?, ?, ?)",
            Boolean.class, owner, type, source));
    }

    private boolean addSources(UUID owner, UUID project, String kind, List<SourceInput> inputs, List<Item> current) {
        if (inputs.size() > MAX_ITEMS) throw invalid("每次最多选择 100 个素材");
        var knownTypes = new LinkedHashMap<SourceKey, String>();
        for (Item item : current) {
            knownTypes.put(new SourceKey(item.sourceType(), item.sourceId(), item.mediaIndex()), item.type());
        }
        var additions = new LinkedHashMap<SourceKey, Source>();
        for (SourceInput input : inputs) {
            Source source = source(input);
            String previousType = knownTypes.putIfAbsent(source.key(), source.type());
            if (previousType == null) additions.put(source.key(), source);
            else if (!previousType.equals(source.type())) throw invalid("同一素材的类型必须一致");
        }
        requireCapacity(kind, current, List.copyOf(additions.values()));
        for (Source source : additions.values()) requireSource(owner, source);
        for (Source source : additions.values()) insert(owner, project, source);
        if (additions.isEmpty()) return false;
        touch(owner, project);
        return true;
    }

    private UUID insert(UUID owner, UUID project, Source source) {
        SourceKey key = source.key();
        UUID id = UUID.randomUUID();
        db.update("""
            insert into studio_asset_project_item(id, project_id, account_id, type, source_type, source_id, media_index, label, role)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, id, project, owner, source.type(), key.sourceType(), key.sourceId(), key.mediaIndex(), source.label(), source.role());
        return id;
    }

    private static void requireCapacity(String kind, List<Item> current, List<Source> additions) {
        if (current.size() + additions.size() > MAX_ITEMS) throw conflict("ASSET_ITEM_LIMIT", "每个资产项目最多添加 100 个素材");
        boolean person = "PERSON".equals(kind);
        var sizes = new LinkedHashMap<String, Integer>();
        for (Item item : current) sizes.merge(item.role(), 1, Integer::sum);
        for (Source source : additions) {
            String role = source.role();
            boolean video = "VIDEO".equals(source.type());
            if (!(person ? PERSON_ROLES : PRODUCT_ROLES).contains(role) || (person && video)
                || (!"OTHER".equals(role) && video != "REFERENCE_VIDEO".equals(role))) {
                throw invalid("请选择与分类匹配的素材");
            }
            int count = sizes.merge(role, 1, Integer::sum);
            int limit = switch (role) {
                case "FRONT", "BACK", "SIDE" -> 1;
                case "MAIN", "EXPRESSION" -> 6;
                case "DETAIL" -> person ? 6 : 9;
                default -> MAX_ITEMS;
            };
            if (count > limit) throw conflict("ASSET_ROLE_LIMIT", "该分类最多添加 " + limit + " 张图片");
        }
    }

    private void touch(UUID owner, UUID project) {
        db.update("update studio_asset_project set updated_at = clock_timestamp() where id = ? and account_id = ?", project, owner);
    }

    private void requireSource(UUID owner, Source source) {
        SourceKey key = source.key();
        switch (key.sourceType()) {
            case "TASK" -> jobs.requireAttachableMedia(owner, key.sourceId(), key.mediaIndex(), source.type());
            case "UPLOAD" -> uploads.requireOwned(owner, key.sourceId(), source.type());
            case "REFERENCE" -> {
                ReferenceImageStore store = references.getIfAvailable();
                if (store == null) throw missing();
                store.requireOwned(owner, key.sourceId(), false);
            }
            default -> throw new IllegalStateException("Unhandled asset source");
        }
    }

    private static Source source(SourceInput input) {
        if (input == null) throw invalid("素材格式无效");
        String type = ReleaseInput.type(input.type());
        String sourceType = ReleaseInput.choice(input.sourceType(), SOURCES, "素材来源无效");
        UUID sourceId = ReleaseInput.id(input.sourceId());
        int index = input.mediaIndex() == null ? 0 : input.mediaIndex();
        if (index < 0 || (!"TASK".equals(sourceType) && index != 0) || ("VIDEO".equals(type) && index != 0)
            || ("REFERENCE".equals(sourceType) && !"IMAGE".equals(type))) throw invalid("素材来源或序号无效");
        String label = input.label() == null || input.label().isBlank()
            ? ("VIDEO".equals(type) ? "视频" : "图片")
            : checkedText(input.label(), 90, "请输入 90 字以内的素材名称");
        String role = input.role() == null ? "OTHER" : input.role();
        return new Source(new SourceKey(sourceType, sourceId, index), type, label, role);
    }

    private static Details validate(Details input) {
        String kind = input.kind() == null ? "PRODUCT" : ReleaseInput.choice(input.kind(), KINDS, "资产类型无效");
        var tags = new LinkedHashSet<String>();
        if (input.tags() != null) {
            if (input.tags().size() > 12) throw invalid("最多填写 12 个标签");
            for (String tag : input.tags()) tags.add(checkedText(tag, 40, "每个标签最多 40 字"));
        }
        String voice = optionalText(input.voiceId(), 120, "声线无效");
        return new Details(checkedText(input.title(), 80, "请输入 80 字以内的资产名称"), kind,
            optionalText(input.category(), 60, "分类最多 60 字"), optionalText(input.code(), 60, "编号最多 60 字"),
            List.copyOf(tags), optionalText(input.description(), 2000, "使用说明最多 2000 字"),
            voice.isEmpty() || !"PERSON".equals(kind) ? null : voice);
    }

    private static String optionalText(String value, int maximum, String message) {
        return value == null || value.isBlank() ? "" : checkedText(value, maximum, message);
    }

    private static String checkedText(String text, int max, String message) {
        String value = ReleaseInput.text(text, max, message);
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw invalid(message);
        return value;
    }

    private static String url(SourceKey key) {
        return switch (key.sourceType()) {
            case "TASK" -> "/api/v1/generation/tasks/" + key.sourceId() + "/media/" + key.mediaIndex();
            case "UPLOAD" -> ReleaseCanvasAssetsController.MEDIA_PATH + "/" + key.sourceId();
            case "REFERENCE" -> "/api/v1/assets/reference-images/" + key.sourceId();
            default -> throw new IllegalStateException("Unhandled asset source");
        };
    }
}
