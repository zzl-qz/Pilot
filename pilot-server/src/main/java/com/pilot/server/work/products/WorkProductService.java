package com.pilot.server.work.products;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.validation.ValidationSnapshot;
import com.pilot.server.validation.ValidationStatusService;

import tools.jackson.databind.ObjectMapper;

/**
 * 会话工作成果快照服务：将交付文件或结构化内联文档保存为不可变快照，并将来源阅读记录与实时验证结论解耦管理。
 */
@Service
public class WorkProductService {

    public static final String ARTIFACT_GENERAL = "general"; // 普通交付成果
    public static final String ARTIFACT_IMPLEMENTATION_PLAN = "implementation_plan"; // 实施计划产物
    public static final String ARTIFACT_WALKTHROUGH = "walkthrough"; // 变更走查文档产物
    public static final String ARTIFACT_TASK_LIST = "task_list"; // 任务清单产物

    private static final Set<String> ARTIFACT_KINDS =
        Set.of(ARTIFACT_GENERAL, ARTIFACT_IMPLEMENTATION_PLAN, ARTIFACT_WALKTHROUGH, ARTIFACT_TASK_LIST); // 支持的产物类型集合
    private static final String KIND = "work-product"; // AutomationStore 存储文档类别
    private static final int MAX_BYTES = 8 * 1024 * 1024; // 单份成果最大体积（8 MiB）
    private static final int MAX_TITLE_CHARS = 120; // 成果标题最大字符数
    private static final int MAX_SUMMARY_CHARS = 1_200; // 成果说明最大字符数
    private static final Pattern ARTIFACT_ID_PATTERN = Pattern.compile("art_[a-f0-9]{32}"); // 合法成果主键格式

    private final AutomationStore store; // 成果元数据持久化存储
    private final ObjectMapper mapper; // 成果 JSON 序列化器
    private final SessionService sessions; // 会话查询服务
    private final ConversationRepository conversations; // 对话历史仓储（用于核对来源阅读证据）
    private final WorkspaceToolFactory workspaces; // 工作区路径解析器
    private final ValidationStatusService validations; // 产物实时校验结论计算服务
    private final Path root; // 成果快照二进制根目录

    public WorkProductService(AutomationStore store, ObjectMapper mapper, SessionService sessions,
        ConversationRepository conversations, WorkspaceToolFactory workspaces, ValidationStatusService validations,
        PilotDataDir dataDir) {
        this.store = Checks.isNotNull(store, "AutomationStore 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.conversations = Checks.isNotNull(conversations, "ConversationRepository 不能为空");
        this.workspaces = Checks.isNotNull(workspaces, "WorkspaceToolFactory 不能为空");
        this.validations = Checks.isNotNull(validations, "ValidationStatusService 不能为空");
        this.root = Checks.isNotNull(dataDir, "PilotDataDir 不能为空").file("work-products").toAbsolutePath().normalize();
    }

    public record Source(String url, boolean observedRead, String callId) {
    }

    /** 成果快照与实时验证结论；原文件再被改动时重新查询会转为 STALE。 */
    public record Product(String id, String sessionId, String runId, String title, String summary, String filename,
        String sourcePath, String mediaType, long bytes, String sha256, List<Source> sources, Instant createdAt,
        ValidationSnapshot verification, String kind) {
        public Product {
            Checks.isNotNull(verification, "成果验证结论不能为空");
            kind = normalizeKind(kind);
        }
    }

    public record Preview(String format, String text, boolean truncated, String notice) {
    }

    /** 调用方可能用连字符或下划线，统一后仍不认识的就按普通成果展示。 */
    public static String normalizeKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return ARTIFACT_GENERAL;
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT).replace('-', '_');
        return ARTIFACT_KINDS.contains(normalized) ? normalized : ARTIFACT_GENERAL;
    }

    /** 列表显示的是当前工作区的验证结果，下载的内容仍是发布时保存的那一份。 */
    public List<Product> list(String sessionId) {
        Session session = requireSession(sessionId);
        Path workspace = workspaceOf(session);
        return store.list(KIND).stream().map(row -> mapper.readValue(row.payload(), Product.class))
            .filter(item -> item.sessionId().equals(sessionId)).map(item -> decorate(item, workspace))
            .sorted(Comparator.comparing(Product::createdAt).reversed()).toList();
    }

    /** 核对成果确实属于当前对话，再查这个工作区的验证记录。 */
    public Product get(String sessionId, String id) {
        Session session = requireSession(sessionId);
        Checks.isTrue(id != null && ARTIFACT_ID_PATTERN.matcher(id).matches(), () -> new NoSuchElementException("成果不存在"));
        Product product = Checks.isNotNull(
            store.get(KIND, id).map(row -> mapper.readValue(row.payload(), Product.class)).orElse(null),
            () -> new NoSuchElementException("成果不存在"));
        Checks.isTrue(product.sessionId().equals(sessionId), () -> new NoSuchElementException("成果不属于当前对话"));
        return decorate(product, workspaceOf(session));
    }

    /** 会话删除时一并移除快照，不碰工作区中的原始成果文件。 */
    public synchronized void deleteBySession(String sessionId) {
        for (AutomationStore.Document row : store.list(KIND)) {
            Product product = mapper.readValue(row.payload(), Product.class);
            if (!product.sessionId().equals(sessionId)) {
                continue;
            }
            try {
                Files.deleteIfExists(snapshot(product.id()));
            } catch (IOException e) {
                throw new UncheckedIOException("无法清理成果快照", e);
            }
            store.delete(KIND, row.id(), row.version());
        }
    }

    public synchronized Product publish(String sessionId, String runId, String path, String title, String summary,
        List<String> urls) {
        return publish(sessionId, runId, path, title, summary, urls, ARTIFACT_GENERAL);
    }

    /** 发布时保存文件副本和引用来源，之后原文件改名或被删除也能下载。 */
    public synchronized Product publish(String sessionId, String runId, String path, String title, String summary,
        List<String> urls, String kind) {
        Session session = requireSession(sessionId);
        String label = required(title, "成果标题", MAX_TITLE_CHARS);
        String description = Copies.trimmed(summary);
        Checks.isTrue(description.length() <= MAX_SUMMARY_CHARS, "成果说明最多 " + MAX_SUMMARY_CHARS + " 字符");
        String artifactKind = normalizeKind(kind);

        // 先把提交的路径限定在本次对话的工作区里，再检查文件名和格式。
        PathValidator paths = new PathValidator(workspaces.resolve(session.workspace()));
        Path source = paths.resolve(path);
        String filename = source.getFileName().toString();
        Checks.isTrue(filename.chars().noneMatch(Character::isISOControl), "文件名包含控制字符");
        String mediaType = Checks.isNotNull(WorkProductPreviewer.mediaTypeFor(filename),
            "支持 HTML、SVG、PNG、JPG、WebP、Markdown、TXT、CSV、JSON、PDF、DOCX、XLSX、PPTX 成果");

        try {
            byte[] bytes = readBounded(source);
            List<Source> sources = urls == null || urls.isEmpty() ? List.of()
                : WorkProductSources.resolve(conversations.load(sessionId), urls);
            String hash = Sha256.hex(bytes);
            String relative = paths.display(source);
            String normalizedRunId = Copies.text(runId);
            // 同一轮重复发布时沿用原编号。即使文件没变，改了标题、说明或引用来源也算一次新发布。
            String identity = mapper.writeValueAsString(List.of(sessionId, normalizedRunId, relative, label,
                description, hash, artifactKind, sources.stream().map(Source::url).toList()));
            String id = "art_" + Sha256.hex(identity).substring(0, 32);
            if (store.get(KIND, id).isPresent()) {
                Product existing = get(sessionId, id);
                // 登记记录还在，磁盘上的副本却可能已丢失，返回前要试读核对。
                content(existing);
                return existing;
            }
            ValidationSnapshot verification = validations.snapshot(sessionId, paths.root(), relative);
            Product product = new Product(id, sessionId, normalizedRunId, label, description, filename, relative,
                mediaType, bytes.length, hash, sources, Instant.now(), verification, artifactKind);
            return storeSnapshot(sessionId, id, bytes, hash, product);
        } catch (IOException e) {
            throw new UncheckedIOException("保存成果失败，未登记为已交付", e);
        }
    }

    /** 直接发布结构化内联 Markdown 产物（实施计划、走查文档等），不在用户工作区生成未跟踪文件。 */
    public synchronized Product publishInline(String sessionId, String runId, String rawFilename, String title,
        String summary, String kind, String rawContent) {
        Session session = requireSession(sessionId);
        String label = required(title, "成果标题", MAX_TITLE_CHARS);
        String description = Copies.trimmed(summary);
        Checks.isTrue(description.length() <= MAX_SUMMARY_CHARS, "成果说明最多 " + MAX_SUMMARY_CHARS + " 字符");
        String artifactKind = normalizeKind(kind);

        String body = Checks.isNotBlank(rawContent, "成果正文不能为空");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        Checks.isTrue(bytes.length > 0 && bytes.length <= MAX_BYTES, "成果不能为空且不能超过 8 MiB");
        String filename = WorkProductPreviewer.sanitizeInlineFilename(rawFilename, artifactKind);
        String mediaType = WorkProductPreviewer.mediaTypeOrDefault(filename, "text/markdown");

        try {
            String hash = Sha256.hex(bytes);
            String normalizedRunId = Copies.text(runId);
            // 正文没有工作区路径，给文件名加上前缀，避免和实际文件混用编号。
            String identity = mapper.writeValueAsString(
                List.of(sessionId, normalizedRunId, "inline:" + filename, label, description, hash, artifactKind));
            String id = "art_" + Sha256.hex(identity).substring(0, 32);
            if (store.get(KIND, id).isPresent()) {
                Product existing = get(sessionId, id);
                content(existing);
                return existing;
            }
            // 没有对应的源文件，只查这次对话的验证情况。
            ValidationSnapshot verification = validations.snapshot(sessionId, workspaceOf(session), null);
            Product product = new Product(id, sessionId, normalizedRunId, label, description, filename, "", mediaType,
                bytes.length, hash, List.of(), Instant.now(), verification, artifactKind);
            return storeSnapshot(sessionId, id, bytes, hash, product);
        } catch (IOException e) {
            throw new UncheckedIOException("保存内联结构化成果失败", e);
        }
    }

    /** 预览和下载都从发布时的副本读取，内容对不上时不能拿工作区里的现稿替代。 */
    public byte[] content(Product product) {
        try {
            Path file = snapshot(product.id());
            Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), () -> new IOException("快照不是可读的普通文件"));
            byte[] bytes = readBounded(file);
            Checks.isTrue(product.sha256().equals(Sha256.hex(bytes)),
                () -> new IllegalStateException("成果快照已变化，不能下载未经核对的内容"));
            return bytes;
        } catch (IOException e) {
            throw new UncheckedIOException("成果快照缺失或无法读取，请重新生成", e);
        }
    }

    public Preview preview(Product product) {
        return WorkProductPreviewer.render(product, content(product));
    }

    static boolean isSafeInlineImage(String mediaType) {
        return WorkProductPreviewer.isSafeInlineImage(mediaType);
    }

    static String rawMediaType(Product product) {
        return WorkProductPreviewer.rawMediaType(product);
    }

    static String sourceUrl(String raw) {
        return WorkProductSources.normalizeUrl(raw);
    }

    static String required(String value, String label, int max) {
        Checks.isTrue(value != null && !value.isBlank() && value.strip().length() <= max,
            label + "不能为空且不能超过 " + max + " 字符");
        return value.strip();
    }

    // 读取时重算实时验证结论，防止文件改动后界面仍显示过期的已验证徽章
    private Product decorate(Product product, Path workspace) {
        String target = product.sourcePath() == null || product.sourcePath().isBlank() ? null : product.sourcePath();
        ValidationSnapshot snapshot = validations.snapshot(product.sessionId(), workspace, target);
        return new Product(product.id(), product.sessionId(), product.runId(), product.title(), product.summary(),
            product.filename(), product.sourcePath(), product.mediaType(), product.bytes(), product.sha256(),
            product.sources(), product.createdAt(), snapshot, product.kind());
    }

    private Path workspaceOf(Session session) {
        String configured = session.workspace();
        Path base = configured == null || configured.isBlank() ? Path.of(System.getProperty("user.dir", "."))
            : Path.of(configured);
        return workspaces.resolve(base.toString());
    }

    /** 先保存副本，再登记成果，免得页面上出现刚发布就无法下载的文件。 */
    private Product storeSnapshot(String sessionId, String id, byte[] bytes, String hash, Product product)
        throws IOException {
        Files.createDirectories(root);
        Path target = snapshot(id);
        // 同一内容地址下的孤儿副本可能来自上次落库前崩溃，仅当哈希一致时复用
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            Checks.isTrue(hash.equals(Sha256.hex(readBounded(target))),
                () -> new IllegalStateException("成果快照发生冲突，未覆盖已有文件"));
        } else {
            Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        }
        if (!store.put(KIND, id, 0, mapper.writeValueAsString(product))) {
            return get(sessionId, id);
        }
        return product;
    }

    /** 文件可能在检查大小后继续增长，读取时也要限制字节数。 */
    private byte[] readBounded(Path file) throws IOException {
        Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= MAX_BYTES,
            "成果必须是普通文件且不超过 8 MiB");
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            Checks.isTrue(bytes.length > 0 && bytes.length <= MAX_BYTES, "成果不能为空且不能超过 8 MiB");
            return bytes;
        }
    }

    /** 只按成果编号定位副本，存放目录和文件本身都不能是链接。 */
    private Path snapshot(String id) {
        Path path = root.resolve(id + ".bin");
        Checks.isTrue(ARTIFACT_ID_PATTERN.matcher(id).matches() && !Files.isSymbolicLink(root)
            && !Files.isSymbolicLink(path), () -> new IllegalStateException("成果存储路径无效"));
        return path;
    }

    private Session requireSession(String id) {
        return Checks.isNotNull(sessions.find(id).orElse(null), () -> new NoSuchElementException("对话不存在"));
    }
}
