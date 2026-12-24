package com.pilot.server.attachment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.message.Attachment;
import com.pilot.core.tool.file.DocumentIntake;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.StorageHealthService;

import lombok.extern.slf4j.Slf4j;

/**
 * 附件入库与上下文装配服务：负责按内容分流（文本内联、图片多模态挂载、文档抽取或路径指引）、
 * 会话级落盘隔离、引用解析与孤儿目录清理；载荷预检与解码委托给 {@link AttachmentDecoder}。
 */
@Component
@Slf4j
public class AttachmentService {

    private static final int MAX_DIR_NAME_CHARS = 80; // 会话存储目录名最大码点数
    private static final int MAX_FILE_NAME_CHARS = 60; // 落盘文件名（UUID 后缀部分）最大码点数
    private static final Pattern STORED_FILENAME = Pattern.compile("[a-fA-F0-9-]{36}-.+"); // 落盘附件文件名格式
    private static final Pattern UNSAFE_NAME_CHARS = Pattern.compile("[\\\\/:*?\"<>|\\p{Cntrl}]"); // 路径与跨平台非法字符
    private static final Pattern EDGE_DOTS_OR_SPACE = Pattern.compile("^[.\\s]+|[.\\s]+$"); // 首尾点号与空白
    private static final Pattern DOTS_ONLY = Pattern.compile("\\.+"); // 纯点号名称

    private final AttachmentLimits limits; // 附件数量、大小与内联字符预算
    private final Path root; // 规范化后的附件存储根目录
    private final StorageHealthService storageHealth; // 存储退化状态记录器

    @Autowired
    public AttachmentService(@Value("${pilot.attachments.dir:}") String configured, PilotDataDir dataDir,
        AttachmentLimits limits, StorageHealthService storageHealth) {
        this(configured == null || configured.isBlank()
            ? Checks.isNotNull(dataDir, "dataDir 不能为空").file("attachments") : Path.of(configured), limits,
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
        this.root = Checks.isNotNull(root, "附件根目录不能为空").toAbsolutePath().normalize();
        this.limits = Checks.isNotNull(limits, "limits 不能为空");
        this.storageHealth = Checks.isNotNull(storageHealth, "storageHealth 不能为空");
    }

    /** 客户端提交的原始附件：文件名、MIME 与 base64 内容（可带 data URL 前缀） */
    public record Inbound(String name, String mimeType, String dataBase64) {
    }

    /** 处理好之后的结果：内联了文本的正文 + 需要模型侧编码的附件 */
    public record Prepared(String content, List<Attachment> attachments, List<Integer> imagePositions) {
        public Prepared(String content, List<Attachment> attachments) {
            this(content, attachments, List.of());
        }
    }

    /** 前端展示用图片附件视图 */
    public record DisplayAttachment(String name, String mimeType, String url) {
    }

    /** 附件清理结果：删除的文件数与目录数 */
    public record PurgeStats(int files, int dirs) {
    }

    public Prepared prepare(String sessionId, String content, List<Inbound> inbound, List<Integer> positions,
        boolean mobile) {
        return prepareWithLimits(sessionId, content, inbound, positions, mobile ? limits.mobile() : limits);
    }

    public Prepared prepare(String sessionId, String content, List<Inbound> inbound) {
        return prepare(sessionId, content, inbound, List.of());
    }

    public Prepared prepare(String sessionId, String content, List<Inbound> inbound, List<Integer> positions) {
        return prepareWithLimits(sessionId, content, inbound, positions, limits);
    }

    /** 把用户的正文和附件拼成一条消息，只发了文件也能开始对话。 */
    private Prepared prepareWithLimits(String sessionId, String content, List<Inbound> inbound,
        List<Integer> positions, AttachmentLimits activeLimits) {
        String body = Copies.text(content);
        if (inbound == null || inbound.isEmpty()) {
            Checks.isTrue(!body.isBlank(), "消息正文和附件不能同时为空");
            return new Prepared(body, List.of(), List.of());
        }
        Checks.isTrue(inbound.size() <= activeLimits.maxFiles(),
            () -> new IllegalArgumentException("一次最多附加 " + activeLimits.maxFiles() + " 个文件"));
        List<Integer> imagePositions = Copies.list(positions);
        long imageCount = AttachmentDecoder.countImages(inbound);
        Checks.isTrue(imagePositions.isEmpty() || imagePositions.size() == imageCount, "图片位置数量必须与图片附件数量一致");

        // 整批附件都能解码后再开始写文件，免得最后一份损坏还得清理前面的。
        List<AttachmentDecoder.PendingAttachment> pending = AttachmentDecoder.decodeBatch(inbound, activeLimits);
        StringBuilder text = new StringBuilder(body);
        Checks.isTrue(!text.toString().isBlank() || !pending.isEmpty(), "消息正文和附件不能同时为空");

        List<Attachment> attachments = new ArrayList<>();
        List<Path> savedPaths = new ArrayList<>();
        try {
            for (AttachmentDecoder.PendingAttachment item : pending) {
                Attachment saved =
                    save(sessionId, item.getDisplayName(), item.getStoredName(), item.getMime(), item.getBytes());
                // 先记下保存位置，后面拼消息失败时连刚写好的这份也要清理。
                savedPaths.add(Path.of(saved.path()));
                appendSavedAttachment(item, saved, text, attachments, imagePositions, activeLimits);
            }
        } catch (RuntimeException e) {
            cleanupSavedFiles(savedPaths, e);
            throw e;
        }

        // 无用户输入文本时补全引导语，避免仅发附件时正文为空
        if (text.toString().isBlank()) {
            text.append("请看随消息附上的文件：")
                .append(attachments.stream().map(Attachment::name).collect(Collectors.joining("、")));
        } else if (body.isBlank()) {
            String fileNames = pending.stream().map(AttachmentDecoder.PendingAttachment::getDisplayName)
                .collect(Collectors.joining("、"));
            text.insert(0, "请查看并处理随附文件：" + fileNames);
        }
        return new Prepared(text.toString(), List.copyOf(attachments), imagePositions);
    }

    /** 界面取图走会话下的下载地址，不把磁盘路径当成图片网址。 */
    public List<DisplayAttachment> displayAttachments(String sessionId, List<Attachment> attachments) {
        if (attachments == null) {
            return List.of();
        }
        return attachments.stream().filter(Attachment::image)
            .map(item -> new DisplayAttachment(item.name(), item.mimeType(),
                "/api/sessions/" + storageDirectory(sessionId) + "/attachments/" + storedFilename(item.path())))
            .toList();
    }

    /** 只在指定会话目录里找普通文件，目录和文件都不跟随软链接。 */
    public Path resolveAttachment(String sessionId, String fileName) {
        Checks.isTrue(sessionId != null && fileName != null && STORED_FILENAME.matcher(fileName).matches(),
            "invalid attachment reference");
        Path sessionDir = root.resolve(safeName(sessionId, MAX_DIR_NAME_CHARS)).normalize();
        Path file = sessionDir.resolve(fileName).normalize();
        Checks.isTrue(
            file.getParent().equals(sessionDir) && Files.isDirectory(sessionDir, LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS),
            "attachment not found");
        return file;
    }

    /** 会话的附件目录；可能尚不存在（该会话还没有上传过附件） */
    public Path sessionDir(String sessionId) {
        return root.resolve(storageDirectory(sessionId));
    }

    public static String storageDirectory(String sessionId) {
        return safeName(sessionId, MAX_DIR_NAME_CHARS);
    }

    public static String storedFilename(String path) {
        return path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
    }

    public Path root() {
        return root;
    }

    /** 删除会话的整个附件目录；清理失败只记日志，不阻断会话删除 */
    public void deleteBySession(String sessionId) {
        deleteTree(sessionDir(sessionId));
    }

    /** 按保留策略清理附件：只删除不再属于在册会话的孤儿目录，避免误删在册会话历史消息引用的旧附件 */
    public PurgeStats purge(Collection<String> liveSessionIds) {
        return purge(Instant.MAX, liveSessionIds);
    }

    /** 按会话目录清理旧附件，还在使用的会话即使很久没写文件也保留。 */
    public PurgeStats purge(Instant cutoff, Collection<String> liveSessionIds) {
        // 先按保存时的规则把会话 ID 换成目录名，否则可能把活跃目录也删掉。
        Set<String> live = liveSessionIds == null ? Set.of()
            : liveSessionIds.stream().map(id -> safeName(id, MAX_DIR_NAME_CHARS)).collect(Collectors.toSet());
        if (!Files.isDirectory(root)) {
            return new PurgeStats(0, 0);
        }
        int[] totals = new int[2];
        try (Stream<Path> entries = Files.list(root)) {
            // 只看直属目录，别沿着软链接清到别处。
            List<Path> sessionDirs =
                entries.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)).toList();
            purgeExpiredSessionDirs(sessionDirs, cutoff, live, totals);
        } catch (IOException e) {
            log.warn("遍历附件目录失败: {}", root, e);
            storageHealth.markDegraded("attachment-purge", e.getMessage());
        }
        return new PurgeStats(totals[0], totals[1]);
    }

    /** 同样是存好的附件，图片单独传，文本直接拼到消息里。 */
    private void appendSavedAttachment(AttachmentDecoder.PendingAttachment item, Attachment saved, StringBuilder text,
        List<Attachment> attachments, List<Integer> imagePositions, AttachmentLimits activeLimits) {
        if (AttachmentDecoder.isImageMime(item.getMime())) {
            attachments.add(saved);
            return;
        }
        // 即便正文里已经有了文本，也留下原文件地址，截断后还能接着读。
        if (item.isInlineText()) {
            text.append("\n\n").append(inline(item.getDisplayName(), item.getMime(), item.getBytes(), saved.path(),
                activeLimits.inlineMaxChars()));
            appendSavedNote(text, item, saved);
            return;
        }
        // 文档没法展开时，至少告诉模型去哪里取原件。
        if (!inlineDocument(text, attachments, imagePositions, item, saved, activeLimits.inlineMaxChars())) {
            appendSavedNote(text, item, saved);
        }
    }

    private static void purgeExpiredSessionDirs(List<Path> sessionDirs, Instant cutoff, Set<String> live, int[] totals)
        throws IOException {
        for (Path sessionDir : sessionDirs) {
            String dirName = sessionDir.getFileName().toString();
            if (live.contains(dirName) || !Files.getLastModifiedTime(sessionDir).toInstant().isBefore(cutoff)) continue;
            FileTrees.Deletion removed = deleteTree(sessionDir);
            totals[0] += removed.files();
            totals[1] += removed.directories();
        }
    }

    private static FileTrees.Deletion deleteTree(Path dir) {
        if (!Files.isDirectory(dir)) {
            return new FileTrees.Deletion(0, 0);
        }
        return FileTrees.deleteBestEffort(dir, (path, error) -> log.warn("清理附件 {} 失败", path, error));
    }

    /** 保存到一半失败，把已写的文件一起撤掉，清理错误附在原异常后面。 */
    private static void cleanupSavedFiles(List<Path> savedPaths, RuntimeException failure) {
        for (Path path : savedPaths) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException cleanupError) {
                failure.addSuppressed(cleanupError);
            }
        }
    }

    /** 磁盘名加随机前缀，同一会话多次发同名文件也能各自保留。 */
    private Attachment save(String sessionId, String displayName, String storedName, String mime, byte[] bytes) {
        try {
            Path dir = root.resolve(safeName(sessionId, MAX_DIR_NAME_CHARS));
            Files.createDirectories(dir);
            Path target = dir.resolve(UUID.randomUUID() + "-" + safeName(storedName, MAX_FILE_NAME_CHARS));
            Files.write(target, bytes);
            return new Attachment(displayName, mime, target.toAbsolutePath().toString());
        } catch (IOException e) {
            throw new IllegalStateException("保存附件失败：" + displayName, e);
        }
    }

    /** PDF / Office 在首轮直接抽取正文内联；扫描件无文字层时附上前几页图片，抽不到则回退为路径提示 */
    private boolean inlineDocument(StringBuilder text, List<Attachment> attachments, List<Integer> imagePositions,
        AttachmentDecoder.PendingAttachment item, Attachment saved, int inlineMaxChars) {
        DocumentIntake.Extract extract = DocumentIntake.read(Path.of(saved.path()));
        if (extract == null || extract.text() == null || extract.text().isBlank()
            || extract.text().startsWith("ERROR:")) {
            return false;
        }
        text.append("\n\n").append(clip(item.getDisplayName(), item.getMime(), extract.text(), saved.path(),
            inlineMaxChars));
        appendSavedNote(text, item, saved);
        if (imagePositions.isEmpty()) {
            attachments.addAll(extract.images());
        }
        return true;
    }

    private static void appendSavedNote(StringBuilder text, AttachmentDecoder.PendingAttachment item,
        Attachment saved) {
        text.append("\n\n[附件 ").append(item.getDisplayName()).append(" (").append(item.getMime())
            .append(") 已保存到 ").append(saved.path()).append("，可用 read_attachment 读取]");
    }

    /** 文本内联裁剪：未超预算完整内联，超长时保留约 70% 头部与 30% 尾部并附原件路径与读取指引 */
    private static String clip(String name, String mime, String text, String savedPath, int inlineMaxChars) {
        if (text.length() <= inlineMaxChars) {
            return "[附件 " + name + " (" + mime + ")]\n" + text + "\n[附件结束 " + name + "]";
        }
        int headChars = Math.max(1, (int)(inlineMaxChars * 0.7));
        int tailChars = Math.max(1, inlineMaxChars - headChars);
        return "[附件 " + name + " (" + mime + ")]\n" + text.substring(0, headChars) + "\n…（正文过长：共 " + text.length()
            + " 字符，保留头尾、省略中段。原文件已保存到 " + savedPath + "，可用 read_attachment 读取全文，或用 read_file 只读查看）\n"
            + text.substring(text.length() - tailChars) + "\n[附件结束 " + name + "]";
    }

    private static String inline(String name, String mime, byte[] bytes, String savedPath, int inlineMaxChars) {
        return clip(name, mime, new String(bytes, StandardCharsets.UTF_8), savedPath, inlineMaxChars);
    }

    /** 落盘文件名归一化：保留中文等 Unicode 字符，仅替换路径分隔符、控制字符与 Windows 保留字符，并在超长截断时保住扩展名 */
    private static String safeName(String value, int limit) {
        String sanitized = EDGE_DOTS_OR_SPACE
            .matcher(UNSAFE_NAME_CHARS.matcher(value == null ? "file" : value).replaceAll("_")).replaceAll("");
        if (sanitized.isBlank() || DOTS_ONLY.matcher(sanitized).matches()) {
            sanitized = "file";
        }
        if (sanitized.codePointCount(0, sanitized.length()) <= limit) {
            return sanitized;
        }
        // 截长文件名时给短后缀留位置，按完整字符截，别把表情拆成两半。
        String extension = "";
        int dot = sanitized.lastIndexOf('.');
        if (dot > 0 && sanitized.length() - dot <= 12) {
            extension = sanitized.substring(dot);
        }
        int keep = Math.max(1, limit - extension.codePointCount(0, extension.length()));
        return sanitized.substring(0, sanitized.offsetByCodePoints(0, keep)) + extension;
    }
}
