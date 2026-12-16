package com.pilot.server.attachment;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.message.Attachment;
import com.pilot.core.tool.file.DocumentIntake;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.ImageFiles;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.StorageHealthService;

import lombok.extern.slf4j.Slf4j;

/**
 * 把用户随消息粘贴的文件变成模型能看懂的上下文。
 *
 * <p>不按类型拒绝任何文件，按内容分三条路：
 * <ul>
 *   <li>能当文本读的（代码 / 配置 / 日志 / 未知但可解码 UTF-8）直接内联进正文，任何模型都能看；</li>
 *   <li>常见图片落盘后以 {@link Attachment} 挂到消息上，由模型客户端编码成 data URL；</li>
 *   <li>其余二进制（PDF / Office / 压缩包…）落盘，正文里给路径，让模型需要时用工具读取。</li>
 * </ul>
 *
 * <p>落盘位置默认 {@code ~/.pilot/attachments/{sessionId}/}，避免把 base64 塞进对话记忆。
 */
@Component
@Slf4j
public class AttachmentService {

    private static final Set<String> IMAGE_TYPES = Set.of("image/png", "image/jpeg", "image/webp", "image/gif");
    private static final Set<String> TEXT_TYPES =
        Set.of("application/json", "application/xml", "application/yaml", "application/x-yaml",
            "application/javascript", "application/typescript", "application/sql", "application/x-sh");
    private static final Set<String> CODE_SUFFIXES = Set.of(".java", ".kt", ".kts", ".md", ".txt", ".json", ".xml",
        ".yml", ".yaml", ".properties", ".gradle", ".sql", ".js", ".mjs", ".ts", ".tsx", ".jsx", ".css", ".html",
        ".vue", ".svelte", ".py", ".go", ".rs", ".c", ".h", ".cpp", ".hpp", ".cs", ".rb", ".php", ".sh", ".bat", ".ps1",
        ".toml", ".ini", ".cfg", ".conf", ".log", ".diff", ".patch", ".pom");

    private final AttachmentLimits limits;
    private final Path root;
    private final StorageHealthService storageHealth;

    @Autowired
    public AttachmentService(@Value("${pilot.attachments.dir:}") String configured, PilotDataDir dataDir,
        AttachmentLimits limits, StorageHealthService storageHealth) {
        this(configured == null || configured.isBlank() ? dataDir.file("attachments") : Path.of(configured), limits,
            storageHealth);
    }

    public AttachmentService(String configured, PilotDataDir dataDir, AttachmentLimits limits) {
        this(configured, dataDir, limits, new StorageHealthService());
    }

    AttachmentService(Path root) {
        this(root, AttachmentLimits.defaults(), new StorageHealthService());
    }

    AttachmentService(Path root, AttachmentLimits limits) {
        this(root, limits, new StorageHealthService());
    }

    private AttachmentService(Path root, AttachmentLimits limits, StorageHealthService storageHealth) {
        this.root = root.toAbsolutePath().normalize();
        this.limits = limits;
        this.storageHealth = storageHealth;
    }

    private record PendingAttachment(String displayName, String storedName, String mime, byte[] bytes,
        boolean inlineText) {
    }

    /** 客户端提交的原始附件：文件名、MIME 与 base64 内容（可带 data URL 前缀）。 */
    public record Inbound(String name, String mimeType, String dataBase64) {
    }

    /** 处理好之后的结果：内联了文本的正文 + 需要模型侧编码的附件。 */
    public record Prepared(String content, List<Attachment> attachments, List<Integer> imagePositions) {
        public Prepared(String content, List<Attachment> attachments) {
            this(content, attachments, List.of());
        }
    }

    public Prepared prepare(String sessionId, String content, List<Inbound> inbound, List<Integer> positions,
        boolean mobile) {
        return mobile ? new AttachmentService(root, limits.mobile()).prepare(sessionId, content, inbound, positions)
            : prepare(sessionId, content, inbound, positions);
    }

    public Prepared prepare(String sessionId, String content, List<Inbound> inbound) {
        return prepare(sessionId, content, inbound, List.of());
    }

    public Prepared prepare(String sessionId, String content, List<Inbound> inbound, List<Integer> positions) {
        String body = Copies.text(content);
        if (inbound == null || inbound.isEmpty()) {
            Checks.isTrue(!body.isBlank(), () -> new IllegalArgumentException("消息正文和附件不能同时为空"));
            return new Prepared(body, List.of(), List.of());
        }
        Checks.isTrue(inbound.size() <= limits.maxFiles(),
            () -> new IllegalArgumentException("一次最多附加 " + limits.maxFiles() + " 个文件"));
        List<Integer> imagePositions = Copies.list(positions);
        long imageCount = inbound.stream()
            .filter(item -> item != null && IMAGE_TYPES.contains(resolveMime(item.mimeType(), item.name()))).count();
        Checks.isTrue(imagePositions.isEmpty() || imagePositions.size() == imageCount,
            () -> new IllegalArgumentException("图片位置数量必须与图片附件数量一致"));

        StringBuilder text = new StringBuilder(body);
        ArrayList<Attachment> attachments = new ArrayList<Attachment>();
        ArrayList<PendingAttachment> pending = new ArrayList<PendingAttachment>();
        List<EncodedAttachment> encoded = preflight(inbound);
        for (EncodedAttachment encodedItem : encoded) {
            Inbound item = encodedItem.item();
            byte[] bytes = Base64.getDecoder().decode(encodedItem.raw());
            String mime = resolveMime(item.mimeType(), item.name());
            String storedName = item.name();
            if (IMAGE_TYPES.contains(mime)) {
                ImageFiles.Normalization norm = ImageFiles.normalize(bytes, ImageFiles.DEFAULT_MAX_DIMENSION,
                    ImageFiles.DEFAULT_TARGET_BYTES, limits.maxFileBytes());
                if (!norm.ok()) {
                    throw new IllegalArgumentException(
                        "附件「" + item.name() + "」图片数据已损坏、不完整或并非有效图片（" + norm.reason() + "），无法添加");
                }
                bytes = norm.bytes();
                mime = norm.mimeType();
                storedName = ImageFiles.replaceExtension(item.name(), norm.extension());
            }
            pending.add(
                new PendingAttachment(item.name(), storedName, mime, bytes, isInlineText(bytes, mime, item.name())));
        }
        Checks.isTrue(!text.toString().isBlank() || !pending.isEmpty(),
            () -> new IllegalArgumentException("消息正文和附件不能同时为空"));
        ArrayList<Path> savedPaths = new ArrayList<Path>();
        try {
            for (PendingAttachment item : pending) {
                Attachment saved = save(sessionId, item.displayName(), item.storedName(), item.mime(), item.bytes());
                savedPaths.add(Path.of(saved.path()));
                if (IMAGE_TYPES.contains(item.mime())) {
                    attachments.add(saved);
                } else if (item.inlineText()) {
                    text.append("\n\n").append(inline(item.displayName(), item.mime(), item.bytes(), saved.path()));
                    text.append("\n\n[附件 ").append(item.displayName()).append(" (").append(item.mime())
                        .append(") 已保存到 ").append(saved.path()).append("，可用 read_attachment 读取]");
                } else if (!inlineDocument(text, attachments, imagePositions, item, saved)) {
                    text.append("\n\n[附件 ").append(item.displayName()).append(" (").append(item.mime())
                        .append(") 已保存到 ").append(saved.path()).append("，可用 read_attachment 读取]");
                }
            }
        } catch (RuntimeException e) {
            for (Path path : savedPaths) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException cleanupError) {
                    e.addSuppressed(cleanupError);
                }
            }
            throw e;
        }
        if (text.toString().isBlank()) {
            text.append("请看随消息附上的文件：")
                .append(attachments.stream().map(Attachment::name).collect(Collectors.joining("、")));
        } else if (body.isBlank()) {
            String fileNames = pending.stream().map(PendingAttachment::displayName).collect(Collectors.joining("、"));
            text.insert(0, "请查看并处理随附文件：" + fileNames);
        }
        return new Prepared(text.toString(), List.copyOf(attachments), imagePositions);
    }

    private record EncodedAttachment(Inbound item, String raw) {
    }

    /** 整批预检通过后才分配解码字节；在单次扫描内校验编码长度、单文件字节上限与请求总字节上限，避免先分配超大内存再拒绝。 */
    private List<EncodedAttachment> preflight(List<Inbound> inbound) {
        List<EncodedAttachment> encoded = new ArrayList<>(inbound.size());
        long maxTotalEncoded = limits.maxTotalEncodedChars(inbound.size());
        long totalEncoded = 0;
        long totalBytes = 0;
        for (Inbound item : inbound) {
            Checks.isTrue(item != null && item.dataBase64() != null, () -> new IllegalArgumentException("附件缺少文件内容"));
            String raw = item.dataBase64();
            Checks.isTrue(raw.length() <= limits.maxEncodedFileChars(),
                () -> new IllegalArgumentException("附件「" + item.name() + "」超过单文件编码长度预算"));
            totalEncoded += raw.length();
            Checks.isTrue(totalEncoded <= maxTotalEncoded,
                () -> new IllegalArgumentException("附件总大小超过单条消息上限（" + humanBytes(limits.maxTotalBytes()) + "）"));

            int start = 0;
            int end = raw.length();
            while (start < end && Character.isWhitespace(raw.charAt(start))) {
                start++;
            }
            while (end > start && Character.isWhitespace(raw.charAt(end - 1))) {
                end--;
            }
            Checks.isTrue(start < end, () -> new IllegalArgumentException("附件「" + item.name() + "」内容为空"));
            if (raw.regionMatches(start, "data:", 0, 5)) {
                int comma = raw.indexOf(',', start);
                Checks.isTrue(comma >= 0 && comma < end && raw.substring(start, comma).endsWith(";base64"),
                    () -> new IllegalArgumentException("附件「" + item.name() + "」不是合法的 base64 data URL"));
                start = comma + 1;
            }

            Base64Scan scan = scanBase64Payload(raw, start, end, item.name());
            long estimatedBytes = scan.symbols() * 6L / 8L;
            Checks.isTrue(estimatedBytes > 0, () -> new IllegalArgumentException("附件「" + item.name() + "」是空文件，无法添加"));
            Checks.isTrue(estimatedBytes <= limits.maxFileBytes(), () -> new IllegalArgumentException(
                "附件「" + item.name() + "」超过单文件上限（" + humanBytes(limits.maxFileBytes()) + "）"));
            totalBytes += estimatedBytes;
            Checks.isTrue(totalBytes <= limits.maxTotalBytes(),
                () -> new IllegalArgumentException("附件总大小超过单条消息上限（" + humanBytes(limits.maxTotalBytes()) + "）"));

            String cleanPayload = extractCleanBase64(raw, start, end, scan);
            encoded.add(new EncodedAttachment(item, cleanPayload));
        }
        return encoded;
    }

    private record Base64Scan(int nonWhitespace, int symbols, boolean hasWhitespace) {
    }

    private static Base64Scan scanBase64Payload(String raw, int start, int end, String name) {
        int nonWhitespace = 0;
        int padding = 0;
        boolean hasWhitespace = false;
        for (int index = start; index < end; index++) {
            char ch = raw.charAt(index);
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
                hasWhitespace = true;
                continue;
            }
            if (ch == '=') {
                padding++;
                Checks.isTrue(padding <= 2, () -> new IllegalArgumentException("附件「" + name + "」不是合法的 base64"));
                nonWhitespace++;
                continue;
            }
            Checks.isTrue(padding == 0, () -> new IllegalArgumentException("附件「" + name + "」不是合法的 base64"));
            Checks.isTrue(
                ch >= 'A' && ch <= 'Z' || ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '+' || ch == '/',
                () -> new IllegalArgumentException("附件「" + name + "」不是合法的 base64"));
            nonWhitespace++;
        }
        int symbols = nonWhitespace - padding;
        Checks.isTrue(symbols % 4 != 1 && (padding == 0 || nonWhitespace % 4 == 0),
            () -> new IllegalArgumentException("附件「" + name + "」不是合法的 base64"));
        return new Base64Scan(nonWhitespace, symbols, hasWhitespace);
    }

    private static String extractCleanBase64(String raw, int start, int end, Base64Scan scan) {
        if (!scan.hasWhitespace()) {
            return start == 0 && end == raw.length() ? raw : raw.substring(start, end);
        }
        StringBuilder compact = new StringBuilder(scan.nonWhitespace());
        for (int index = start; index < end; index++) {
            char ch = raw.charAt(index);
            if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n') {
                compact.append(ch);
            }
        }
        return compact.toString();
    }

    public record DisplayAttachment(String name, String mimeType, String url) {
    }

    public List<DisplayAttachment> displayAttachments(String sessionId, List<Attachment> attachments) {
        if (attachments == null) {
            return List.of();
        }
        return attachments.stream().filter(Attachment::image)
            .map(item -> new DisplayAttachment(item.name(), item.mimeType(),
                "/api/sessions/" + storageDirectory(sessionId) + "/attachments/" + storedFilename(item.path())))
            .toList();
    }

    public Path resolveAttachment(String sessionId, String fileName) {
        Checks.isTrue(sessionId != null && fileName != null && fileName.matches("[a-fA-F0-9-]{36}-.+"),
            () -> new IllegalArgumentException("invalid attachment reference"));
        Path sessionDir = root.resolve(safeName(sessionId, 80)).normalize();
        Path file = sessionDir.resolve(fileName).normalize();
        Checks.isTrue(
            file.getParent().equals(sessionDir) && Files.isDirectory(sessionDir, LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS),
            () -> new IllegalArgumentException("attachment not found"));
        return file;
    }

    /** 会话的附件目录；可能尚不存在（该会话还没有上传过附件）。 */
    public Path sessionDir(String sessionId) {
        return root.resolve(storageDirectory(sessionId));
    }

    public static String storageDirectory(String sessionId) {
        return safeName(sessionId, 80);
    }

    public static String storedFilename(String path) {
        return path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
    }

    public Path root() {
        return root;
    }

    /** 附件清理结果：删除的文件数与目录数。 */
    public record PurgeStats(int files, int dirs) {
    }

    /** 删除会话的整个附件目录；清理失败只记日志，不阻断会话删除。 */
    public void deleteBySession(String sessionId) {
        deleteTree(sessionDir(sessionId));
    }

    /**
     * 按保留策略清理附件：只删除不再属于在册会话的孤儿目录。
     * 在册会话的历史消息可能仍引用旧附件，因此不能仅凭修改时间删除。
     */
    public PurgeStats purge(Collection<String> liveSessionIds) {
        return purge(Instant.MAX, liveSessionIds);
    }

    public PurgeStats purge(Instant cutoff, Collection<String> liveSessionIds) {
        Set<String> live = liveSessionIds == null ? Set.of()
            : liveSessionIds.stream().map(id -> safeName(id, 80)).collect(Collectors.toSet());
        if (!Files.isDirectory(root)) {
            return new PurgeStats(0, 0);
        }
        int files = 0;
        int dirs = 0;
        try (Stream<Path> entries = Files.list(root)) {
            for (Path sessionDir : entries.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                .toList()) {
                String dirName = sessionDir.getFileName().toString();
                if (!live.contains(dirName) && Files.getLastModifiedTime(sessionDir).toInstant().isBefore(cutoff)) {
                    FileTrees.Deletion removed = deleteTree(sessionDir);
                    files += removed.files();
                    dirs += removed.directories();
                }
            }
        } catch (IOException e) {
            log.warn("遍历附件目录失败: {}", root, e);
            storageHealth.markDegraded("attachment-purge", e.getMessage());
        }
        return new PurgeStats(files, dirs);
    }

    private static FileTrees.Deletion deleteTree(Path dir) {
        if (!Files.isDirectory(dir)) {
            return new FileTrees.Deletion(0, 0);
        }
        return FileTrees.deleteBestEffort(dir, (path, error) -> log.warn("清理附件 {} 失败", path, error));
    }

    private Attachment save(String sessionId, String displayName, String storedName, String mime, byte[] bytes) {
        try {
            Path dir = root.resolve(safeName(sessionId, 80));
            Files.createDirectories(dir);
            Path target = dir.resolve(UUID.randomUUID() + "-" + safeName(storedName, 60));
            Files.write(target, bytes);
            return new Attachment(displayName, mime, target.toAbsolutePath().toString());
        } catch (IOException e) {
            throw new IllegalStateException("保存附件失败：" + displayName, e);
        }
    }

    /**
     * PDF / Office 在这一轮就把抽出的正文放进消息。扫描件没有文字层时，附上前几页图片。
     *
     * @return 已写入正文时为 true；抽不到则让调用方保留路径提示
     */
    private boolean inlineDocument(StringBuilder text, List<Attachment> attachments, List<Integer> imagePositions,
        PendingAttachment item, Attachment saved) {
        DocumentIntake.Extract extract = DocumentIntake.read(Path.of(saved.path()));
        if (extract == null || extract.text() == null || extract.text().isBlank()
            || extract.text().startsWith("ERROR:")) {
            return false;
        }
        text.append("\n\n").append(clip(item.displayName(), item.mime(), extract.text(), saved.path()));
        text.append("\n\n[附件 ").append(item.displayName()).append(" (").append(item.mime()).append(") 已保存到 ")
            .append(saved.path()).append("，可用 read_attachment 读取]");
        if (imagePositions.isEmpty()) {
            attachments.addAll(extract.images());
        }
        return true;
    }

    private String clip(String name, String mime, String text, String savedPath) {
        int inlineMaxChars = limits.inlineMaxChars();
        if (text.length() <= inlineMaxChars) {
            return "[附件 " + name + " (" + mime + ")]\n" + text + "\n[附件结束 " + name + "]";
        }
        int headChars = Math.max(1, (int)(inlineMaxChars * 0.7));
        int tailChars = Math.max(1, inlineMaxChars - headChars);
        return "[附件 " + name + " (" + mime + ")]\n" + text.substring(0, headChars) + "\n…（正文过长：共 " + text.length()
            + " 字符，保留头尾、省略中段。原文件已保存到 " + savedPath + "，可用 read_attachment 读取全文，或用 read_file 只读查看）\n"
            + text.substring(text.length() - tailChars) + "\n[附件结束 " + name + "]";
    }

    /**
     * 文本附件的内联片段：不超过预算时完整内联；超过时保留头尾（约 70%/30%）、
     * 省略中段，并在省略标记里写明全文长度与原件路径，模型可随时用工具读取全文。
     */
    private String inline(String name, String mime, byte[] bytes, String savedPath) {
        return clip(name, mime, new String(bytes, StandardCharsets.UTF_8), savedPath);
    }

    private static String resolveMime(String mime, String name) {
        if (mime != null && !mime.isBlank() && !"application/octet-stream".equalsIgnoreCase(mime.strip())) {
            String declared = mime.strip().toLowerCase(Locale.ROOT);
            // 浏览器/系统可能给 image/jpg、image/pjpeg、image/x-png；统一到多模态支持的类型，
            // 否则同一张图在客户端算图片、在服务端算文件，图片位置数对不上。
            return switch (declared) {
                case "image/jpg", "image/pjpeg" -> "image/jpeg";
                case "image/x-png" -> "image/png";
                case "image/x-webp" -> "image/webp";
                default -> declared;
            };
        }
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".json")) {
            return "application/json";
        }
        if (lower.endsWith(".md")) {
            return "text/markdown";
        }
        return CODE_SUFFIXES.stream().anyMatch(lower::endsWith) ? "text/plain" : "application/octet-stream";
    }

    /**
     * 判断能否安全地当文本内联：先看声明的类型和扩展名，未知类型再按内容嗅探。
     * 嗅探失败（含 NUL、非法 UTF-8、控制字符过多）就当二进制处理。
     */
    private static boolean isInlineText(byte[] bytes, String mime, String name) {
        // 显式声明的图片一律按二进制走多模态；SVG 例外，它本身就是文本
        if ("image/svg+xml".equals(mime)) {
            return true;
        }
        if (mime.startsWith("image/")) {
            return false;
        }
        if (mime.startsWith("text/") || TEXT_TYPES.contains(mime)) {
            return true;
        }
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (CODE_SUFFIXES.stream().anyMatch(lower::endsWith)) {
            return true;
        }
        return looksLikeText(bytes);
    }

    private static boolean looksLikeText(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                return false;
            }
        }
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            long control = text.chars().filter(ch -> ch < 0x09 || (ch > 0x0D && ch < 0x20)).count();
            return control * 10 <= Math.max(1, text.length());
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    /**
     * 落盘文件名：保留中文等 Unicode 字母数字，只替换路径分隔符、控制字符和 Windows 保留字符。
     *
     * <p>文件名前面还有 UUID，目录也按会话隔离并在读取时用 normalize 校验，所以这里不需要把
     * 非 ASCII 一律打成下划线——那会让「材料.docx」在磁盘和工具结果里都变成「__.docx」。
     */
    private static String safeName(String value, int limit) {
        String sanitized = (value == null ? "file" : value).replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_")
            .replaceAll("^[.\\s]+|[.\\s]+$", "");
        if (sanitized.isBlank() || sanitized.matches("\\.+")) {
            sanitized = "file";
        }
        if (sanitized.codePointCount(0, sanitized.length()) <= limit) {
            return sanitized;
        }
        // 截断时保留扩展名：预览和 read_attachment 都按扩展名判断格式，丢了 .docx 就打不开了
        String extension = "";
        int dot = sanitized.lastIndexOf('.');
        if (dot > 0 && sanitized.length() - dot <= 12) {
            extension = sanitized.substring(dot);
        }
        int keep = Math.max(1, limit - extension.codePointCount(0, extension.length()));
        return sanitized.substring(0, sanitized.offsetByCodePoints(0, keep)) + extension;
    }

    /** 字节数的展示口径，与前端 formatBytes 一致：KB 保留一位、MB 一位小数。 */
    private static String humanBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return Math.round(bytes / 1024.0) + " KB";
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
