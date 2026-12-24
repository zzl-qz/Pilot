package com.pilot.core.tool.command;

import java.util.ArrayList;
import java.util.List;

import com.pilot.core.util.SecretScrubber;
import com.pilot.core.verify.TestFailureClassifier;

/**
 * 构建与测试失败高信号摘要入口：结合 {@link BuildTestFailureDetector} 与 {@link BuildTestFailureExtractor}
 * 为失败命令生成精简摘要与环境约束标签，附在命令输出底部以减少翻查长日志的轮次
 */
final class BuildTestFailureDigest {

    static final String HEADER = "[失败摘要]"; // 摘要输出块标题
    private static final int MAX_LINE_CHARS = 480; // 单条摘要最大字符数
    private static final int MAX_DIGEST_CHARS = 3_600; // 整块摘要最大字符预算
    private static final int MAX_LOG_WINDOW_CHARS = 65_536; // 读取托管任务日志的尾部窗口大小

    enum Kind {
        NONE, MAVEN, JS, PYTEST, CARGO, GO
    }

    private BuildTestFailureDigest() {
    }

    static boolean supportsCommand(String command) {
        return detectKind(command) != Kind.NONE;
    }

    static Kind detectKind(String command) {
        return BuildTestFailureDetector.detectKind(command);
    }

    /**
     * 从失败命令输出提取结构化失败摘要与环境约束标签；退出码为 0 或无有效失败特征时返回空串
     */
    static String format(String command, Integer exitCode, String output) {
        if (exitCode == null || exitCode == 0 || output == null || output.isBlank()) {
            return "";
        }

        // 先洗掉终端颜色码，再分别检测环境限制标签（如网络/沙箱受限）和构建测试框架的失败条目
        String cleanOutput = stripAnsi(output);
        String constraintBlock = TestFailureClassifier.detectEnvironmentConstraint(cleanOutput)
            .map(constraint -> "\n" + constraint.formatBlock()).orElse("");
        Kind kind = detectKind(command);
        List<String> items = kind == Kind.NONE ? List.of()
            : BuildTestFailureExtractor.extractItems(kind, cleanOutput);
        if (items.isEmpty() && constraintBlock.isEmpty()) {
            return "";
        }

        // 环境约束块优先级最高，先预留它的空间，再把脱敏后的失败条目按预算逐条拼进 [失败摘要]
        int maxSummaryChars = Math.max(0, MAX_DIGEST_CHARS - constraintBlock.length());
        if (items.isEmpty() || maxSummaryChars <= HEADER.length() + 1) return constraintBlock;
        StringBuilder out = new StringBuilder();
        out.append('\n').append(HEADER);
        for (String item : items) {
            String safe = SecretScrubber.scrub(trimLine(item));
            if (out.length() + safe.length() + 3 > maxSummaryChars) break;
            out.append("\n- ").append(safe);
        }
        return out.append(constraintBlock).toString();
    }

    /**
     * 为托管命令任务的失败日志提取结构化摘要与环境约束标签
     */
    static String formatForTask(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId) {
        if (tasks == null || task == null || CommandToolSupport.running(task) || task.exitCode() == null
            || task.exitCode() == 0) {
            return "";
        }

        // 只取最近 64 KiB 尾部日志做摘要提取，避免大测试日志把内存打满
        String session = ownerSessionId == null ? task.sessionId() : ownerSessionId;
        long total = tasks.logLength(session, task.taskId());
        if (total <= 0L) {
            return "";
        }
        long offset = Math.max(0L, total - MAX_LOG_WINDOW_CHARS);
        CommandTaskManager.LogChunk chunk = tasks.logs(session, task.taskId(), offset, MAX_LOG_WINDOW_CHARS + 256);
        return chunk == null || chunk.text() == null || chunk.text().isBlank() ? ""
            : format(task.command(), task.exitCode(), chunk.text());
    }

    /**
     * 线性去除 ANSI 转义序列，避免正则回溯
     */
    static String stripAnsi(String text) {
        if (text == null || text.indexOf('\u001B') < 0) {
            return text == null ? "" : text;
        }
        // 单次遍历跳过 ESC [ ... <终结字节> 控制序列，其余字符原样拷贝
        StringBuilder out = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == '\u001B' && i + 1 < len && text.charAt(i + 1) == '[') {
                i = skipAnsiEscape(text, i);
                continue;
            }
            out.append(ch);
        }
        return out.toString();
    }

    // 跳过 CSI 控制序列直到遇到 0x40('@') ~ 0x7E('~') 范围内的终结符
    private static int skipAnsiEscape(String text, int escIndex) {
        int len = text.length();
        int i = escIndex + 2;
        while (i < len) {
            char code = text.charAt(i);
            if (code >= '@' && code <= '~') return i;
            i++;
        }
        return len;
    }

    // 线性按 \n / \r\n / \r 拆分文本行，避免大输出上正则 split("\\R") 的额外开销
    static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        int len = text.length();
        int start = 0;
        // 遇到 \r\n 时把两个字符合在一起消费，避免多切出空行
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch != '\n' && ch != '\r') continue;
            lines.add(text.substring(start, i));
            if (ch == '\r' && i + 1 < len && text.charAt(i + 1) == '\n') i++;
            start = i + 1;
        }
        if (start < len) {
            lines.add(text.substring(start));
        }
        return lines;
    }

    private static String trimLine(String line) {
        String single = line.strip();
        return single.length() <= MAX_LINE_CHARS ? single : single.substring(0, MAX_LINE_CHARS - 1) + "…";
    }
}
