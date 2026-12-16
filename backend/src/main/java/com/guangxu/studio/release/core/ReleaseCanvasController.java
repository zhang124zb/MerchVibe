package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.ReferenceImageStore;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseCanvasProjects.Draft;
import com.guangxu.studio.release.core.ReleaseCanvasProjects.Edge;
import com.guangxu.studio.release.core.ReleaseCanvasProjects.ImageSource;
import com.guangxu.studio.release.core.ReleaseCanvasProjects.Item;
import com.guangxu.studio.release.core.ReleaseCanvasProjects.Project;
import com.guangxu.studio.release.core.ReleaseCanvasProjects.Summary;
import com.guangxu.studio.release.core.ReleaseCanvasProjects.Viewport;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseCanvasProjects.MAX_EDGES;
import static com.guangxu.studio.release.core.ReleaseCanvasProjects.MAX_ITEMS;
import static com.guangxu.studio.release.core.ReleaseCanvasProjects.imageSource;
import static com.guangxu.studio.release.core.ReleaseCanvasProjects.pruneEdges;
import static com.guangxu.studio.release.core.ReleaseCanvasProjects.versionConflict;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;

@RestController
@Profile("release & user-api")
@RequestMapping(ReleaseCanvasController.PATH)
class ReleaseCanvasController {
    static final String PATH = "/api/v1/canvas/projects";
    private static final int MAX_POSITION = 100_000;
    private static final int MAX_MEDIA_NAME = 10;
    private static final int MAX_TEXT_LENGTH = 2_000;
    private static final int MAX_DRAFT_PROMPT = 4_000;
    private static final Set<String> ITEM_TYPES = Set.of("IMAGE", "VIDEO", "TEXT", "AUDIO", "GROUP");
    private static final Set<String> IMAGE_SOURCES = Set.of("TASK", "REFERENCE", "UPLOAD");
    private static final Set<String> VIDEO_SOURCES = Set.of("TASK", "UPLOAD");
    private static final Set<String> AUDIO_SOURCES = Set.of("UPLOAD");

    private final ReleaseIdentity identity;
    private final ReleaseCanvasProjects projects;
    private final ReleaseJobs jobs;
    private final ObjectProvider<ReferenceImageStore> references;
    private final ReleaseCanvasAssets assets;
    private final ReleaseAudioAssetStore audioAssets;

    ReleaseCanvasController(ReleaseIdentity identity, ReleaseCanvasProjects projects, ReleaseJobs jobs,
                            ObjectProvider<ReferenceImageStore> references, ReleaseCanvasAssets assets,
                            ReleaseAudioAssetStore audioAssets) {
        this.identity = identity;
        this.projects = projects;
        this.jobs = jobs;
        this.references = references;
        this.assets = assets;
        this.audioAssets = audioAssets;
    }

    record CreateRequest(JsonNode title) {}
    record SaveRequest(JsonNode title, JsonNode version, List<JsonNode> items, List<JsonNode> edges, JsonNode viewport) {}
    private record MediaSource(String kind, String type, UUID id, Integer index) {}

    @GetMapping
    List<Summary> list(HttpServletRequest request) {
        return projects.list(identity.requireUser(request));
    }

    @PostMapping
    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public ResponseEntity<Project> create(HttpServletRequest request, @RequestBody CreateRequest input) {
        UUID owner = identity.requireUser(request);
        String title = projectTitle(input.title());
        Project created = projects.create(owner, title);
        return ResponseEntity.created(URI.create(PATH + "/" + created.id())).body(created);
    }

    @GetMapping("/{id}")
    Project read(HttpServletRequest request, @PathVariable String id) {
        UUID owner = identity.requireUser(request);
        return projects.withImageVersions(owner, projects.owned(owner, ReleaseInput.id(id)));
    }

    @PutMapping("/{id}")
    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public Project save(HttpServletRequest request, @PathVariable String id, @RequestBody SaveRequest input) {
        UUID owner = identity.requireUser(request);
        UUID projectId = ReleaseInput.id(id);
        projects.lock(owner);
        Project previous = projects.owned(owner, projectId);
        int version = integer(input.version(), 1, Integer.MAX_VALUE - 1, "画布版本无效");
        if (previous.version() != version) throw versionConflict();
        String title = projectTitle(input.title());
        List<Item> items = validateItems(owner, projectId, input.items(), previous.items());
        List<Edge> edges = input.edges() == null
            ? pruneEdges(previous.edges(), items)
            : validateEdges(input.edges(), items);
        Viewport viewport = validateViewport(input.viewport(), previous.viewport());
        Project saved = projects.withImageVersions(owner,
            projects.save(owner, projectId, version, title, items, edges, viewport));
        requireNamedSources(saved);
        return saved;
    }

    private List<Item> validateItems(UUID owner, UUID projectId, List<JsonNode> changes, List<Item> prior) {
        if (changes == null || changes.size() > MAX_ITEMS) throw invalid("每个画布最多添加 " + MAX_ITEMS + " 个节点");
        var priorItems = new HashMap<UUID, Item>();
        for (Item item : prior) priorItems.put(item.id(), item);
        var validatedSources = new HashSet<MediaSource>();
        var ids = new HashSet<UUID>();
        var items = new ArrayList<Item>(changes.size());
        for (JsonNode change : changes) {
            if (change == null || !change.isObject()) throw invalid("画布元素格式无效");
            Item item = item(change);
            if (!ids.add(item.id())) throw invalid("画布元素标识重复");
            MediaSource source = source(item);
            Item previous = priorItems.get(item.id());
            // Existing references can be moved after the source expires or is removed.
            if (source != null) {
                if (previous != null && source.equals(source(previous))) {
                    if (!change.has("imageNames")) item = item.withImageNames(previous.imageNames());
                } else if (validatedSources.add(source)) {
                    requireMedia(owner, projectId, source);
                }
            }
            items.add(item);
        }
        return items;
    }

    private static MediaSource source(Item item) {
        return item.sourceType() == null || item.sourceId() == null
            ? null
            : new MediaSource(item.type(), item.sourceType(), item.sourceId(), item.mediaIndex());
    }

    private static Item item(JsonNode change) {
        UUID id = itemId(change.path("id").textValue());
        String type = ReleaseInput.choice(change.path("type").textValue(), ITEM_TYPES, "画布元素类型无效");
        JsonNode names = change.get("imageNames");
        if (names != null && !names.isNull() && ("TEXT".equals(type) || "GROUP".equals(type) || "AUDIO".equals(type))) {
            throw invalid("仅图片和视频可以设置版本名称");
        }
        int x = integer(change.get("x"), -MAX_POSITION, MAX_POSITION, "画布坐标无效");
        int y = integer(change.get("y"), -MAX_POSITION, MAX_POSITION, "画布坐标无效");
        Integer width = optionalInteger(change.get("width"), 140, 4_000, "节点宽度无效");
        Integer height = optionalInteger(change.get("height"), 96, 4_000, "节点高度无效");
        String label = optionalLabel(change.get("label"), 90, "节点名称最多 90 字");
        Draft draft = parseDraft(change.get("draft"));

        if ("TEXT".equals(type)) {
            JsonNode textNode = change.get("text");
            String body = textNode == null || textNode.isNull() ? "" : text(textNode, MAX_TEXT_LENGTH, "文案最多 2000 字");
            return new Item(id, type, x, y, body, null, null, null, label, null, width, height, null, draft);
        }
        if ("GROUP".equals(type)) {
            int groupWidth = width == null ? 540 : Math.max(200, width);
            int groupHeight = height == null ? 380 : Math.max(160, height);
            String groupTitle = label == null || label.isEmpty() ? "新建编组" : label;
            return new Item(id, type, x, y, null, null, null, null, groupTitle, null, groupWidth, groupHeight, null, draft);
        }

        String rawSourceType = change.path("sourceType").textValue();
        boolean emptyNode = rawSourceType == null || rawSourceType.isBlank() || "EMPTY".equals(rawSourceType);
        if (emptyNode) {
            if (change.hasNonNull("sourceId") || (names != null && !names.isNull() && names.size() > 0)) {
                throw invalid("空节点不能携带素材标识或版本名称");
            }
            return new Item(id, type, x, y, null, null, null, null, label, null, width, height, null, draft);
        }

        Set<String> allowedSources = switch (type) {
            case "VIDEO" -> VIDEO_SOURCES;
            case "AUDIO" -> AUDIO_SOURCES;
            default -> IMAGE_SOURCES;
        };
        String sourceType = ReleaseInput.choice(rawSourceType, allowedSources, "素材来源无效");
        UUID sourceId = itemId(change.path("sourceId").textValue());
        Integer index = null;
        if ("TASK".equals(sourceType)) {
            boolean singleMedia = "VIDEO".equals(type) || "AUDIO".equals(type);
            index = change.hasNonNull("mediaIndex")
                ? integer(change.get("mediaIndex"), 0, singleMedia ? 0 : Integer.MAX_VALUE, "生成结果序号无效") : 0;
        }
        Integer durationMs = ("VIDEO".equals(type) || "AUDIO".equals(type))
            ? optionalInteger(change.get("durationMs"), 1, 600_000, "媒体时长无效")
            : null;
        return new Item(id, type, x, y, null, sourceType, sourceId, index, label, mediaNames(names),
            width, height, durationMs, draft);
    }

    private static Draft parseDraft(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isObject()) throw invalid("节点草稿配置格式无效");
        String prompt = optionalText(node.get("prompt"), MAX_DRAFT_PROMPT, "草稿提示词最多 4000 字");
        String modelId = optionalLabel(node.get("modelId"), 120, "草稿模型标识无效");
        String ratio = optionalLabel(node.get("ratio"), 24, "草稿画幅比例无效");
        String quality = optionalLabel(node.get("quality"), 24, "草稿清晰度无效");
        Integer duration = optionalInteger(node.get("duration"), 1, 120, "草稿时长无效");
        String color = optionalLabel(node.get("color"), 24, "编组颜色无效");
        if (prompt == null && modelId == null && ratio == null && quality == null && duration == null && color == null) {
            return null;
        }
        return new Draft(prompt, modelId, ratio, quality, duration, color);
    }

    private static List<Edge> validateEdges(List<JsonNode> rawEdges, List<Item> items) {
        if (rawEdges.size() > MAX_EDGES) throw invalid("每个画布最多创建 " + MAX_EDGES + " 条连线");
        Map<UUID, Item> connectableNodes = new HashMap<>();
        for (Item item : items) {
            if (!"GROUP".equals(item.type())) connectableNodes.put(item.id(), item);
        }
        Set<UUID> edgeIds = new HashSet<>();
        Set<String> pairs = new HashSet<>();
        Map<UUID, List<UUID>> adjacency = new HashMap<>();
        Map<UUID, Integer> inDegree = new HashMap<>();
        for (UUID nodeId : connectableNodes.keySet()) {
            adjacency.put(nodeId, new ArrayList<>());
            inDegree.put(nodeId, 0);
        }
        List<Edge> edges = new ArrayList<>(rawEdges.size());
        for (JsonNode node : rawEdges) {
            if (node == null || !node.isObject()) throw invalid("节点连线格式无效");
            UUID id = itemId(node.path("id").textValue());
            if (!edgeIds.add(id)) throw invalid("节点连线标识重复");
            UUID sourceId = itemId(node.path("sourceId").textValue());
            UUID targetId = itemId(node.path("targetId").textValue());
            if (sourceId.equals(targetId)) throw invalid("节点不能连接到自身");
            if (!connectableNodes.containsKey(sourceId) || !connectableNodes.containsKey(targetId)) {
                throw invalid("连线指向了不存在或不支持连线的节点");
            }
            if (!pairs.add(sourceId + "->" + targetId)) throw invalid("同一对节点之间不能重复连线");
            String role = optionalLabel(node.get("role"), 24, "连线角色标签无效");
            adjacency.get(sourceId).add(targetId);
            inDegree.put(targetId, inDegree.get(targetId) + 1);
            edges.add(new Edge(id, sourceId, targetId, role));
        }
        ArrayDeque<UUID> queue = new ArrayDeque<>();
        for (var entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) queue.add(entry.getKey());
        }
        int visited = 0;
        while (!queue.isEmpty()) {
            UUID current = queue.poll();
            visited++;
            for (UUID neighbor : adjacency.get(current)) {
                int nextDegree = inDegree.get(neighbor) - 1;
                inDegree.put(neighbor, nextDegree);
                if (nextDegree == 0) queue.add(neighbor);
            }
        }
        if (visited != connectableNodes.size()) {
            throw invalid("节点连线不能形成循环引用");
        }
        return edges;
    }

    private static Viewport validateViewport(JsonNode raw, Viewport previous) {
        if (raw == null) return previous;
        if (raw.isNull()) return null;
        if (!raw.isObject()) throw invalid("画布视口格式无效");
        double x = finiteNumber(raw.get("x"), -500_000, 500_000, "画布视口坐标无效");
        double y = finiteNumber(raw.get("y"), -500_000, 500_000, "画布视口坐标无效");
        double zoom = finiteNumber(raw.get("zoom"), 0.001, 3.0, "画布缩放比例无效");
        return new Viewport(x, y, zoom);
    }

    private static Map<String, String> mediaNames(JsonNode names) {
        if (names == null || names.isNull()) return null;
        if (!names.isObject()) throw invalid("素材名称格式无效");
        var result = new LinkedHashMap<String, String>();
        for (var entry : names.properties()) {
            String name = entry.getValue().textValue();
            if (name == null) throw invalid("素材名称格式无效");
            name = name.strip();
            if (name.isEmpty() || name.codePointCount(0, name.length()) > MAX_MEDIA_NAME
                    || name.codePoints().anyMatch(Character::isISOControl)
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(name)) {
                throw invalid("素材名称须为 1 到 10 个字");
            }
            result.put(entry.getKey(), name);
        }
        return result.isEmpty() ? null : result;
    }

    private static void requireNamedSources(Project project) {
        for (Item item : project.items()) {
            if (item.imageNames() == null || item.imageNames().isEmpty()) continue;
            var allowed = new HashSet<String>();
            if (item.sourceType() != null && item.sourceId() != null) {
                allowed.add(imageSource(item).nameKey());
            }
            for (ImageSource source : project.imageVersions().getOrDefault(item.id(), List.of())) {
                allowed.add(source.nameKey());
            }
            if (!allowed.containsAll(item.imageNames().keySet())) throw invalid("素材名称对应的版本不在当前画布卡片中");
        }
    }

    private void requireMedia(UUID owner, UUID projectId, MediaSource source) {
        if ("AUDIO".equals(source.kind())) {
            if (!audioAssets.exists(owner, projectId, source.id())) {
                throw new ApiException(404, "CANVAS_AUDIO_NOT_FOUND", "未找到项目音频素材");
            }
            return;
        }
        if ("TASK".equals(source.type())) {
            jobs.requireAttachableMedia(owner, source.id(), source.index(), source.kind());
        } else if ("UPLOAD".equals(source.type())) {
            assets.requireOwned(owner, source.id(), source.kind());
        } else {
            ReferenceImageStore store = references.getIfAvailable();
            if (store == null) throw missingImage();
            store.requireOwned(owner, source.id(), false);
        }
    }

    private static UUID itemId(String value) {
        try {
            return ReleaseInput.id(value);
        } catch (ApiException exception) {
            throw invalid("画布元素或素材标识无效");
        }
    }

    private static String projectTitle(JsonNode value) {
        String message = "请输入 80 字以内的项目名称";
        return ReleaseInput.text(text(value, 80, message), 80, message);
    }

    private static String optionalText(JsonNode value, int limit, String message) {
        if (value == null || value.isNull()) return null;
        return text(value, limit, message);
    }

    private static String optionalLabel(JsonNode value, int limit, String message) {
        if (value == null || value.isNull()) return null;
        String cleaned = text(value, limit, message).strip();
        if (cleaned.codePoints().anyMatch(Character::isISOControl)) throw invalid(message);
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static String text(JsonNode value, int limit, String message) {
        String content = value == null ? null : value.textValue();
        if (content == null || content.length() > limit || content.indexOf(0) >= 0
            || !StandardCharsets.UTF_8.newEncoder().canEncode(content)) throw invalid(message);
        return content;
    }

    private static Integer optionalInteger(JsonNode value, int minimum, int maximum, String message) {
        if (value == null || value.isNull()) return null;
        return integer(value, minimum, maximum, message);
    }

    private static int integer(JsonNode value, int minimum, int maximum, String message) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()
            || value.intValue() < minimum || value.intValue() > maximum) throw invalid(message);
        return value.intValue();
    }

    private static double finiteNumber(JsonNode value, double minimum, double maximum, String message) {
        if (value == null || !value.isNumber()) throw invalid(message);
        double number = value.doubleValue();
        if (!Double.isFinite(number) || number < minimum || number > maximum) throw invalid(message);
        return number;
    }

    private static ApiException missingImage() {
        return new ApiException(404, "CANVAS_IMAGE_NOT_FOUND", "图片已失效或无法使用");
    }
}
