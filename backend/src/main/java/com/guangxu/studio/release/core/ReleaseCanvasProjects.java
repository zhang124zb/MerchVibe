package com.guangxu.studio.release.core;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.core.ReleaseJobs.CommerceSource;
import com.guangxu.studio.release.core.ReleaseJobs.RegionEdit;
import com.guangxu.studio.release.core.ReleaseJobs.VideoEdit;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.guangxu.studio.release.core.ReleaseInput.conflict;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;

@Component
@Profile("release")
class ReleaseCanvasProjects {
    private static final int MAX_PROJECTS = 30;
    static final int MAX_ITEMS = 200;
    static final int MAX_EDGES = 400;
    private static final int MAX_LAYOUT_BYTES = 240 * 1024;
    private static final int RESERVED_IMAGE_BYTES = 512;
    private static final int OWNER_LOCK = 710573089;
    private static final String SUMMARY_COLUMNS = "id, title, version, updated_at";
    private static final String PROJECT_COLUMNS = SUMMARY_COLUMNS + ", items, edges, viewport";
    private static final TypeReference<List<Item>> ITEMS = new TypeReference<>() {};
    private static final TypeReference<List<Edge>> EDGES = new TypeReference<>() {};
    private static final TypeReference<Viewport> VIEWPORT = new TypeReference<>() {};

    record Summary(UUID id, String title, int version, OffsetDateTime updatedAt) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Project(UUID id, String title, int version, OffsetDateTime updatedAt, List<Item> items,
                   List<Edge> edges, Viewport viewport, Map<UUID, List<ImageSource>> imageVersions) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Draft(String prompt, String modelId, String ratio, String quality, Integer duration, String color) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Edge(UUID id, UUID sourceId, UUID targetId, String role) {}

    record Viewport(double x, double y, double zoom) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Item(UUID id, String type, int x, int y, String text, String sourceType, UUID sourceId,
                Integer mediaIndex, String label, Map<String, String> imageNames,
                Integer width, Integer height, Integer durationMs, Draft draft) {
        Item(UUID id, String type, int x, int y, String text, String sourceType, UUID sourceId,
             Integer mediaIndex, String label) {
            this(id, type, x, y, text, sourceType, sourceId, mediaIndex, label, null, null, null, null, null);
        }

        Item(UUID id, String type, int x, int y, String text, String sourceType, UUID sourceId,
             Integer mediaIndex, String label, Map<String, String> imageNames) {
            this(id, type, x, y, text, sourceType, sourceId, mediaIndex, label, imageNames, null, null, null, null);
        }

        Item withImageNames(Map<String, String> names) {
            return new Item(id, type, x, y, text, sourceType, sourceId, mediaIndex, label,
                names == null || names.isEmpty() ? null : names, width, height, durationMs, draft);
        }

        Item deliverTask(UUID taskId, int index, String fallbackTitle) {
            String nextLabel = label != null && !label.isBlank() ? label : fallbackTitle;
            return new Item(id, type, x, y, text, "TASK", taskId, index, nextLabel, imageNames, width, height, null, draft);
        }
    }

    record ImageSource(String sourceType, UUID sourceId, int mediaIndex) {
        String nameKey() { return sourceType + ":" + sourceId + ":" + mediaIndex; }
    }

    private final JdbcTemplate db;
    private final ReleaseJson json;

    ReleaseCanvasProjects(JdbcTemplate db, ReleaseJson json) {
        this.db = db;
        this.json = json;
    }

    Project withImageVersions(UUID owner, Project project) {
        Map<UUID, List<ImageSource>> versions = new LinkedHashMap<>();
        db.query("""
            with recursive ancestors(item_id, source_type, source_id, media_index, depth) as (
                select v.item_id, v.source_type, v.source_id, v.media_index, 1
                from jsonb_to_recordset(cast(? as jsonb)) as head(id uuid, "sourceType" text, "sourceId" uuid, "mediaIndex" int)
                join studio_canvas_image_version v on v.item_id = head.id and v.result_task_id = head."sourceId"
                where v.project_id = ? and v.account_id = ? and head."sourceType" = 'TASK'
                  and head."sourceId" is not null and coalesce(head."mediaIndex", 0) = 0
                union all
                select v.item_id, v.source_type, v.source_id, v.media_index, a.depth + 1
                from ancestors a
                join studio_canvas_image_version v on v.item_id = a.item_id and v.result_task_id = a.source_id
                where v.project_id = ? and v.account_id = ? and a.source_type = 'TASK' and a.media_index = 0
            ) cycle item_id, source_type, source_id, media_index set is_cycle using route
            select item_id, source_type, source_id, media_index from ancestors
            where not is_cycle order by item_id, depth desc
            """, row -> {
                UUID item = row.getObject(1, UUID.class);
                versions.computeIfAbsent(item, ignored -> new ArrayList<>()).add(
                    new ImageSource(row.getString(2), row.getObject(3, UUID.class), row.getInt(4)));
            }, json.encode(project.items()), project.id(), owner, project.id(), owner);
        return new Project(project.id(), project.title(), project.version(), project.updatedAt(),
            project.items(), project.edges(), project.viewport(), versions);
    }

    List<Summary> list(UUID owner) {
        return db.query("select " + SUMMARY_COLUMNS + """
             from studio_canvas_project where account_id = ? order by updated_at desc, id
            """, (row, ignored) -> new Summary(row.getObject("id", UUID.class), row.getString("title"),
            row.getInt("version"), row.getObject("updated_at", OffsetDateTime.class)), owner);
    }

    Project create(UUID owner, String title) {
        lock(owner);
        requireNewProjectCapacity(owner);
        return db.queryForObject("""
            insert into studio_canvas_project (id, account_id, title) values (?, ?, ?) returning
            """ + PROJECT_COLUMNS, (row, ignored) -> project(row), UUID.randomUUID(), owner, title);
    }

    Project owned(UUID owner, UUID id) {
        return db.query("select " + PROJECT_COLUMNS + " from studio_canvas_project where id = ? and account_id = ?",
            (row, ignored) -> project(row), id, owner).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    Project save(UUID owner, UUID id, int version, String title, List<Item> items) {
        Project current = owned(owner, id);
        return save(owner, id, version, title, items, pruneEdges(current.edges(), items), current.viewport());
    }

    Project save(UUID owner, UUID id, int version, String title, List<Item> items, List<Edge> edges, Viewport viewport) {
        List<Edge> safeEdges = edges == null ? List.of() : edges;
        if (safeEdges.size() > MAX_EDGES) throw invalid("每个画布最多创建 " + MAX_EDGES + " 条连线");
        String encodedItems = json.encode(items);
        String encodedEdges = json.encode(safeEdges);
        String encodedViewport = viewport == null ? null : json.encode(viewport);
        if (bytes(encodedItems) + bytes(encodedEdges) > MAX_LAYOUT_BYTES) throw invalid("画布内容过长，请减少文案或节点");
        checkCapacity(items.size(), encodedItems, encodedEdges, reservedImages(owner, id));
        return db.query("""
            update studio_canvas_project
            set title = ?, version = version + 1, items = cast(? as jsonb), edges = cast(? as jsonb),
                viewport = cast(? as jsonb), updated_at = clock_timestamp()
            where id = ? and account_id = ? and version = ? returning
            """ + PROJECT_COLUMNS, (row, ignored) -> project(row),
            title, encodedItems, encodedEdges, encodedViewport, id, owner, version)
            .stream().findFirst().orElseThrow(ReleaseCanvasProjects::versionConflict);
    }

    static List<Edge> pruneEdges(List<Edge> edges, List<Item> items) {
        if (edges == null || edges.isEmpty()) return List.of();
        Set<UUID> validIds = new HashSet<>();
        for (Item item : items) {
            if (!"GROUP".equals(item.type())) validIds.add(item.id());
        }
        return edges.stream().filter(edge -> validIds.contains(edge.sourceId()) && validIds.contains(edge.targetId())).toList();
    }

    ImageSource requireRegionItem(UUID owner, RegionEdit edit) {
        return imageSource(requireRegionItem(owned(owner, edit.projectId()), edit));
    }

    ImageSource imageSource(Project project, UUID id) {
        Item item = imageItem(project, id);
        if (item == null || item.sourceType() == null || item.sourceId() == null) throw ReleaseInput.missing();
        return imageSource(item);
    }

    boolean hasTaskImage(UUID owner, UUID projectId, UUID taskId, int index) {
        return owned(owner, projectId).items().stream().anyMatch(item -> "IMAGE".equals(item.type())
            && "TASK".equals(item.sourceType()) && taskId.equals(item.sourceId()) && mediaIndex(item) == index);
    }

    void requireVideoItem(UUID owner, VideoEdit edit) {
        requireVideoItem(owned(owner, edit.projectId()), edit);
    }

    Project applyVideo(UUID owner, Project project, VideoEdit edit, UUID resultTask) {
        return replaceSource(owner, project, requireVideoItem(project, edit), resultTask);
    }

    private static Item requireVideoItem(Project project, VideoEdit edit) {
        Item current = mediaItem(project, edit.itemId(), "VIDEO");
        if (current == null || !"TASK".equals(current.sourceType()) || !edit.sourceId().equals(current.sourceId())
                || mediaIndex(current) != 0) throw videoSourceChanged();
        return current;
    }

    private static RuntimeException videoSourceChanged() {
        return conflict("CANVAS_VIDEO_SOURCE_CHANGED", "视频卡片已修改或移除，请重新选择要修改的视频");
    }

    Project applyRegion(UUID owner, Project project, RegionEdit edit, UUID resultTask, boolean add) {
        if (!add) return replaceSource(owner, project, requireRegionItem(project, edit), resultTask);
        List<Item> items = new ArrayList<>(project.items());
        int slot = placement(items);
        items.add(new Item(UUID.randomUUID(), "IMAGE", slot % 3 * 300, slot / 3 * 248, null, "TASK",
            resultTask, 0, "局部修改"));
        return save(owner, project.id(), project.version(), project.title(), items, project.edges(), project.viewport());
    }

    boolean autoApplyRegion(UUID owner, RegionEdit edit, UUID resultTask) {
        lock(owner);
        try {
            Project project = owned(owner, edit.projectId());
            replaceSource(owner, project, requireRegionItem(project, edit), resultTask);
            return true;
        } catch (ApiException unavailable) {
            if (unavailable.status() == 404 || "CANVAS_EDIT_SOURCE_CHANGED".equals(unavailable.code())
                    || "CANVAS_LAYOUT_LIMIT".equals(unavailable.code())) return false;
            throw unavailable;
        }
    }

    private Project replaceSource(UUID owner, Project project, Item current, UUID resultTask) {
        List<Item> items = new ArrayList<>(project.items());
        items.set(items.indexOf(current), withSource(current, new ImageSource("TASK", resultTask, 0)));
        String encodedItems = json.encode(items);
        String encodedEdges = json.encode(project.edges());
        checkCapacity(items.size(), encodedItems, encodedEdges, reservedImages(owner, project.id()));
        if (current.sourceType() != null && current.sourceId() != null) {
            db.update("""
                insert into studio_canvas_image_version (project_id, account_id, item_id, result_task_id,
                    source_type, source_id, media_index)
                values (?, ?, ?, ?, ?, ?, ?)
                on conflict (project_id, item_id, result_task_id) do nothing
                """, project.id(), owner, current.id(), resultTask, current.sourceType(), current.sourceId(), mediaIndex(current));
        }
        return db.query("""
            update studio_canvas_project set version = version + 1, items = cast(? as jsonb), updated_at = clock_timestamp()
            where id = ? and account_id = ? and version = ? returning
            """ + PROJECT_COLUMNS, (row, ignored) -> project(row), encodedItems, project.id(), owner, project.version())
            .stream().findFirst().orElseThrow(ReleaseCanvasProjects::versionConflict);
    }

    ImageSource previousSource(UUID owner, Project project, UUID item) {
        return previousSource(owner, project, item, "IMAGE");
    }

    ImageSource previousSource(UUID owner, Project project, UUID item, String kind) {
        Item current = mediaItem(project, item, kind);
        if (current == null || !"TASK".equals(current.sourceType()) || current.sourceId() == null || mediaIndex(current) != 0) {
            return null;
        }
        return db.query("""
            select source_type, source_id, media_index from studio_canvas_image_version
            where project_id = ? and account_id = ? and item_id = ? and result_task_id = ?
            """, (row, ignored) -> new ImageSource(row.getString(1), row.getObject(2, UUID.class), row.getInt(3)),
            project.id(), owner, item, current.sourceId()).stream().findFirst().orElse(null);
    }

    Project undoRegion(UUID owner, Project project, UUID item, UUID expectedTaskId, ImageSource previous) {
        return undoVersion(owner, project, item, expectedTaskId, previous, "IMAGE");
    }

    Project undoVersion(UUID owner, Project project, UUID item, UUID expectedTaskId, ImageSource previous, String kind) {
        boolean video = "VIDEO".equals(kind);
        Item current = mediaItem(project, item, kind);
        if (current == null || !"TASK".equals(current.sourceType()) || !expectedTaskId.equals(current.sourceId())
                || mediaIndex(current) != 0) throw video ? videoSourceChanged() : regionSourceChanged();
        if (previous == null) throw conflict("CANVAS_EDIT_NO_UNDO", video ? "这段视频没有可以恢复的上一版本" : "这张图片没有可以恢复的上一版本");
        List<Item> items = new ArrayList<>(project.items());
        Item restored = withSource(current, previous);
        if (restored.imageNames() != null) {
            var names = new LinkedHashMap<>(restored.imageNames());
            names.remove(imageSource(current).nameKey());
            restored = restored.withImageNames(names);
        }
        items.set(items.indexOf(current), restored);
        return save(owner, project.id(), project.version(), project.title(), items, project.edges(), project.viewport());
    }

    private static Item requireRegionItem(Project project, RegionEdit edit) {
        Item current = imageItem(project, edit.itemId());
        if (current == null || !edit.sourceType().equals(current.sourceType()) || !edit.sourceId().equals(current.sourceId())
                || edit.mediaIndex() != mediaIndex(current)) throw regionSourceChanged();
        return current;
    }

    private static Item imageItem(Project project, UUID id) {
        return mediaItem(project, id, "IMAGE");
    }

    private static Item mediaItem(Project project, UUID id, String type) {
        return project.items().stream().filter(item -> id.equals(item.id()) && type.equals(item.type()))
            .findFirst().orElse(null);
    }

    private static int mediaIndex(Item item) {
        return item.mediaIndex() == null ? 0 : item.mediaIndex();
    }

    static ImageSource imageSource(Item item) {
        return new ImageSource(item.sourceType(), item.sourceId(), mediaIndex(item));
    }

    private static Item withSource(Item item, ImageSource source) {
        return new Item(item.id(), item.type(), item.x(), item.y(), item.text(), source.sourceType(), source.sourceId(),
            "TASK".equals(source.sourceType()) ? source.mediaIndex() : null, item.label(), item.imageNames(),
            item.width(), item.height(), null, item.draft());
    }

    private static RuntimeException regionSourceChanged() {
        return conflict("CANVAS_EDIT_SOURCE_CHANGED", "图片卡片已换图或删除，仍可将候选结果另存为新卡片");
    }

    void lock(UUID owner) {
        // Share the lock between interactive editing, task admission and worker delivery.
        db.queryForList("select pg_advisory_xact_lock(?, ?)", OWNER_LOCK, owner.hashCode());
    }

    void reserveGeneration(UUID owner, boolean createProject, UUID projectId) {
        reserveGeneration(owner, createProject, projectId, null, null);
    }

    void reserveGeneration(UUID owner, boolean createProject, UUID projectId, UUID targetItemId, String expectedType) {
        lock(owner);
        if (createProject) {
            requireNewProjectCapacity(owner);
        } else {
            Project project = owned(owner, projectId);
            if (targetItemId != null) {
                Item target = mediaItem(project, targetItemId, expectedType);
                if (target == null) throw invalid("所选画布目标节点不存在或类型不匹配");
                checkCapacity(project.items().size(), json.encode(project.items()), json.encode(project.edges()),
                    reservedImages(owner, projectId));
            } else {
                checkCapacity(project.items().size(), json.encode(project.items()), json.encode(project.edges()),
                    reservedImages(owner, projectId) + 1);
            }
        }
    }

    UUID attachGeneration(UUID owner, UUID taskId, UUID projectId, String prompt, int resultCount, String type,
                          CommerceSource commerceSource, String skillTitle) {
        return attachGeneration(owner, taskId, projectId, null, prompt, resultCount, type, commerceSource, skillTitle);
    }

    UUID attachGeneration(UUID owner, UUID taskId, UUID projectId, UUID targetItemId, String prompt, int resultCount,
                          String type, CommerceSource commerceSource, String skillTitle) {
        lock(owner);
        String firstLine = prompt.lines().map(String::strip).filter(line -> !line.isEmpty()).findFirst()
            .orElse("VIDEO".equals(type) ? "视频生成" : "图片生成");
        String title = commerceSource == null
            ? firstLine.substring(0, firstLine.offsetByCodePoints(0, Math.min(40, firstLine.codePointCount(0, firstLine.length()))))
            : skillTitle;
        Project current = projectId == null ? null : owned(owner, projectId);
        List<Item> items = current == null ? new ArrayList<>() : new ArrayList<>(current.items());
        String encodedEdges = current == null ? "[]" : json.encode(current.edges());
        int targetIndex = -1;
        if (current != null && targetItemId != null) {
            for (int i = 0; i < items.size(); i++) {
                Item candidate = items.get(i);
                if (targetItemId.equals(candidate.id()) && type.equals(candidate.type())) {
                    targetIndex = i;
                    break;
                }
            }
        }
        boolean deliveredInPlace = false;
        for (int index = 0; index < resultCount; index++) {
            if (index == 0 && targetIndex >= 0) {
                Item target = items.get(targetIndex);
                if (target.sourceType() != null && target.sourceId() != null) {
                    db.update("""
                        insert into studio_canvas_image_version (project_id, account_id, item_id, result_task_id,
                            source_type, source_id, media_index)
                        values (?, ?, ?, ?, ?, ?, ?)
                        on conflict (project_id, item_id, result_task_id) do nothing
                        """, projectId, owner, target.id(), taskId, target.sourceType(), target.sourceId(), mediaIndex(target));
                }
                items.set(targetIndex, target.deliverTask(taskId, 0, resultCount == 1 ? title : title + " · 1"));
                deliveredInPlace = true;
                continue;
            }
            int x;
            int y;
            if (targetIndex >= 0) {
                Item base = items.get(targetIndex);
                x = Math.max(-100_000, Math.min(100_000, base.x()));
                y = Math.max(-100_000, Math.min(100_000, base.y() + index * 260));
            } else {
                int slot = placement(items);
                x = slot % 3 * 300;
                y = slot / 3 * 248;
            }
            UUID itemId = UUID.randomUUID();
            items.add(new Item(itemId, type, x, y, null, "TASK", taskId,
                index, resultCount == 1 ? title : title + " · " + (index + 1)));
            if (commerceSource != null) {
                db.update("""
                    insert into studio_canvas_image_version (project_id, account_id, item_id, result_task_id,
                        source_type, source_id, media_index) values (?, ?, ?, ?, 'TASK', ?, ?)
                    """, projectId, owner, itemId, taskId, commerceSource.sourceId(), commerceSource.mediaIndex());
            }
        }
        String encoded = json.encode(items);
        if (current == null) {
            checkCapacity(items.size(), encoded, encodedEdges, 0);
            UUID created = UUID.randomUUID();
            db.update("insert into studio_canvas_project (id, account_id, title, items) values (?, ?, ?, cast(? as jsonb))",
                created, owner, title, encoded);
            return created;
        }
        int remainingReserved = Math.max(0, reservedImages(owner, projectId) - (deliveredInPlace ? 0 : 1));
        checkCapacity(items.size(), encoded, encodedEdges, remainingReserved);
        db.update("""
            update studio_canvas_project set version = version + 1, items = cast(? as jsonb), updated_at = clock_timestamp()
            where id = ? and account_id = ?
            """, encoded, projectId, owner);
        return projectId;
    }

    static RuntimeException versionConflict() {
        return conflict("CANVAS_VERSION_CONFLICT", "画布已在其他页面更新，请重新加载后再保存");
    }

    private void requireNewProjectCapacity(UUID owner) {
        int count = db.queryForObject("""
            select (select count(*) from studio_canvas_project where account_id = ?)
                 + (select count(*) from studio_generation_task
                    where account_id = ? and create_canvas_project and status in ('QUEUED', 'RUNNING'))
            """, Integer.class, owner, owner);
        if (count >= MAX_PROJECTS) throw conflict("CANVAS_PROJECT_LIMIT", "账号最多创建 30 个项目，等待中的生图项目也占用名额");
    }

    private int reservedImages(UUID owner, UUID project) {
        return db.queryForObject("""
            select count(*) from studio_generation_task t join studio_generation_quote q on q.id = t.quote_id
            where t.account_id = ? and t.canvas_project_id = ? and t.canvas_target_item_id is null
              and t.status in ('QUEUED', 'RUNNING')
              and q.image_edit is null and q.video_edit is null
            """, Integer.class, owner, project);
    }

    private static void checkCapacity(int items, String encodedItems, String encodedEdges, int reserved) {
        if (items + reserved > MAX_ITEMS) {
            throw conflict("CANVAS_ITEM_LIMIT", "画布最多容纳 " + MAX_ITEMS + " 个节点，生成中的任务也占用位置");
        }
        if (bytes(encodedItems) + bytes(encodedEdges) + reserved * RESERVED_IMAGE_BYTES > MAX_LAYOUT_BYTES) {
            throw conflict("CANVAS_LAYOUT_LIMIT", "画布可用空间不足，请减少文案或节点后重试");
        }
    }

    private static int bytes(String encoded) {
        return encoded.getBytes(StandardCharsets.UTF_8).length;
    }

    private static int placement(List<Item> items) {
        // A card is 256×220; the reserved grid leaves space around it.
        for (int slot = 0; ; slot++) {
            int x = slot % 3 * 300;
            int y = slot / 3 * 248;
            if (items.stream().noneMatch(item -> Math.abs(item.x() - x) < 270 && Math.abs(item.y() - y) < 220)) return slot;
        }
    }

    private Project project(ResultSet row) throws SQLException {
        String rawEdges = row.getString("edges");
        String rawViewport = row.getString("viewport");
        return new Project(
            row.getObject("id", UUID.class),
            row.getString("title"),
            row.getInt("version"),
            row.getObject("updated_at", OffsetDateTime.class),
            json.decode(row.getString("items"), ITEMS),
            rawEdges == null ? List.of() : json.decode(rawEdges, EDGES),
            rawViewport == null ? null : json.decode(rawViewport, VIEWPORT),
            Map.of()
        );
    }
}
