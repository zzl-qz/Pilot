package com.pilot.core.tool.file;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pilot.core.edit.LineFingerprint;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/** 按行读取工作区文本。结果里只有请求的窗口，行号用文件里的绝对行号。 */
@ToolMeta(name = ToolNames.READ_FILE, parallelSafe = true)
public final class ReadFileTool extends BoundTool.ParallelReadOnly<ReadFileTool.Args> {
    public record Args(@Param(desc = "工作区内的相对文件路径") String path,
        @Param(desc = "起始行号。正数从 1 开始，负数从末尾数，-1 是最后一行。默认 1", required = false) Integer start_line,
        @Param(desc = "最多读取行数，默认 " + DEFAULT_LINES + "，最大 " + MAX_LINES, required = false) Integer line_count,
        @Param(desc = "仅 PDF：页码或范围，例如 \"3\" 或 \"2-5\"，默认前 10 页，单次最多 30 页", required = false) String pages,
        @Param(desc = "是否以 line:hash|源码 格式输出行指纹锚点（便于配合 anchored_edit），默认 false",
            required = false) Boolean show_anchors) {
        public Args(String path, Integer startLine, Integer lineCount, String pages) {
            this(path, startLine, lineCount, pages, null);
        }
    }

    public static final int DEFAULT_LINES = 400;
    private static final int MAX_LINES = 2000;
    private static final int MAX_LINE_CHARS = 2000;
    /** 单次返回切片的字符上限：严格低于 ToolOutputPresenter 的 read_file 首尾压缩阈值（24,000），避免中间被掏空后与已交付区间失真。 */
    static final int MAX_SLICE_CHARS = 20_000;
    private static final int MAX_TAIL_BUFFER = 10_000;

    private final PathValidator paths;
    private final ReadGuard reads;
    private volatile Path readOnlyAttachmentRoot;

    public ReadFileTool(PathValidator paths) {
        this(paths, ReadGuard.allowAll());
    }

    public ReadFileTool(PathValidator paths, ReadGuard reads) {
        super(Args.class);
        this.paths = paths;
        this.reads = reads == null ? ReadGuard.allowAll() : reads;
    }

    /**
     * 绑定当前会话专属的只读附件目录：仅放行 {@code read_file} 读取该目录内的普通文件；
     * 严格拒绝 {@code ..} 路径穿越、符号链接逃逸与跨会话访问，绝不放宽 {@link PathValidator} 或写工具边界。
     */
    public ReadFileTool withReadOnlyAttachmentRoot(Path sessionAttachmentDir) {
        this.readOnlyAttachmentRoot =
            sessionAttachmentDir == null ? null : sessionAttachmentDir.toAbsolutePath().normalize();
        return this;
    }

    public Path readOnlyAttachmentRoot() {
        return readOnlyAttachmentRoot;
    }

    public ReadGuard guard() {
        return reads;
    }

    /** 按工作区规则解析路径；供账本回放等外部写入登记已观察文件。 */
    public Path resolve(String path) {
        return paths.resolve(path);
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        Object rawPath = args == null ? null : args.get("path");
        return rawPath instanceof String path && FileWriteTool.isSensitiveTarget(paths, path);
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        Object rawPath = args == null ? null : args.get("path");
        if (rawPath instanceof String path && FileWriteTool.isSensitiveTarget(paths, path)) {
            return "读取疑似敏感凭据或密钥文件：" + path.strip() + "（确认后文件内容将进入模型上下文）";
        }
        return "";
    }

    /** 附件读取沿用文本分页和 PDF 参数，调用方指定路径说明。 */
    @Override
    protected ToolResult executeResult(Args args) {
        String rawPath = args == null ? null : args.path();
        if (rawPath != null) {
            try {
                ResolvedTarget target = resolveForRead(rawPath);
                Path file = target.file();
                String denied = deniedReadMessage(rawPath, target);
                if (denied != null) {
                    return ToolResult.text(denied);
                }
                if (Files.isRegularFile(file)) {
                    if (MediaFileReader.isImage(file)) {
                        return MediaFileReader.readImage(file, rawPath);
                    }
                    if (MediaFileReader.isPdf(file)) {
                        return MediaFileReader.readPdf(file, rawPath, args.pages());
                    }
                    if (MediaFileReader.isOfficeText(file)) {
                        return MediaFileReader.readOfficeText(file, rawPath);
                    }
                }
            } catch (RuntimeException e) {
                // 路径非法的错误文本交给下面的文本分支统一生成
            } catch (IOException e) {
                return ToolResult.text("ERROR: 读取失败: " + e.getMessage());
            }
        }
        return ToolResult.text(execute(args));
    }

    @Override
    public String execute(Args args) {
        String rawPath = args == null ? null : args.path();
        if (rawPath == null) {
            return "ERROR: 缺少参数 path";
        }
        Integer requestedStart = args == null ? null : args.start_line();
        Integer requestedCount = args == null ? null : args.line_count();
        if (requestedStart != null && requestedStart == 0) {
            return "ERROR: 参数 start_line 必须是非 0 整数，正数从 1 开始，负数从末尾数";
        }
        if (requestedCount != null && requestedCount < 1) {
            return "ERROR: 参数 line_count 必须是大于等于 1 的整数";
        }
        int startLine = requestedStart == null ? 1 : requestedStart;
        int lineCount = Math.min(requestedCount == null ? DEFAULT_LINES : requestedCount, MAX_LINES);
        ResolvedTarget target;
        try {
            target = resolveForRead(rawPath);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        Path file = target.file();
        String denied = deniedReadMessage(rawPath, target);
        if (denied != null) {
            return denied;
        }
        String displayPath = target.attachment() ? file.toString() : paths.display(file);
        if (!Files.exists(file)) {
            String hint = target.attachment() ? "" : WorkspacePathSuggester.formatHint(paths, rawPath, true);
            return "ERROR: 文件不存在: " + rawPath + hint;
        }
        if (!Files.isRegularFile(file)) {
            String dirPreview = !target.attachment() && Files.isDirectory(file)
                ? WorkspacePathSuggester.formatDirectoryPreview(paths, file) : "";
            return "ERROR: 不是普通文件: " + rawPath + dirPreview;
        }
        try {
            if (looksBinary(file)) {
                return "ERROR: 二进制文件，无法读取: " + rawPath;
            }
            boolean showAnchors = Boolean.TRUE.equals(args == null ? null : args.show_anchors());
            String seen = target.attachment() ? "" : reads.observationStamp(file);
            ReadGuard.ReadCoverage coverage = seen.isEmpty() || showAnchors ? ReadGuard.ReadCoverage.NONE
                : reads.checkDelivered(file, seen, startLine, lineCount);
            boolean targetedNarrowReread = requestedStart != null && requestedCount != null
                && reads instanceof ReadTracker tracker
                && tracker.isTargetedNarrowSlice(file, seen, coverage.resolvedStart(), coverage.resolvedEnd());
            String reuse = "";
            if (!seen.isEmpty() && !targetedNarrowReread && coverage.overlapRatio() >= ReadTracker.OVERLAP_DEDUP_RATIO) {
                int pct = (int)(coverage.overlapRatio() * 100);
                String requested =
                    coverage.resolvedStart() == coverage.resolvedEnd() ? "第 " + coverage.resolvedStart() + " 行"
                        : "第 " + coverage.resolvedStart() + "-" + coverage.resolvedEnd() + " 行";
                reuse = "文件未变化，沿用刚才读过的 " + displayPath + "（请求" + requested + "已有 " + pct + "% 覆盖；已交付区间："
                    + ReadGuard.LineRange.formatAll(coverage.delivered()) + "）。";
                if (coverage.overlapRatio() == 1.0) {
                    return reuse + "原文已在上文历史消息中完整返回，请直接基于上文推进修改或验证，勿重复调用 read_file；如需查看其他部分，请指定未覆盖的 start_line。";
                }
                // 两端已读部分可复用。中间有多段空缺时，一次补齐从首个缺口到最后一个缺口的连续区间。
                startLine = coverage.resolvedStart();
                int end = coverage.resolvedEnd();
                for (ReadGuard.LineRange range : coverage.delivered()) {
                    if (range.start() <= startLine && range.end() >= startLine) {
                        startLine = range.end() + 1;
                    }
                    if (range.start() <= end && range.end() >= end) {
                        end = range.start() - 1;
                    }
                }
                lineCount = end - startLine + 1;
                reuse += "以下补充缺失区间。\n";
            }
            if (Files.size(file) > 16L * 1024 * 1024) {
                return "ERROR: 文件超过 16 MB 文本读取上限（" + Files.size(file) + " 字节），请改用 search_text 定位或用脚本分段查看: " + rawPath;
            }
            ReadResult slice = readSlice(file, startLine, lineCount, showAnchors);
            // 实际返回文件行，或文件本身为 0 字节空文件（如 __init__.py）时，均记录观察态以允许编辑/删除；越界读取与只读附件不解锁写操作。
            if (!target.attachment() && (slice.hasLines() || slice.totalLines() == 0)) {
                if (!reads.observedRead(file, seen, slice.startLine(), slice.endLine(), slice.totalLines())) {
                    return "ERROR: 读取期间文件已变化，请重新 read_file 核对原文: " + rawPath;
                }
                if (slice.hasLines() && !slice.charCapped()) {
                    int deliveredLines = slice.endLine() - slice.startLine() + 1;
                    if (deliveredLines <= ReadTracker.TINY_READ_LINES && slice.endLine() < slice.totalLines()
                        && coverage.tinyReadCount() + 1 >= ReadTracker.TINY_READ_HINT_AT) {
                        return reuse + slice.text()
                            + "\n（提示：已多次小窗口读取此文件，建议增大 line_count（如 400–800）一次读全相关类或函数，避免逐段碎读；同轮可并行读取多个文件并合并修改）";
                    }
                }
            }
            return reuse + slice.text();
        } catch (IOException e) {
            return "ERROR: 读取失败: " + e.getMessage();
        }
    }

    private record ResolvedTarget(Path file, boolean attachment) {
    }

    private ResolvedTarget resolveForRead(String rawPath) {
        try {
            return new ResolvedTarget(paths.resolve(rawPath), false);
        } catch (WorkspaceViolationException workspaceError) {
            Path attachmentRoot = this.readOnlyAttachmentRoot;
            if (attachmentRoot == null) {
                throw workspaceError;
            }
            return new ResolvedTarget(resolveReadOnlyAttachment(rawPath, attachmentRoot, workspaceError), true);
        }
    }

    /**
     * 解析当前会话专属的只读附件路径：
     * 仅接受绝对路径，显式禁止 {@code ..} 路径段，禁止符号链接文件及目录软链逃逸，禁止越出当前会话目录。
     */
    private static Path resolveReadOnlyAttachment(String rawPath, Path attachmentRoot,
        WorkspaceViolationException fallbackError) {
        String trimmed = rawPath == null ? "" : rawPath.strip();
        Path given = parseAbsoluteAttachmentPath(trimmed, attachmentRoot, fallbackError);
        Path realRoot = resolveAttachmentRealRoot(attachmentRoot, fallbackError);
        Path relative = relativizeUnderAttachmentRoot(given.normalize(), attachmentRoot, realRoot, fallbackError);
        if (relative.getNameCount() == 0 || relative.toString().isEmpty()) {
            return realRoot;
        }
        Path cursor = walkWithoutSymlinks(realRoot, relative, trimmed);
        if (!Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            return cursor;
        }
        try {
            Path realTarget = cursor.toRealPath();
            if (!realTarget.startsWith(realRoot)) {
                throw new WorkspaceViolationException("路径超出当前会话附件目录: " + trimmed);
            }
            return realTarget;
        } catch (IOException e) {
            throw new WorkspaceViolationException("无法验证会话附件路径: " + trimmed);
        }
    }

    private static Path parseAbsoluteAttachmentPath(String trimmed, Path attachmentRoot,
        WorkspaceViolationException fallbackError) {
        if (trimmed.isEmpty()) {
            throw fallbackError;
        }
        Path given;
        try {
            given = attachmentRoot.getFileSystem().getPath(trimmed);
        } catch (InvalidPathException e) {
            throw fallbackError;
        }
        if (!given.isAbsolute()) {
            throw fallbackError;
        }
        for (int i = 0; i < given.getNameCount(); i++) {
            if ("..".equals(given.getName(i).toString())) {
                throw new WorkspaceViolationException("路径超出工作区或包含禁止的父目录穿越: " + trimmed);
            }
        }
        return given;
    }

    private static Path resolveAttachmentRealRoot(Path attachmentRoot, WorkspaceViolationException fallbackError) {
        if (!Files.isDirectory(attachmentRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw fallbackError;
        }
        try {
            return attachmentRoot.toRealPath();
        } catch (IOException e) {
            throw fallbackError;
        }
    }

    private static Path relativizeUnderAttachmentRoot(Path normalized, Path attachmentRoot, Path realRoot,
        WorkspaceViolationException fallbackError) {
        if (normalized.startsWith(realRoot)) {
            return realRoot.relativize(normalized);
        }
        if (normalized.startsWith(attachmentRoot)) {
            return attachmentRoot.relativize(normalized);
        }
        throw fallbackError;
    }

    private static Path walkWithoutSymlinks(Path realRoot, Path relative, String trimmed) {
        Path cursor = realRoot;
        for (int i = 0; i < relative.getNameCount(); i++) {
            String segment = relative.getName(i).toString();
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new WorkspaceViolationException("路径超出工作区或包含禁止的父目录穿越: " + trimmed);
            }
            cursor = cursor.resolve(segment);
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cursor)) {
                throw new WorkspaceViolationException("拒绝通过符号链接读取会话附件: " + trimmed);
            }
        }
        return cursor;
    }

    private String deniedReadMessage(String rawPath, ResolvedTarget target) {
        if (target.attachment()) {
            Path name = target.file().getFileName();
            if (name != null && SensitiveFileGuard.isSensitivePath(name.toString())) {
                return "ERROR: 拒绝读取敏感凭据或密钥文件: " + rawPath + "（受 SensitiveFileGuard 保护）";
            }
            return null;
        }
        Path file = target.file();
        SensitiveFileGuard.Decision decision = SensitiveFileGuard.forWorkspace(paths.root()).checkFile(rawPath, file);
        if (!decision.blocked()) {
            return null;
        }
        String display = paths.display(file);
        if (decision.reason() == SensitiveFileGuard.BlockReason.WORKSPACE_IGNORE) {
            return "ERROR: 拒绝读取被忽略规则排除的文件: " + display + "（命中 " + decision.source() + "）";
        }
        return "ERROR: 拒绝读取敏感凭据或密钥文件: " + display + "（受 SensitiveFileGuard 保护）";
    }

    private static boolean looksBinary(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return EditableText.isBinary(in.readNBytes(Texts.BINARY_SAMPLE_BYTES));
        }
    }

    private static ReadResult readSlice(Path file, int startLine, int lineCount, boolean showAnchors)
        throws IOException {
        Charset charset = EditableText.detectCharset(file);
        int lineOverhead = showAnchors ? 18 : 12;
        if (startLine < 0) {
            long tailKeep = -(long)startLine;
            if (tailKeep <= MAX_TAIL_BUFFER) {
                Slice tailSlice = scanTailSlice(file, charset, (int)tailKeep, lineCount, lineOverhead);
                if (tailSlice.total == 0) {
                    return new ReadResult("(空文件，共 0 行)", false, 0, 0, 0, false);
                }
                long resolved = (long)tailSlice.total + startLine + 1;
                boolean clamped = resolved < 1;
                int start = clamped ? 1 : (int)resolved;
                String clampNote = clamped ? "（负向起点超出文件开头，已从第 1 行读起）" : "";
                String blockNote = tailSlice.charCapped ? "（已达单次读取字符上限）" : "";
                int end = tailSlice.lines.isEmpty() ? 0 : start + tailSlice.lines.size() - 1;
                return new ReadResult(
                    render(start, tailSlice.lines, tailSlice.total, blockNote, clampNote, showAnchors),
                    !tailSlice.lines.isEmpty(), start, end, tailSlice.total, tailSlice.charCapped);
            }
            int total = countLines(file, charset);
            if (total == 0) {
                return new ReadResult("(空文件，共 0 行)", false, 0, 0, 0, false);
            }
            long resolved = (long)total + startLine + 1;
            boolean clamped = resolved < 1;
            int start = clamped ? 1 : (int)resolved;
            Slice collected = collect(file, charset, start, lineCount, total, lineOverhead);
            String clampNote = clamped ? "（负向起点超出文件开头，已从第 1 行读起）" : "";
            String blockNote = collected.charCapped ? "（已达单次读取字符上限）" : "";
            int end = collected.lines.isEmpty() ? 0 : start + collected.lines.size() - 1;
            return new ReadResult(render(start, collected.lines, total, blockNote, clampNote, showAnchors),
                !collected.lines.isEmpty(), start, end, total, collected.charCapped);
        }
        Slice slice = scanSlice(file, charset, startLine, lineCount, lineOverhead);
        if (slice.total == 0) {
            return new ReadResult("(空文件，共 0 行)", false, 0, 0, 0, false);
        }
        if (slice.lines.isEmpty()) {
            return new ReadResult("请求范围从第 " + startLine + " 行开始，但文件共 " + slice.total + " 行（无内容返回）", false, 0, 0,
                slice.total, false);
        }
        int end = startLine + slice.lines.size() - 1;
        String blockNote = slice.charCapped ? "（已达单次读取字符上限）" : "";
        return new ReadResult(render(startLine, slice.lines, slice.total, blockNote, "", showAnchors), true, startLine,
            end, slice.total, slice.charCapped);
    }

    private static Slice scanTailSlice(Path file, Charset charset, int tailKeep, int lineCount, int lineOverhead)
        throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file, charset)) {
            Scan scan = new Scan(reader);
            ArrayDeque<String> ring = new ArrayDeque<>(Math.min(tailKeep, 256));
            int seen = 0;
            while (true) {
                LineChunk chunk = scan.readLine();
                if (chunk == null) {
                    break;
                }
                seen++;
                String line = seen == 1 ? stripLeadingBom(chunk.display()) : chunk.display();
                if (ring.size() == tailKeep) {
                    ring.removeFirst();
                }
                ring.addLast(line);
            }
            int take = Math.min(lineCount, ring.size());
            List<String> window = new ArrayList<>(take);
            int chars = 0;
            boolean charCapped = false;
            for (String line : ring) {
                if (window.size() >= take) {
                    break;
                }
                int cost = line.length() + lineOverhead;
                if (!window.isEmpty() && chars + cost > MAX_SLICE_CHARS) {
                    charCapped = true;
                    break;
                }
                window.add(line);
                chars += cost;
            }
            return new Slice(window, seen, charCapped);
        }
    }

    private static Slice scanSlice(Path file, Charset charset, int startLine, int lineCount, int lineOverhead)
        throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file, charset)) {
            Scan scan = new Scan(reader);
            List<String> window = new ArrayList<>();
            int seen = 0;
            int chars = 0;
            boolean charCapped = false;
            while (true) {
                LineChunk chunk = scan.readLine();
                if (chunk == null) {
                    break;
                }
                seen++;
                if (seen >= startLine && window.size() < lineCount && !charCapped) {
                    String line = seen == 1 ? stripLeadingBom(chunk.display()) : chunk.display();
                    int cost = line.length() + lineOverhead;
                    if (!window.isEmpty() && chars + cost > MAX_SLICE_CHARS) {
                        charCapped = true;
                    } else {
                        window.add(line);
                        chars += cost;
                    }
                }
            }
            return new Slice(window, seen, charCapped);
        }
    }

    private static int countLines(Path file, Charset charset) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file, charset)) {
            Scan scan = new Scan(reader);
            int seen = 0;
            while (scan.readLine() != null) {
                seen++;
            }
            return seen;
        }
    }

    private static Slice collect(Path file, Charset charset, int startLine, int lineCount, int total, int lineOverhead)
        throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file, charset)) {
            Scan scan = new Scan(reader);
            List<String> window = new ArrayList<>();
            int seen = 0;
            int chars = 0;
            boolean charCapped = false;
            while (window.size() < lineCount) {
                LineChunk chunk = scan.readLine();
                if (chunk == null) {
                    break;
                }
                seen++;
                if (seen >= startLine) {
                    String line = seen == 1 ? stripLeadingBom(chunk.display()) : chunk.display();
                    int cost = line.length() + lineOverhead;
                    if (!window.isEmpty() && chars + cost > MAX_SLICE_CHARS) {
                        charCapped = true;
                        break;
                    }
                    window.add(line);
                    chars += cost;
                }
            }
            return new Slice(window, total, charCapped);
        }
    }

    private static String stripLeadingBom(String line) {
        return line.startsWith("\uFEFF") ? line.substring(1) : line;
    }

    private static String render(int startLine, List<String> lines, int total, String blockNote, String afterTotal,
        boolean showAnchors) {
        int endLine = startLine + lines.size() - 1;
        int width = String.valueOf(endLine).length();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                out.append('\n');
            }
            int lineNumber = startLine + i;
            String text = lines.get(i);
            out.append(showAnchors ? LineFingerprint.formatLine(lineNumber, text)
                : String.format(Locale.ROOT, "%" + width + "d | %s", lineNumber, text));
        }
        out.append("\n… 显示第 ").append(startLine).append(" 到第 ").append(endLine).append(" 行");
        out.append(blockNote);
        out.append("，文件共 ").append(total).append(" 行");
        out.append(afterTotal);
        if (endLine < total) {
            out.append("，后续内容未显示，从第 ").append(endLine + 1).append(" 行继续");
        }
        out.append(" …");
        return out.toString();
    }

    private record ReadResult(String text, boolean hasLines, int startLine, int endLine, int totalLines,
        boolean charCapped) {
    }

    private record Slice(List<String> lines, int total, boolean charCapped) {
    }

    private record LineChunk(String text, boolean truncated) {
        private String display() {
            return truncated ? text + "…（此行已截断）" : text;
        }
    }

    /** 一次只留一行的前 2000 字，其余字符直接丢掉，用来把总行数数完。 */
    private static final class Scan {
        private final BufferedReader reader;

        private Scan(BufferedReader reader) {
            this.reader = reader;
        }

        private LineChunk readLine() throws IOException {
            StringBuilder text = new StringBuilder();
            boolean any = false;
            boolean truncated = false;
            while (true) {
                int ch = reader.read();
                if (ch < 0) {
                    return any ? new LineChunk(text.toString(), truncated) : null;
                }
                any = true;
                if (ch == '\n') {
                    return new LineChunk(text.toString(), truncated);
                }
                if (ch == '\r') {
                    reader.mark(1);
                    int next = reader.read();
                    if (next != '\n' && next >= 0) {
                        reader.reset();
                    }
                    return new LineChunk(text.toString(), truncated);
                }
                if (text.length() < MAX_LINE_CHARS) {
                    text.append((char)ch);
                } else {
                    truncated = true;
                }
            }
        }
    }

    @Override
    public List<String> readPaths(Map<String, Object> args) {
        Object path = args == null ? null : args.get("path");
        return path instanceof String value && !value.isBlank() ? List.of(value) : List.of();
    }

}
