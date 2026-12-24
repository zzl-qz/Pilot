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

    // 从上一轮交接元数据继承死路条目，按标准键归并以便后续成功时精准自愈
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

    // 写入一条带类型与原因摘要的死路记录，走有界滑动 Map 防无限增长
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

    // 归类命令失败：命令不可用/被拦记 blocked_cmd，路径缺失记 missing_path，非验证命令连续挂记 repeated_fail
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

    // 归类非命令工具失败：工具不可用、路径缺失、以及对同一文件反复 edit/patch 失败
    static void recordNonCommandError(ToolCall call, String text, ContextPinsState state) {
        // 先判工具不可用和路径不存在这两类明确硬伤
        if (text.startsWith("ERROR: 未知工具 ") || text.contains("当前不可用：")) {
            addDeadEnd(state.getDeadEnds(), "unavailable_tool", call.name(), briefReason(text));
            return;
        }
        if (isMissingPathError(text)) {
            addDeadEnd(state.getDeadEnds(), "missing_path", missingPathTarget(call, text), briefReason(text));
            return;
        }

        // 其余只盯 edit_file/apply_patch：同一文件连挂两次或触发自纠偏提示就拉黑，逼模型先重读文件再改
        if (!ToolNames.EDIT_FILE.equals(call.name()) && !ToolNames.APPLY_PATCH.equals(call.name())) return;
        String targetPath = editTargetPath(call);
        String target = call.name() + (targetPath.isEmpty() ? "" : " " + targetPath);
        String repeatKey = deadEndKey("repeated_fail", target);
        int count = state.getRepeatFailureCounts().merge(repeatKey, 1, Integer::sum);
        if (count >= REPEATED_FAILURE_THRESHOLD || text.contains("[自纠偏提示]")) {
            addDeadEnd(state.getDeadEnds(), "repeated_fail", target, briefReason(text));
        }
    }

    // 命令一旦跑通，清掉它之前留下的拦截、拒绝和重复失败记录
    static void healCommandDeadEnds(ContextPinsState state, String rawCmd) {
        state.getDeadEnds().remove(deadEndKey("blocked_cmd", rawCmd));
        state.getDeadEnds().remove(deadEndKey("denied", rawCmd));
        String repeatKey = deadEndKey("repeated_fail", rawCmd);
        state.getDeadEnds().remove(repeatKey);
        state.getRepeatFailureCounts().remove(repeatKey);
    }

    // 工具恢复可用后移除不可用标记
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

    // 写文件成功后自愈该路径的缺失记录，以及所有写工具对应的拒绝和重复失败计数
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

    // 抽一条简洁报错原因：跳过“任务ID/工作目录”头行，去掉 ERROR: 前缀并压成 60 字单行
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

    // 规范化后按长度上限截取展示用目标文本
    private static String clipDeadEndTarget(String raw) {
        return ContextPinsState.summarizeCommand(ContextPinsState.normalizeDeadEndTarget(raw),
            MAX_DEAD_END_TARGET_CHARS);
    }

    // 判断命令是否属于“根本找不到/没权限/被沙箱拦截”，和普通业务非零退出区分开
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

    // 匹配常见的文件/目录不存在或二进制不可读报错前缀
    private static boolean isMissingPathError(String text) {
        return text.startsWith("ERROR: 文件不存在:") || text.startsWith("ERROR: 不是普通文件:")
            || text.startsWith("ERROR: 二进制文件，无法读取:") || text.startsWith("ERROR: workdir 不是现有目录：")
            || text.startsWith("ERROR: cd 目标不是现有目录：");
    }

    // 定位真正缺失的路径：优先读报错正文里指出的路径，读不到再兜底取工具参数
    private static String missingPathTarget(ToolCall call, String text) {
        // 先从 ERROR: 之后的消息体提取精确报错目标，避免 cd nonexistent 误取合法 workdir
        String fromBody = extractPathFromErrorBody(text);
        if (!fromBody.isEmpty()) return fromBody;
        String fromArgs = extractPathFromCallArgs(call);
        return !fromArgs.isEmpty() ? fromArgs : ToolCallPaths.describe(call);
    }

    // 截取报错首行冒号后面的具体路径文本
    private static String extractPathFromErrorBody(String text) {
        String body = text.startsWith("ERROR:") ? text.substring("ERROR:".length()).strip() : text;
        int colon = firstColon(body);
        if (colon < 0 || colon + 1 >= body.length()) return "";
        String tail = body.substring(colon + 1).strip();
        int newline = tail.indexOf('\n');
        return (newline >= 0 ? tail.substring(0, newline) : tail).strip();
    }

    // 按 path -> source -> workdir 顺序从工具调用参数里兜底捞路径
    private static String extractPathFromCallArgs(ToolCall call) {
        if (call.args() == null) return "";
        for (String key : List.of("path", "source", "workdir")) {
            if (call.args().get(key) instanceof String value && !value.isBlank()) return value.strip();
        }
        return "";
    }

    // 找文本中最早出现的中英文冒号位置
    private static int firstColon(String text) {
        int ascii = text.indexOf(':');
        int cn = text.indexOf('：');
        if (ascii >= 0 && cn >= 0) return Math.min(ascii, cn);
        return Math.max(ascii, cn);
    }

    // 提取 edit_file / apply_patch 正在改的目标文件路径（补丁模式取首文件）
    private static String editTargetPath(ToolCall call) {
        if (call.args() == null) return "";
        if (call.args().get("path") instanceof String path && !path.isBlank()) return path.strip();
        if (!(call.args().get("patch") instanceof String patch)) return "";
        List<String> paths = ToolPaths.fromPatch(patch);
        return paths.isEmpty() ? "" : paths.getFirst();
    }
}
