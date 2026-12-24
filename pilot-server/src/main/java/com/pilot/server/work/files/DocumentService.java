package com.pilot.server.work.files;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.tool.office.DocumentRenderer;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.work.products.WorkProductService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 产物工作台可编辑源服务：版本化 Document 与派生产物 Artifact 分离管理。
 * 导出直接调用 {@link DocumentRenderer}，与 office 工具同源且不经过模型。
 */
@Service
public class DocumentService {

    private static final String KIND = "studio-document"; // 文档主记录在 AutomationStore 中的类别名
    private static final String VERSION_KIND = "studio-version"; // 历史版本快照类别名
    private static final Pattern SAFE_ID = Pattern.compile("^(doc|sta)_[a-f0-9]{32}$"); // 合法文档与产物主键格式
    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,128}$"); // 合法会话主键格式
    private static final long MAX_SPEC_BYTES = 2_000_000L; // 单份可编辑源 UTF-8 字节上限（2 MB）
    private static final int MAX_TITLE_CHARS = 120; // 文档标题最大字符数
    private static final ObjectMapper JSON = Jsons.mapper(); // 共享 JSON 编解码器

    /** 可编辑源：version 由 AutomationStore 乐观锁管理，读取时以其为准。 */
    public record Document(String id, String sessionId, String title, String kind, String spec, String specHash,
        long version, String createdBy, String createdAt, String updatedAt) {
    }

    public record Version(long version, String spec, String specHash, String createdAt, String createdBy) {
    }

    /** 派生产物：永不原地覆盖，每次导出产生新记录。 */
    public record Artifact(String id, String documentId, long documentVersion, String format, String filename,
        long bytes, String sha256, String verification, String createdAt) {
    }

    public record RenderResult(Document document, List<Artifact> artifacts) {
    }

    public record Download(Path file, String filename, String mediaType) {
    }

    private final AutomationStore store; // 文档与版本元数据持久化存储
    private final WorkProductService products; // 可选已有成果读取服务（仅 importProduct 使用）
    private final DocumentArtifactStore artifactStore; // 派生产物渲染、下载与清理协作者

    public DocumentService(AutomationStore store, PilotDataDir dataDir, WorkProductService products) {
        this.store = Checks.isNotNull(store, "AutomationStore 不能为空");
        PilotDataDir checkedDataDir = Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        this.products = products;
        this.artifactStore = new DocumentArtifactStore(this.store, checkedDataDir, JSON);
    }

    public List<Document> list(String sessionId) {
        return store.list(KIND).stream().map(this::parse).filter(doc -> doc.sessionId().equals(sessionId))
            .sorted(Comparator.comparing(Document::updatedAt).reversed()).toList();
    }

    public Document get(String sessionId, String id) {
        return require(sessionId, id);
    }

    /** 新文档从第 1 版开始，写入时传 0 表示只允许新增。 */
    public Document create(String sessionId, String title, String kind, String spec, String createdBy) {
        validateSessionId(sessionId);
        String normalized = validateSpec(spec);
        String now = Instant.now().toString();
        Document document = new Document(newId("doc"), sessionId, normalizeTitle(title), normalizeKind(kind),
            normalized, Sha256.hex(normalized), 1, createdBy == null ? "human" : createdBy, now, now);
        Checks.isTrue(store.put(KIND, document.id(), 0, JSON.writeValueAsString(document)),
            () -> new IllegalStateException("文档标识冲突，请重试"));
        return document;
    }

    /** 把原稿留在历史里再保存新稿。写入时还要核对版本，防止两人同时保存互相覆盖。 */
    public Document update(String sessionId, String id, long version, String title, String spec, String createdBy) {
        Document current = require(sessionId, id);
        Checks.isTrue(current.version() == version,
            "文档已被其他编辑更新（当前版本 " + current.version() + "），请刷新后再保存");
        String normalized = validateSpec(spec);
        String now = Instant.now().toString();
        Version snapshot = new Version(current.version(), current.spec(), current.specHash(), current.updatedAt(),
            current.createdBy());
        store.put(VERSION_KIND, id + ":" + current.version(), 0, JSON.writeValueAsString(snapshot));
        Document next = new Document(id, sessionId, normalizeTitle(title), current.kind(), normalized,
            Sha256.hex(normalized), version + 1, createdBy == null ? "human" : createdBy, current.createdAt(), now);
        Checks.isTrue(store.put(KIND, id, version, JSON.writeValueAsString(next)), "并发更新冲突，请刷新后再保存");
        return next;
    }

    /** 当前稿单独存在文档主记录里，得补进历史列表，用户才能看到最新一版。 */
    public List<Version> versions(String sessionId, String id) {
        Document current = require(sessionId, id);
        List<Version> result = new ArrayList<>();
        String prefix = id + ":";
        for (AutomationStore.Document row : store.list(VERSION_KIND)) {
            if (row.id().startsWith(prefix)) {
                result.add(JSON.readValue(row.payload(), Version.class));
            }
        }
        result.add(new Version(current.version(), current.spec(), current.specHash(), current.updatedAt(),
            current.createdBy()));
        return result.stream().sorted(Comparator.comparingLong(Version::version).reversed()).toList();
    }

    /** 回滚不删除历史：把目标版本的 spec 另存为新版本。 */
    public Document rollback(String sessionId, String id, long version, long targetVersion, String createdBy) {
        Document current = require(sessionId, id);
        Version target = versions(sessionId, id).stream().filter(item -> item.version() == targetVersion).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("目标版本不存在：" + targetVersion));
        return update(sessionId, id, version, current.title(), target.spec(), createdBy);
    }

    public RenderResult render(String sessionId, String id, JsonNode body) {
        return artifactStore.render(require(sessionId, id), body);
    }

    public List<Artifact> artifacts(String sessionId, String id) {
        require(sessionId, id);
        return artifactStore.list(id);
    }

    public Download download(String sessionId, String id, String artifactId) {
        return artifactStore.download(require(sessionId, id), artifactId);
    }

    /** 从已有成果快照导入可编辑源：仅保留纯文本段落，明确不含原排版。 */
    public Document importProduct(String sessionId, String productId, String title) {
        WorkProductService productService =
            Checks.isNotNull(products, () -> new IllegalStateException("成果服务未启用"));
        // 只从本次对话已发布的成果里找，读取发布时保存的那份文件。
        WorkProductService.Product product = productService.list(sessionId).stream()
            .filter(item -> item.id().equals(productId)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("成果不存在：" + productId));
        byte[] bytes = productService.content(product);
        List<String> blocks = artifactStore.importTextBlocks(bytes, product.filename());
        // 按段落新建文档，记下只导入了文字，原成果仍可单独下载。
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", normalizeTitle(title));
        payload.put("blocks",
            blocks.stream().map(line -> Map.<String, Object>of("type", "paragraph", "text", line)).toList());
        payload.put("imported_text_only", true);
        return create(sessionId, title, "blocks", JSON.writeValueAsString(payload), "import");
    }

    /** 删除会话下的全部文档工作台数据；工作区源文件不在此列。 */
    public void deleteBySession(String sessionId) {
        for (Document document : list(sessionId)) {
            deleteDocument(document);
        }
    }

    static boolean isSafeId(String id) {
        return id != null && SAFE_ID.matcher(id).matches();
    }

    static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 先删历史版本、派生产物记录与导出目录，最后删文档主记录；
     * 任一步失败均抛出以保留会话支持幂等重试。
     */
    private void deleteDocument(Document document) {
        for (AutomationStore.Document row : store.list(VERSION_KIND, document.id() + ":")) {
            artifactStore.deleteRow(VERSION_KIND, row.id());
        }
        artifactStore.deleteByDocument(document);
        artifactStore.deleteRow(KIND, document.id());
    }

    /** 先核对文档所属的对话，只知道文档编号还不能访问它。 */
    private Document require(String sessionId, String id) {
        Checks.isTrue(isSafeId(id), "文档标识非法");
        return store.get(KIND, id).map(this::parse).filter(doc -> doc.sessionId().equals(sessionId))
            .orElseThrow(() -> new IllegalArgumentException("文档不存在：" + id));
    }

    /** 下次保存用的是存储层维护的版本号，读出来时就以它为准。 */
    private Document parse(AutomationStore.Document row) {
        Document document = JSON.readValue(row.payload(), Document.class);
        return new Document(document.id(), document.sessionId(), document.title(), document.kind(), document.spec(),
            document.specHash(), row.version(), document.createdBy(), document.createdAt(), document.updatedAt());
    }

    /** 先按实际字节数限制大小，再把 JSON 解析后写回，避免缩进和换行影响内容摘要。 */
    private static String validateSpec(String spec) {
        Checks.isNotBlank(spec, "spec 不能为空");
        Checks.isTrue(spec.getBytes(StandardCharsets.UTF_8).length <= MAX_SPEC_BYTES, "spec 超过 2 MB 上限");
        JsonNode node;
        try {
            node = JSON.readTree(spec);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("spec 不是合法 JSON");
        }
        Checks.isTrue(node.isObject(), "spec 必须是 JSON 对象");
        return node.toString();
    }

    private static void validateSessionId(String sessionId) {
        Checks.isTrue(sessionId != null && SESSION_ID_PATTERN.matcher(sessionId).matches(), "会话标识非法");
    }

    private static String normalizeKind(String kind) {
        return "spec".equals(kind) ? "spec" : "blocks";
    }

    private static String normalizeTitle(String title) {
        if (title == null || title.isBlank()) {
            return "未命名文档";
        }
        return title.length() > MAX_TITLE_CHARS ? title.substring(0, MAX_TITLE_CHARS) : title.strip();
    }
}
