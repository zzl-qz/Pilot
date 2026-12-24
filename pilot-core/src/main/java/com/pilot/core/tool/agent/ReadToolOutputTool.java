package com.pilot.core.tool.agent;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

/**
 * 在当前会话作用域内按偏移、行段或关键词恢复原始工具输出，永不重新执行工具
 */
@ToolMeta(name = ToolNames.READ_TOOL_OUTPUT,
        description = "按存档引用的 run_id+call_id 或溢出句柄 spill_id 分页/按行段/按 query 检索本会话原始工具输出，不重放命令或修改。offset 为字符偏移，limit 默认 8000（超过 16000 自动裁剪为 16000）。",
        parallelSafe = true)
public class ReadToolOutputTool extends BoundTool.ParallelReadOnly<ReadToolOutputTool.Args> {

    static final int MAX_LIMIT = 16_000; // 单次返回字符数硬上限
    static final int EOF_TAIL_PREVIEW_CHARS = 500; // 越过末尾时附带的尾部预览字符数

    private static final int DEFAULT_LIMIT = 8_000; // 默认单次返回字符数
    private static final int DEFAULT_LINE_COUNT = 200; // 按行分页默认返回行数

    public record Args(
            @Param(required = false, name = "run_id", desc = "存档引用的运行 ID（与 call_id 成对使用）") String runId,
            @Param(required = false, name = "call_id", desc = "存档引用的工具调用 ID（与 run_id 成对使用）") String callId,
            @Param(required = false, name = "spill_id", desc = "无账本溢出句柄里的 spill_id（优先于路径读取）") String spillId,
            @Param(required = false, min = 0, desc = "字符偏移，默认 0（与 line_start/query 互斥时优先 line_start/query）") Integer offset,
            @Param(required = false, min = 1, desc = "最多返回字符数（默认 8000，超过 16000 将自动裁剪为 16000）") Integer limit,
            @Param(required = false, desc = "可选：按关键词大小写不敏感筛选包含该子串的原文行并附行号") String query,
            @Param(required = false, name = "line_start", min = 1, desc = "可选：1-based 起始行号（按行分页）") Integer lineStart,
            @Param(required = false, name = "line_count", min = 1, max = 1000, clamp = true,
                    desc = "可选：按行分页最多返回行数，默认 200（超过 1000 自动裁剪）") Integer lineCount) {
    }

    private final ToolCallJournal journal; // 会话工具调用账本
    private final Path spilloverDir; // 无账本溢出输出文件根目录

    public ReadToolOutputTool(ToolCallJournal journal) {
        this(journal, defaultSpilloverDir());
    }

    public ReadToolOutputTool(ToolCallJournal journal, Path spilloverDir) {
        super(Args.class);
        this.journal = journal == null ? ToolCallJournal.none() : journal;
        this.spilloverDir = (spilloverDir == null ? defaultSpilloverDir() : spilloverDir).toAbsolutePath().normalize();
    }

    @Override
    public String execute(Args args) {
        int rawLimit = args.limit() == null ? DEFAULT_LIMIT : args.limit();
        boolean limitClamped = rawLimit > MAX_LIMIT;
        int limit = limitClamped ? MAX_LIMIT : rawLimit;
        String limitNotice = limitClamped
                ? "（提示：请求 limit=" + rawLimit + " 超过上限 " + MAX_LIMIT + "，已自动裁剪为 " + MAX_LIMIT + "）" : "";

        Optional<String> loaded = loadContent(args);
        if (loaded.isEmpty()) {
            boolean hasJournalIds = hasText(args.runId()) && hasText(args.callId());
            boolean hasSpillId = hasText(args.spillId());
            if (!hasJournalIds && !hasSpillId) {
                return "ERROR: 必须提供 run_id + call_id，或提供溢出句柄 spill_id。";
            }
            return "ERROR: 本会话没有该输出存档（可能未成功归档、spill_id 无效或已清理）；不要重放有副作用的工具。";
        }

        // 优先按关键词检索或行段切片，否则按字符偏移分页
        String value = loaded.get();
        if (hasText(args.query())) {
            return renderQueryMatches(value, args.query().strip(), args.lineStart(), args.lineCount(), limit, limitNotice);
        }
        if (args.lineStart() != null || args.lineCount() != null) {
            return renderLineSlice(value, args.lineStart(), args.lineCount(), limit, limitNotice);
        }
        int offset = args.offset() == null ? 0 : args.offset();
        int total = value.length();
        if (offset >= total) {
            return renderEofPreview(value, offset, limitNotice);
        }
        int end = (int) Math.min(total, (long) offset + limit);
        return "offset=" + offset + " next_offset=" + end + " total=" + total + " eof=" + (end == total) + limitNotice
                + "\n" + value.substring(offset, end);
    }

    // 优先从会话账本按 run_id+call_id 取档，取不到时再回落读本地溢出文件
    private Optional<String> loadContent(Args args) {
        Optional<String> archived = loadArchived(args);
        if (archived.isPresent()) return archived;
        return hasText(args.spillId()) ? readSpillFile(args.spillId().strip()) : Optional.empty();
    }

    // 从工具调用账本读取已归档的完整工具输出
    private Optional<String> loadArchived(Args args) {
        if (!hasText(args.runId()) || !hasText(args.callId())) return Optional.empty();
        return journal.observation(args.runId().strip(), args.callId().strip());
    }

    // 读取溢出临时文件：先拦路径穿越、盘符和软链，确保严格落在 spilloverDir 内部
    private Optional<String> readSpillFile(String spillId) {
        // 先做字符级与路径段拦截，再 normalize 校验 startsWith 且禁止跟随符号链接
        String normalized = spillId.replace('\\', '/');
        if (normalized.isEmpty() || normalized.startsWith("/") || normalized.contains(":") || normalized.equals("..")
                || normalized.startsWith("../") || normalized.contains("/../") || normalized.endsWith("/..")) {
            return Optional.empty();
        }
        Path candidate = spilloverDir.resolve(normalized).normalize();
        if (!candidate.startsWith(spilloverDir) || !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(candidate, StandardCharsets.UTF_8));
        } catch (IOException error) {
            return Optional.empty();
        }
    }

    private static Path defaultSpilloverDir() {
        return Path.of(System.getProperty("java.io.tmpdir"), "pilot-tool-outputs");
    }

    // offset 越过输出末尾时返回末尾 500 字预览，免得模型反复瞎猜偏移量
    private static String renderEofPreview(String value, int requestedOffset, String limitNotice) {
        int total = value.length();
        String header = "offset=" + total + " next_offset=" + total + " total=" + total + " eof=true" + limitNotice;
        if (total == 0) {
            if (requestedOffset == 0) {
                return header + "\n";
            }
            return header + "\n[已到达输出末尾（请求 offset=" + requestedOffset + "，总长度 0）]";
        }
        int previewStart = Math.max(0, total - EOF_TAIL_PREVIEW_CHARS);
        String tailPreview = value.substring(previewStart);
        return header + "\n[已到达输出末尾（请求 offset=" + requestedOffset + "，总长度 " + total + "），以下为末尾 "
                + tailPreview.length() + " 字符预览]\n" + tailPreview;
    }

    // 按 1-based 行号切片并附带 "行号 | 原文"，同时受行数和总字符预算双重封顶
    private static String renderLineSlice(String value, Integer rawStart, Integer rawCount, int charLimit,
                                          String limitNotice) {
        String[] lines = value.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        int start = rawStart == null ? 1 : rawStart;
        int count = rawCount == null ? DEFAULT_LINE_COUNT : rawCount;
        if (start > lines.length) {
            return "ERROR: line_start 超出总行数 " + lines.length;
        }

        // 逐行拼接直到达到行数或字符上限（单行超长时至少吐出一行截断结果，防止死循环卡住）
        StringBuilder body = new StringBuilder();
        int idx = start - 1;
        int emitted = 0;
        boolean truncatedByChars = false;
        while (idx < lines.length && emitted < count) {
            String row = (idx + 1) + " | " + lines[idx];
            if (body.length() + row.length() + 1 > charLimit && emitted > 0) {
                truncatedByChars = true;
                break;
            }
            if (!body.isEmpty()) {
                body.append('\n');
            }
            body.append(row.length() > charLimit ? row.substring(0, charLimit) : row);
            idx++;
            emitted++;
        }
        boolean eof = idx >= lines.length && !truncatedByChars;
        return "line_start=" + start + " next_line=" + (idx + 1) + " total_lines=" + lines.length + " eof=" + eof
                + limitNotice + "\n" + body;
    }

    // 在原始输出里按大小写不敏感子串筛选命中行，统计总命中数并受行数与字符预算约束输出
    private static String renderQueryMatches(String value, String query, Integer rawStart, Integer rawCount,
                                             int charLimit, String limitNotice) {
        String[] lines = value.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        String needle = query.toLowerCase(Locale.ROOT);
        int startLine = rawStart == null ? 1 : rawStart;
        int maxLines = rawCount == null ? DEFAULT_LINE_COUNT : rawCount;

        // 扫完所有后续行以便准确统计 totalMatches，展示部分达到 maxLines 或 charLimit 后标记 truncated
        StringBuilder body = new StringBuilder();
        int totalMatches = 0;
        int emitted = 0;
        boolean truncated = false;
        for (int i = Math.max(0, startLine - 1); i < lines.length; i++) {
            if (!lines[i].toLowerCase(Locale.ROOT).contains(needle)) {
                continue;
            }
            totalMatches++;
            if (emitted >= maxLines) {
                truncated = true;
                continue;
            }
            String row = (i + 1) + " | " + lines[i];
            if (body.length() + row.length() + 1 > charLimit && emitted > 0) {
                truncated = true;
                continue;
            }
            if (!body.isEmpty()) {
                body.append('\n');
            }
            body.append(row.length() > charLimit ? row.substring(0, charLimit) : row);
            emitted++;
        }
        return "query=" + query + " matches=" + totalMatches + " shown=" + emitted + " total_lines=" + lines.length
                + " truncated=" + truncated + limitNotice + (body.isEmpty() ? "\n（未命中匹配行）" : "\n" + body);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
