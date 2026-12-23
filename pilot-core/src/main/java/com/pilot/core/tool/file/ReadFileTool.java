package com.pilot.core.tool.file;

import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 工作区文件读取工具：按行分页读取文本（可选行指纹锚点），同时支持图片、PDF、Office 文本与会话只读附件
 */
@ToolMeta(name = ToolNames.READ_FILE, parallelSafe = true)
public class ReadFileTool extends BoundTool.ParallelReadOnly<ReadFileTool.Args> {

    public record Args(
            @Param(desc = "工作区内的相对文件路径") String path,
            @Param(desc = "起始行号。正数从 1 开始，负数从末尾数，-1 是最后一行。默认 1", required = false) Integer start_line,
            @Param(desc = "最多读取行数，默认 " + DEFAULT_LINES + "，最大 " + MAX_LINES, required = false) Integer line_count,
            @Param(desc = "仅 PDF：页码或范围，例如 \"3\" 或 \"2-5\"，默认前 10 页，单次最多 30 页", required = false) String pages,
            @Param(desc = "是否以 line:hash|源码 格式输出行指纹锚点（便于配合 anchored_edit），默认 false", required = false) Boolean show_anchors) {

        public Args(String path, Integer startLine, Integer lineCount, String pages) {
            this(path, startLine, lineCount, pages, null);
        }
    }

    /**
     * 解析后的目标文件及来源标记
     */
    @Getter
    private static class ResolvedTarget {

        private final Path file; // 目标文件绝对路径
        private final boolean attachment; // 是否来自会话只读附件目录

        private ResolvedTarget(Path file, boolean attachment) {
            this.file = file;
            this.attachment = attachment;
        }
    }

    public static final int DEFAULT_LINES = 400; // 默认单次读取行数
    private static final int MAX_LINES = 2_000; // 单次允许读取的最大行数
    static final int MAX_SLICE_CHARS = 20_000; // 单次返回切片字符上限（低于 ToolOutputPresenter 24,000 首尾压缩阈值）
    private static final long MAX_TEXT_FILE_BYTES = 16L * 1024 * 1024; // 文本读取单文件体积上限

    private final PathValidator paths; // 工作区路径校验器
    private final ReadGuard reads; // 读取覆盖与新鲜度追踪器
    private volatile Path readOnlyAttachmentRoot; // 当前会话专属只读附件目录（可选）

    public ReadFileTool(PathValidator paths) {
        this(paths, ReadGuard.allowAll());
    }

    public ReadFileTool(PathValidator paths, ReadGuard reads) {
        super(Args.class);
        this.paths = paths;
        this.reads = reads == null ? ReadGuard.allowAll() : reads;
    }

    /**
     * 绑定当前会话专属只读附件目录；仅放行普通文件读取，拒绝父目录穿越、软链逃逸与写操作
     */
    public ReadFileTool withReadOnlyAttachmentRoot(Path sessionAttachmentDir) {
        this.readOnlyAttachmentRoot = sessionAttachmentDir == null
                ? null
                : sessionAttachmentDir.toAbsolutePath().normalize();
        return this;
    }

    public Path readOnlyAttachmentRoot() {
        return readOnlyAttachmentRoot;
    }

    public ReadGuard guard() {
        return reads;
    }

    /**
     * 按工作区规则解析路径；供账本回放等外部调用登记已观察文件
     */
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

    @Override
    protected ToolResult executeResult(Args args) {
        String rawPath = args == null ? null : args.path();
        if (rawPath != null) {
            try {
                ResolvedTarget target = resolveForRead(rawPath);
                Path file = target.getFile();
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
            } catch (RuntimeException ignored) {
                // 路径非法错误交由下方文本分支统一输出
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

        Integer requestedStart = args.start_line();
        Integer requestedCount = args.line_count();
        if (requestedStart != null && requestedStart == 0) {
            return "ERROR: 参数 start_line 必须是非 0 整数，正数从 1 开始，负数从末尾数";
        }
        if (requestedCount != null && requestedCount < 1) {
            return "ERROR: 参数 line_count 必须是大于等于 1 的整数";
        }
        int startLine = requestedStart == null ? 1 : requestedStart;
        int lineCount = Math.min(requestedCount == null ? DEFAULT_LINES : requestedCount, MAX_LINES);

        // 解析路径并校验敏感文件、存在性与文件类型
        ResolvedTarget target;
        try {
            target = resolveForRead(rawPath);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        Path file = target.getFile();
        String denied = deniedReadMessage(rawPath, target);
        if (denied != null) {
            return denied;
        }

        String displayPath = target.isAttachment() ? file.toString() : paths.display(file);
        if (!Files.exists(file)) {
            String hint = target.isAttachment() ? "" : WorkspacePathSuggester.formatHint(paths, rawPath, true);
            return "ERROR: 文件不存在: " + rawPath + hint;
        }
        if (!Files.isRegularFile(file)) {
            String dirPreview = !target.isAttachment() && Files.isDirectory(file)
                    ? WorkspacePathSuggester.formatDirectoryPreview(paths, file)
                    : "";
            return "ERROR: 不是普通文件: " + rawPath + dirPreview;
        }

        try {
            if (ReadFileSlicer.looksBinary(file)) {
                return "ERROR: 二进制文件，无法读取: " + rawPath;
            }
            return readTextWithCoverage(file, rawPath, displayPath, target.isAttachment(),
                    requestedStart, requestedCount, startLine, lineCount, Boolean.TRUE.equals(args.show_anchors()));
        } catch (IOException e) {
            return "ERROR: 读取失败: " + e.getMessage();
        }
    }

    private String readTextWithCoverage(Path file, String rawPath, String displayPath, boolean attachment,
                                        Integer requestedStart, Integer requestedCount, int startLine,
                                        int lineCount, boolean showAnchors) throws IOException {
        String seen = attachment ? "" : reads.observationStamp(file);
        ReadGuard.ReadCoverage coverage = seen.isEmpty() || showAnchors
                ? ReadGuard.ReadCoverage.NONE
                : reads.checkDelivered(file, seen, startLine, lineCount);
        boolean targetedNarrowReread = requestedStart != null && requestedCount != null
                && reads instanceof ReadTracker tracker
                && tracker.isTargetedNarrowSlice(file, seen, coverage.resolvedStart(), coverage.resolvedEnd());

        // 若请求区间大部分已在同轮交付，则直接提示复用或仅补读缺失子区间
        String reuse = "";
        int effectiveStart = startLine;
        int effectiveCount = lineCount;
        if (!seen.isEmpty() && !targetedNarrowReread && coverage.overlapRatio() >= ReadTracker.OVERLAP_DEDUP_RATIO) {
            int pct = (int) (coverage.overlapRatio() * 100);
            String requested = coverage.resolvedStart() == coverage.resolvedEnd()
                    ? "第 " + coverage.resolvedStart() + " 行"
                    : "第 " + coverage.resolvedStart() + "-" + coverage.resolvedEnd() + " 行";
            reuse = "文件未变化，沿用刚才读过的 " + displayPath + "（请求" + requested + "已有 " + pct + "% 覆盖；已交付区间："
                    + ReadGuard.LineRange.formatAll(coverage.delivered()) + "）。";
            if (coverage.overlapRatio() == 1.0) {
                return reuse + "原文已在上文历史消息中完整返回，请直接基于上文推进修改或验证，勿重复调用 read_file；如需查看其他部分，请指定未覆盖的 start_line。";
            }
            effectiveStart = coverage.resolvedStart();
            int end = coverage.resolvedEnd();
            for (ReadGuard.LineRange range : coverage.delivered()) {
                if (range.start() <= effectiveStart && range.end() >= effectiveStart) {
                    effectiveStart = range.end() + 1;
                }
                if (range.start() <= end && range.end() >= end) {
                    end = range.start() - 1;
                }
            }
            effectiveCount = end - effectiveStart + 1;
            reuse += "以下补充缺失区间。\n";
        }

        if (Files.size(file) > MAX_TEXT_FILE_BYTES) {
            return "ERROR: 文件超过 16 MB 文本读取上限（" + Files.size(file) + " 字节），请改用 search_text 定位或用脚本分段查看: " + rawPath;
        }

        ReadFileSlicer.ReadResult slice = ReadFileSlicer.readSlice(file, effectiveStart, effectiveCount, showAnchors);

        // 实际返回行内容或 0 字节空文件时登记观察态以允许编辑/删除；越界与只读附件不解锁写操作
        if (!attachment && (slice.isHasLines() || slice.getTotalLines() == 0)) {
            if (!reads.observedRead(file, seen, slice.getStartLine(), slice.getEndLine(), slice.getTotalLines())) {
                return "ERROR: 读取期间文件已变化，请重新 read_file 核对原文: " + rawPath;
            }
            if (slice.isHasLines() && !slice.isCharCapped()) {
                int deliveredLines = slice.getEndLine() - slice.getStartLine() + 1;
                if (deliveredLines <= ReadTracker.TINY_READ_LINES && slice.getEndLine() < slice.getTotalLines()
                        && coverage.tinyReadCount() + 1 >= ReadTracker.TINY_READ_HINT_AT) {
                    return reuse + slice.getText()
                            + "\n（提示：已多次小窗口读取此文件，建议增大 line_count（如 400–800）一次读全相关类或函数，避免逐段碎读；同轮可并行读取多个文件并合并修改）";
                }
            }
        }
        return reuse + slice.getText();
    }

    private ResolvedTarget resolveForRead(String rawPath) {
        try {
            return new ResolvedTarget(paths.resolve(rawPath), false);
        } catch (WorkspaceViolationException workspaceError) {
            Path attachmentRoot = this.readOnlyAttachmentRoot;
            if (attachmentRoot == null) {
                throw workspaceError;
            }
            return new ResolvedTarget(ReadOnlyAttachmentPathResolver.resolve(rawPath, attachmentRoot, workspaceError), true);
        }
    }

    private String deniedReadMessage(String rawPath, ResolvedTarget target) {
        if (target.isAttachment()) {
            Path name = target.getFile().getFileName();
            if (name != null && SensitiveFileGuard.isSensitivePath(name.toString())) {
                return "ERROR: 拒绝读取敏感凭据或密钥文件: " + rawPath + "（受 SensitiveFileGuard 保护）";
            }
            return null;
        }
        Path file = target.getFile();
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

    @Override
    public List<String> readPaths(Map<String, Object> args) {
        Object path = args == null ? null : args.get("path");
        return path instanceof String value && !value.isBlank() ? List.of(value) : List.of();
    }
}
