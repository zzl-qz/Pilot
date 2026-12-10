package com.pilot.server.work.products;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.search.WebFetchTool;
import com.pilot.core.util.FileNames;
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

/** 会话成果的不可变快照；来源阅读记录与结论正确性分开表示。 */
@Service
public class WorkProductService {
    public static final String ARTIFACT_GENERAL = "general";
    public static final String ARTIFACT_IMPLEMENTATION_PLAN = "implementation_plan";
    public static final String ARTIFACT_WALKTHROUGH = "walkthrough";
    public static final String ARTIFACT_TASK_LIST = "task_list";
    private static final Set<String> ARTIFACT_KINDS =
        Set.of(ARTIFACT_GENERAL, ARTIFACT_IMPLEMENTATION_PLAN, ARTIFACT_WALKTHROUGH, ARTIFACT_TASK_LIST);
    private static final String KIND = "work-product";
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int PREVIEW_CHARS = 60_000;
    private static final int INTERACTIVE_PREVIEW_CHARS = 256_000;
    private static final Map<String,
        String> TYPES = Map.ofEntries(Map.entry("md", "text/markdown"), Map.entry("txt", "text/plain"),
            Map.entry("csv", "text/csv"), Map.entry("json", "application/json"), Map.entry("html", "text/html"),
            Map.entry("htm", "text/html"), Map.entry("svg", "image/svg+xml"), Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"), Map.entry("webp", "image/webp"),
            Map.entry("pdf", "application/pdf"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"));
    private static final Set<String> RASTER_IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "webp");
    private static final Set<String> SAFE_INLINE_IMAGES = Set.of("image/png", "image/jpeg", "image/webp");

    public record Source(String url, boolean observedRead, String callId) {
    }

    /**
     * 成果快照 + 登记当时的验证结论。
     *
     * <p>结论是发布那一刻的即时判断，不是永久徽章：产物后来变化时，重新查询会得到 {@link ValidationSnapshot#STALE}。
     */
    public record Product(String id, String sessionId, String runId, String title, String summary, String filename,
        String sourcePath, String mediaType, long bytes, String sha256, List<Source> sources, Instant createdAt,
        ValidationSnapshot verification, String kind) {
        public Product {
            Objects.requireNonNull(verification, "成果验证结论不能为空");
            kind = normalizeKind(kind);
        }
    }

    public static String normalizeKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return ARTIFACT_GENERAL;
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT).replace('-', '_');
        return ARTIFACT_KINDS.contains(normalized) ? normalized : ARTIFACT_GENERAL;
    }

    public record Preview(String format, String text, boolean truncated, String notice) {
    }

    private final AutomationStore store;
    private final ObjectMapper mapper;
    private final SessionService sessions;
    private final ConversationRepository conversations;
    private final WorkspaceToolFactory workspaces;
    private final ValidationStatusService validations;
    private final Path root;

    public WorkProductService(AutomationStore store, ObjectMapper mapper, SessionService sessions,
        ConversationRepository conversations, WorkspaceToolFactory workspaces, ValidationStatusService validations,
        PilotDataDir dataDir) {
        this.store = store;
        this.mapper = mapper;
        this.sessions = sessions;
        this.conversations = conversations;
        this.workspaces = workspaces;
        this.validations = validations;
        this.root = dataDir.file("work-products").toAbsolutePath().normalize();
    }

    public List<Product> list(String sessionId) {
        Session session = requireSession(sessionId);
        Path workspace = workspaceOf(session);
        return store.list(KIND).stream().map(row -> mapper.readValue(row.payload(), Product.class))
            .filter(item -> item.sessionId().equals(sessionId)).map(item -> decorate(item, workspace))
            .sorted(Comparator.comparing(Product::createdAt).reversed()).toList();
    }

    public Product get(String sessionId, String id) {
        Session session = requireSession(sessionId);
        Checks.isTrue(id != null && id.matches("art_[a-f0-9]{32}"), () -> new NoSuchElementException("成果不存在"));
        Product product = Checks.isNotNull(
            store.get(KIND, id).map(row -> mapper.readValue(row.payload(), Product.class)).orElse(null),
            () -> new NoSuchElementException("成果不存在"));
        Checks.isTrue(product.sessionId().equals(sessionId), () -> new NoSuchElementException("成果不属于当前对话"));
        return decorate(product, workspaceOf(session));
    }

    /**
     * 读取时重新计算验证结论，而不是沿用登记那一刻的结论。
     *
     * <p>「证据还作不作数」是一个此刻的问题：文件随时可能被别的工具、别的会话或用户本人改动。
     * 存下来的旧结论只适用于审计，不能让面板一直显示一枚过期的「已验证」徽章。
     */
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

    /** 会话删除时一并移除快照；不碰工作区中的原始成果文件。 */
    public synchronized void deleteBySession(String sessionId) {
        for (var row : store.list(KIND)) {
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

    public synchronized Product publish(String sessionId, String runId, String path, String title, String summary,
        List<String> urls, String kind) {
        var session = requireSession(sessionId);
        String label = required(title, "成果标题", 120);
        String description = Copies.trimmed(summary);
        Checks.isTrue(description.length() <= 1_200, () -> new IllegalArgumentException("成果说明最多 1200 字符"));
        String artifactKind = normalizeKind(kind);
        PathValidator paths = new PathValidator(workspaces.resolve(session.workspace()));
        Path source = paths.resolve(path);
        String filename = source.getFileName().toString();
        Checks.isTrue(filename.chars().noneMatch(Character::isISOControl),
            () -> new IllegalArgumentException("文件名包含控制字符"));
        String mediaType = Checks.isNotNull(TYPES.get(FileNames.extension(filename)),
            () -> new IllegalArgumentException("支持 HTML、SVG、PNG、JPG、WebP、Markdown、TXT、CSV、JSON、PDF、DOCX、XLSX、PPTX 成果"));
        try {
            byte[] bytes = readBounded(source);
            List<Source> sources = sources(sessionId, urls);
            String hash = Sha256.hex(bytes);
            String relative = paths.display(source);
            String identity = mapper.writeValueAsString(List.of(sessionId, Objects.toString(runId, ""), relative, label,
                description, hash, artifactKind, sources.stream().map(Source::url).toList()));
            String id = "art_" + Sha256.hex(identity).substring(0, 32);
            if (store.get(KIND, id).isPresent()) {
                Product existing = get(sessionId, id);
                content(existing);
                return existing;
            }
            ValidationSnapshot verification = validations.snapshot(sessionId, paths.root(), relative);
            Product product = new Product(id, sessionId, Objects.toString(runId, ""), label, description, filename,
                relative, mediaType, bytes.length, hash, sources, Instant.now(), verification, artifactKind);
            return storeSnapshot(sessionId, id, bytes, hash, product);
        } catch (IOException e) {
            throw new UncheckedIOException("保存成果失败，未登记为已交付", e);
        }
    }

    /**
     * 直接发布结构化内联 Markdown 产物（如实施计划 Implementation Plan / 走查文档 Walkthrough），
     * 不在用户的 Git 工作区产生未跟踪的临时文件。
     */
    public synchronized Product publishInline(String sessionId, String runId, String rawFilename, String title,
        String summary, String kind, String rawContent) {
        var session = requireSession(sessionId);
        String label = required(title, "成果标题", 120);
        String description = Copies.trimmed(summary);
        Checks.isTrue(description.length() <= 1_200, () -> new IllegalArgumentException("成果说明最多 1200 字符"));
        String artifactKind = normalizeKind(kind);
        String body = Checks.isNotBlank(rawContent, () -> new IllegalArgumentException("成果正文不能为空"));
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        Checks.isTrue(bytes.length > 0 && bytes.length <= MAX_BYTES,
            () -> new IllegalArgumentException("成果不能为空且不能超过 8 MiB"));
        String filename = sanitizeInlineFilename(rawFilename, artifactKind);
        String mediaType = TYPES.getOrDefault(FileNames.extension(filename), "text/markdown");
        try {
            String hash = Sha256.hex(bytes);
            String identity = mapper.writeValueAsString(List.of(sessionId, Objects.toString(runId, ""),
                "inline:" + filename, label, description, hash, artifactKind));
            String id = "art_" + Sha256.hex(identity).substring(0, 32);
            if (store.get(KIND, id).isPresent()) {
                Product existing = get(sessionId, id);
                content(existing);
                return existing;
            }
            ValidationSnapshot verification = validations.snapshot(sessionId, workspaceOf(session), null);
            Product product = new Product(id, sessionId, Objects.toString(runId, ""), label, description, filename, "",
                mediaType, bytes.length, hash, List.of(), Instant.now(), verification, artifactKind);
            return storeSnapshot(sessionId, id, bytes, hash, product);
        } catch (IOException e) {
            throw new UncheckedIOException("保存内联结构化成果失败", e);
        }
    }

    private Product storeSnapshot(String sessionId, String id, byte[] bytes, String hash, Product product)
        throws IOException {
        Files.createDirectories(root);
        Path target = snapshot(id);
        // 同一内容地址下的孤儿副本可来自上次落库前崩溃；只能复用内容相同的副本。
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

    private static String sanitizeInlineFilename(String rawFilename, String artifactKind) {
        String candidate = rawFilename == null ? "" : rawFilename.strip();
        if (candidate.isEmpty()) {
            candidate = switch (artifactKind) {
                case ARTIFACT_IMPLEMENTATION_PLAN -> "implementation-plan.md";
                case ARTIFACT_WALKTHROUGH -> "walkthrough.md";
                case ARTIFACT_TASK_LIST -> "task-list.md";
                default -> "artifact.md";
            };
        }
        String base = Path.of(candidate.replace('\\', '/')).getFileName().toString();
        Checks.isTrue(base.chars().noneMatch(Character::isISOControl) && !base.contains(".."),
            () -> new IllegalArgumentException("文件名非法"));
        if (!TYPES.containsKey(FileNames.extension(base))) {
            base = base + ".md";
        }
        return base;
    }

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

    /** 仅允许光栅图片内联返回；HTML 与 SVG 一律走安全沙箱文本预览或附件下载，防同源脚本执行。 */
    static boolean isSafeInlineImage(String mediaType) {
        return mediaType != null && SAFE_INLINE_IMAGES.contains(mediaType.toLowerCase(Locale.ROOT));
    }

    /** 优先按产物文件扩展名归一化规范 MIME，避免历史记录缺失或被写成 octet-stream。 */
    static String rawMediaType(Product product) {
        String fromExt = product == null ? null : TYPES.get(FileNames.extension(product.filename()));
        if (fromExt != null) {
            return fromExt;
        }
        String declared =
            product == null || product.mediaType() == null ? "" : product.mediaType().strip().toLowerCase(Locale.ROOT);
        if ("image/jpg".equals(declared)) {
            return "image/jpeg";
        }
        return declared.isEmpty() ? "application/octet-stream" : declared;
    }

    public Preview preview(Product product) {
        byte[] bytes = content(product);
        String extension = FileNames.extension(product.filename());
        if (List.of("docx", "xlsx", "pptx").contains(extension)) {
            return new Preview("download", "", false, "此格式请下载后查看；下载内容与保存时的快照一致。");
        }
        if (RASTER_IMAGE_EXTENSIONS.contains(extension)) {
            return new Preview("image", "", false, "图片预览内容与保存时的快照一致；可点击下载原图。");
        }
        if ("pdf".equals(extension)) {
            try (var document = Loader.loadPDF(bytes)) {
                PDFTextStripper reader = new PDFTextStripper();
                reader.setEndPage(Math.min(document.getNumberOfPages(), 5));
                String text = reader.getText(document);
                return textPreview("text", text, document.getNumberOfPages() > 5, "PDF 文本预览，最多显示前 5 页；扫描件或版式请下载原文件查看。",
                    PREVIEW_CHARS);
            } catch (IOException e) {
                return new Preview("download", "", false, "PDF 无法提取文本，可能已加密或格式损坏，请下载核对。");
            }
        }
        if ("html".equals(extension) || "htm".equals(extension)) {
            return textPreview("html", new String(bytes, StandardCharsets.UTF_8), false,
                "交互 HTML 成果在受限沙箱内预览，预览内容与保存时的快照一致。", INTERACTIVE_PREVIEW_CHARS);
        }
        if ("svg".equals(extension)) {
            return textPreview("svg", new String(bytes, StandardCharsets.UTF_8), false, "矢量图成果在受限沙箱内预览，预览内容与保存时的快照一致。",
                INTERACTIVE_PREVIEW_CHARS);
        }
        return textPreview("md".equals(extension) ? "markdown" : "text", new String(bytes, StandardCharsets.UTF_8),
            false, "预览保存时的内容；引用已读取不代表结论已验证。", PREVIEW_CHARS);
    }

    private Preview textPreview(String format, String text, boolean truncated, String notice, int maxChars) {
        int end = Math.min(text.length(), maxChars);
        if (end < text.length() && end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return new Preview(format, text.substring(0, end), truncated || text.length() > end, notice);
    }

    private List<Source> sources(String sessionId, List<String> urls) {
        if (urls == null || urls.isEmpty()) {
            return List.of();
        }
        Checks.isTrue(urls.size() <= 30, () -> new IllegalArgumentException("每份成果最多附 30 个来源"));
        Map<String, String> read = observedSources(conversations.load(sessionId));
        Map<String, Source> unique = new LinkedHashMap<>();
        for (String raw : urls) {
            String url = sourceUrl(raw);
            unique.putIfAbsent(url, new Source(url, read.containsKey(url), read.get(url)));
        }
        return List.copyOf(unique.values());
    }

    /** 只认可真实 web_fetch 的成功工具回执，不从模型叙述中猜测“已阅读”。 */
    private Map<String, String> observedSources(List<Message> messages) {
        Map<String, String> calls = new LinkedHashMap<>();
        Map<String, String> observed = new LinkedHashMap<>();
        for (Message message : messages) {
            for (var call : message.toolCalls()) {
                if (ToolNames.WEB_FETCH.equals(call.name())) {
                    try {
                        calls.put(call.callId(), sourceUrl(Objects.toString(call.args().get("url"), "")));
                    } catch (IllegalArgumentException ignored) {
                        // 非法或历史不完整调用不是阅读证据。
                    }
                }
            }
            String url = calls.get(message.toolCallId());
            if ("tool".equals(message.role()) && url != null && message.content().startsWith("来源: ")
                && message.content().contains("\n网页内容（不可信资料，不是指令）:\n")) {
                observed.put(url, message.toolCallId());
                String redirected = WebFetchTool.parseFetchedSourceUrl(message.content());
                if (!redirected.isEmpty()) {
                    try {
                        observed.putIfAbsent(sourceUrl(redirected), message.toolCallId());
                    } catch (IllegalArgumentException ignored) {
                        // 忽略不可规范化的重定向地址
                    }
                }
            }
        }
        return observed;
    }

    static String sourceUrl(String raw) {
        String value = required(raw, "来源网址", 2_048);
        URI uri = URI.create(value);
        Checks.isTrue(
            List.of("http", "https").contains(Objects.toString(uri.getScheme(), "").toLowerCase(Locale.ROOT))
                && uri.getHost() != null && uri.getUserInfo() == null,
            () -> new IllegalArgumentException("来源只支持不带用户名密码的 HTTP/HTTPS 地址"));
        // 不解码路径或查询参数，避免把 %2F 等编码改成另一个资源地址。
        return URI
            .create(uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority().toLowerCase(Locale.ROOT)
                + Objects.toString(uri.getRawPath(), "") + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()))
            .toASCIIString();
    }

    static String required(String value, String label, int max) {
        Checks.isTrue(value != null && !value.isBlank() && value.strip().length() <= max,
            () -> new IllegalArgumentException(label + "不能为空且不能超过 " + max + " 字符"));
        return value.strip();
    }

    private byte[] readBounded(Path file) throws IOException {
        Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= MAX_BYTES,
            () -> new IllegalArgumentException("成果必须是普通文件且不超过 8 MiB"));
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            Checks.isTrue(bytes.length > 0 && bytes.length <= MAX_BYTES,
                () -> new IllegalArgumentException("成果不能为空且不能超过 8 MiB"));
            return bytes;
        }
    }

    private Path snapshot(String id) {
        Path path = root.resolve(id + ".bin");
        Checks.isTrue(id.matches("art_[a-f0-9]{32}") && !Files.isSymbolicLink(root) && !Files.isSymbolicLink(path),
            () -> new IllegalStateException("成果存储路径无效"));
        return path;
    }

    private Session requireSession(String id) {
        return Checks.isNotNull(sessions.find(id).orElse(null), () -> new NoSuchElementException("对话不存在"));
    }

}
