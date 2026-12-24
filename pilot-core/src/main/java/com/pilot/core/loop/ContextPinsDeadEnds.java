package com.pilot.core.loop;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ToolPaths;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.Texts;

/**
 * 失败死路黑名单追踪与自愈工具：负责识别权限拒绝、不可用工具、缺失命令/路径及重复编辑失败，
 * 并在后续命令、读文件或写文件成功时精准自愈对应条目
 */
final class ContextPinsDeadEnds {

    private static final int MAX_DEAD_END_TARGET_CHARS = 72; // 死路目标展示上限
    private static final int MAX_DEAD_END_CHARS = 140; // 单条死路记录最大长度
    private static final int REPEATED_FAILURE_THRESHOLD = 2; // 触发重复失败死路的最小次数

    private static final Pattern MISSING_EXECUTABLE = Pattern.compile(
        "(?i)(?:CreateProcess error=2|Cannot run program|command not found|不是内部或外部命令|CommandNotFoundException)");
    private static final Pattern SHELL_MISSING_COMMAND = Pattern.compile("(?i)(?:不是内部或外部命令|CommandNotFoundException)");
    private static final Pattern DEAD_END_ENTRY =
        Pattern.compile("^(denied|unavailable_tool|blocked_cmd|missing_path|repeated_fail):\\s+(.+?)\\s+—\\s+(.+)$");
    private static final List<String> WRITE_TOOLS = List.of(ToolNames.EDIT_FILE, ToolNames.CREATE_FILE,
        ToolNames.DELETE_FILE, ToolNames.APPLY_PATCH, ToolNames.MOVE_FILE);

    private ContextPinsDeadEnds() {
    }

    static void inheritDeadEnd(String raw, LinkedHashMap<String, String> deadEnds) {
        String clean = Texts.oneLine(raw, MAX_DEAD_END_CHARS);
        if (clean.isEmpty()) {
            return;
        }
        Matcher matcher = DEAD_END_ENTRY.matcher(clean);
        String key = matcher.matches() ? deadEndKey(matcher.group(1), matcher.group(2))
            : "raw:" + ContextPinsState.normalizeKey(clean);
        ContextPinsState.putBoundedMap(deadEnds, key, clean, ContextPinsState.MAX_DEAD_ENDS);
    }

    static void addDeadEnd(LinkedHashMap<String, String> deadEnds, String kind, String target, String reason) {
        String cleanTarget = clipDeadEndTarget(target);
        if (cleanTarget.isEmpty()) {
            return;
        }
        String cleanReason = Texts.oneLine(reason, 60);
        String entry = Texts.oneLine(kind + ": " + cleanTarget + " — " + (cleanReason.isEmpty() ? "已失败" : cleanReason),
            MAX_DEAD_END_CHARS);
        ContextPinsState.putBoundedMap(deadEnds, deadEndKey(kind, target), entry, ContextPinsState.MAX_DEAD_ENDS);
    }

    static void recordCommandFailure(ToolCall call, String rawCmd, String text, String header, Integer exitCode,
        boolean qualifyingCommand, ContextPinsState state) {
        if (isBlockedOrMissingCommand(text, header, exitCode, qualifyingCommand)) {
            String target = rawCmd.isEmpty() ? ToolCallPaths.describe(call) : rawCmd;
            addDeadEnd(state.getDeadEnds(), "blocked_cmd", target, briefReason(text));
        } else if (isMissingPathError(text)) {
            addDeadEnd(state.getDeadEnds(), "missing_path", missingPathTarget(call, text), briefReason(text));
        } else if (!qualifyingCommand && !rawCmd.isEmpty()) {
            String repeatKey = deadEndKey("repeated_fail", rawCmd);
            int count = state.getRepeatFailureCounts().merge(repeatKey, 1, Integer::sum);
            if (count >= REPEATED_FAILURE_THRESHOLD) {
                addDeadEnd(state.getDeadEnds(), "repeated_fail", rawCmd, briefReason(text));
            }
        }
    }

    static void recordNonCommandError(ToolCall call, String text, ContextPinsState state) {
        if (text.startsWith("ERROR: 未知工具 ") || text.contains("当前不可用：")) {
            addDeadEnd(state.getDeadEnds(), "unavailable_tool", call.name(), briefReason(text));
            return;
        }
        if (isMissingPathError(text)) {
            addDeadEnd(state.getDeadEnds(), "missing_path", missingPathTarget(call, text), briefReason(text));
            return;
        }
        if (!ToolNames.EDIT_FILE.equals(call.name()) && !ToolNames.APPLY_PATCH.equals(call.name())) return;
        String targetPath = editTargetPath(call);
        String target = call.name() + (targetPath.isEmpty() ? "" : " " + targetPath);
        String repeatKey = deadEndKey("repeated_fail", target);
        int count = state.getRepeatFailureCounts().merge(repeatKey, 1, Integer::sum);
        if (count >= REPEATED_FAILURE_THRESHOLD || text.contains("[自纠偏提示]")) {
            addDeadEnd(state.getDeadEnds(), "repeated_fail", target, briefReason(text));
        }
    }

    static void healCommandDeadEnds(ContextPinsState state, String rawCmd) {
        state.getDeadEnds().remove(deadEndKey("blocked_cmd", rawCmd));
        state.getDeadEnds().remove(deadEndKey("denied", rawCmd));
        String repeatKey = deadEndKey("repeated_fail", rawCmd);
        state.getDeadEnds().remove(repeatKey);
        state.getRepeatFailureCounts().remove(repeatKey);
    }

    static void healUnavailableTool(ContextPinsState state, String toolName) {
        state.getDeadEnds().remove(deadEndKey("unavailable_tool", toolName));
    }

    /** 只读成功仅自愈缺失路径与只读拒绝，绝不误清写工具的权限拒绝 */
    static void healReadPathDeadEnds(ContextPinsState state, String path) {
        if (path == null || path.isBlank()) {
            return;
        }
        state.getDeadEnds().remove(deadEndKey("missing_path", path));
        state.getDeadEnds().remove(deadEndKey("denied", ToolNames.READ_FILE + " " + path));
    }

    static void healWritePathDeadEnds(ContextPinsState state, String path) {
        if (path == null || path.isBlank()) {
            return;
        }
        state.getDeadEnds().remove(deadEndKey("missing_path", path));
        for (String tool : WRITE_TOOLS) {
            String target = tool + " " + path;
            state.getDeadEnds().remove(deadEndKey("denied", target));
            String repeatKey = deadEndKey("repeated_fail", target);
            state.getDeadEnds().remove(repeatKey);
            state.getRepeatFailureCounts().remove(repeatKey);
        }
    }

    static String briefReason(String text) {
        String firstLine = ToolOutputPresenter.normalizeLineEndings(text).lines().map(String::strip)
            .filter(line -> !line.isEmpty() && !line.startsWith("任务ID:") && !line.startsWith("工作目录:")).findFirst()
            .orElse("");
        if (firstLine.startsWith("ERROR:")) {
            firstLine = firstLine.substring("ERROR:".length()).strip();
        }
        return Texts.oneLine(firstLine, 60);
    }

    /** 写入、继承与自愈共用的唯一规范化键入口，统一路径前缀、分隔符与长度裁剪 */
    private static String deadEndKey(String kind, String rawTarget) {
        String normalized = ContextPinsState.normalizeDeadEndTarget(rawTarget);
        if (normalized.isEmpty()) {
            return "";
        }
        return kind + ":" + clipDeadEndTarget(normalized).toLowerCase(Locale.ROOT);
    }

    private static String clipDeadEndTarget(String raw) {
        return ContextPinsState.summarizeCommand(ContextPinsState.normalizeDeadEndTarget(raw),
            MAX_DEAD_END_TARGET_CHARS);
    }

    private static boolean isBlockedOrMissingCommand(String text, String header, Integer exitCode,
        boolean qualifyingCommand) {
        if (exitCode != null && (exitCode == 127 || exitCode == 126)) {
            return true;
        }
        if (text.startsWith("ERROR: 无法启动命令") || text.startsWith("ERROR: 只读任务不允许")
            || text.startsWith("ERROR: 当前运行环境不支持") || text.startsWith("ERROR: 该命令需要临时脱离 OS 沙箱")) {
            return true;
        }
        boolean failed = ToolResults.isError(text) || (exitCode != null && exitCode != 0);
        if (!failed) {
            return false;
        }
        if (MISSING_EXECUTABLE.matcher(header).find()) {
            return true;
        }
        String sample = text.length() <= 1_200 ? text : text.substring(0, 1_200);
        // 合格验证命令普通非零退出时，避免测试断言日志里的常见英文报错误封测试命令
        if (qualifyingCommand) {
            return SHELL_MISSING_COMMAND.matcher(sample).find();
        }
        return MISSING_EXECUTABLE.matcher(sample).find();
    }

    private static boolean isMissingPathError(String text) {
        return text.startsWith("ERROR: 文件不存在:") || text.startsWith("ERROR: 不是普通文件:")
            || text.startsWith("ERROR: 二进制文件，无法读取:") || text.startsWith("ERROR: workdir 不是现有目录：")
            || text.startsWith("ERROR: cd 目标不是现有目录：");
    }

    private static String missingPathTarget(ToolCall call, String text) {
        // 先从 ERROR: 之后的消息体提取精确报错目标，避免 cd nonexistent 误取合法 workdir
        String fromBody = extractPathFromErrorBody(text);
        if (!fromBody.isEmpty()) return fromBody;
        String fromArgs = extractPathFromCallArgs(call);
        return !fromArgs.isEmpty() ? fromArgs : ToolCallPaths.describe(call);
    }

    private static String extractPathFromErrorBody(String text) {
        String body = text.startsWith("ERROR:") ? text.substring("ERROR:".length()).strip() : text;
        int colon = firstColon(body);
        if (colon < 0 || colon + 1 >= body.length()) return "";
        String tail = body.substring(colon + 1).strip();
        int newline = tail.indexOf('\n');
        return (newline >= 0 ? tail.substring(0, newline) : tail).strip();
    }

    private static String extractPathFromCallArgs(ToolCall call) {
        if (call.args() == null) return "";
        for (String key : List.of("path", "source", "workdir")) {
            if (call.args().get(key) instanceof String value && !value.isBlank()) return value.strip();
        }
        return "";
    }

    private static int firstColon(String text) {
        int ascii = text.indexOf(':');
        int cn = text.indexOf('：');
        if (ascii >= 0 && cn >= 0) return Math.min(ascii, cn);
        return Math.max(ascii, cn);
    }

    private static String editTargetPath(ToolCall call) {
        if (call.args() == null) return "";
        if (call.args().get("path") instanceof String path && !path.isBlank()) return path.strip();
        if (!(call.args().get("patch") instanceof String patch)) return "";
        List<String> paths = ToolPaths.fromPatch(patch);
        return paths.isEmpty() ? "" : paths.getFirst();
    }
}
