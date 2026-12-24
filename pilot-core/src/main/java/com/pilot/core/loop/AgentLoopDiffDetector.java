package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntPredicate;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.git.GitDiffTool;

/**
 * Diff 自查命令识别工具：判定工具调用是否成功查看了当前改动的 git diff 以及是否包含宽上下文或全量 diff
 */
final class AgentLoopDiffDetector {

    // 后面必须紧跟一个参数值的 git 全局选项，定位 diff 子命令时连同其值跳过
    private static final Set<String> GIT_GLOBAL_VALUE_OPTIONS =
        Set.of("-c", "-C", "--git-dir", "--work-tree", "--namespace", "--super-prefix", "--config-env");

    private AgentLoopDiffDetector() {
    }

    /**
     * 判断本次工具调用是否有效执行了代码差异复查（git_diff 工具或 shell 中的 git diff 命令）
     */
    static boolean isSuccessfulDiffInspection(ToolCall call, ToolExecutor.Outcome outcome) {
        // 本身改了文件、报错或被跳过的调用都不算有效自查（哪怕空 diff 也算查过）
        if (call == null || outcome == null || !outcome.changedPaths().isEmpty()
            || ToolResults.isError(outcome.result()) || ToolResults.isSkipped(outcome.result())) {
            return false;
        }
        if (outcome.status() != ToolExecutor.OutcomeStatus.SUCCESS
            && outcome.status() != ToolExecutor.OutcomeStatus.EMPTY) {
            return false;
        }

        // 优先认内置 git_diff 工具，其次解析 run_command 里的 shell 命令行
        if (GitDiffTool.NAME.equals(call.name())) {
            return true;
        }
        if (!ToolNames.RUN_COMMAND.equals(call.name()) || call.args() == null) {
            return false;
        }
        Object command = call.args().get("command");
        return command != null && isGitDiffCommand(String.valueOf(command));
    }

    /**
     * 判断 shell 命令串里是否包含至少一段 git diff 子命令
     */
    static boolean isGitDiffCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        for (String segment : splitCommandSegments(command)) {
            if (isGitDiffSegment(segment)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断本次 diff 自查是否看够了全量或宽上下文（避免只瞄了一行就号称做过自审）
     */
    static boolean isWideOrFullDiffInspection(ToolCall call, Set<String> changedFiles) {
        if (call == null) {
            return false;
        }
        // 内置 git_diff 没限定单文件（或总共就改了 1 个文件），就算看过全量
        if (GitDiffTool.NAME.equals(call.name())) {
            Object path = call.args() == null ? null : call.args().get("path");
            return path == null || String.valueOf(path).isBlank() || (changedFiles != null && changedFiles.size() <= 1);
        }

        // shell 里的 git diff 需要显式带 >=10 行上下文参数（-U10 / --unified=10）才算宽上下文
        if (!ToolNames.RUN_COMMAND.equals(call.name()) || call.args() == null) {
            return false;
        }
        Object rawCmd = call.args().get("command");
        if (rawCmd == null) {
            return false;
        }
        for (String segment : splitCommandSegments(String.valueOf(rawCmd))) {
            if (isWideOrFullGitDiffSegment(segment)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断单段命令是否为带宽上下文的 git diff
     */
    private static boolean isWideOrFullGitDiffSegment(String segment) {
        List<String> tokens = splitOutsideQuotes(segment, false, Character::isWhitespace);
        int argStart = findGitDiffArgStart(tokens);
        return argStart >= 0 && isWideOrFullGitDiffArgs(tokens, argStart);
    }

    /**
     * 定位 git diff 子命令后的第一个参数下标；不是 git diff 返回 -1
     */
    private static int findGitDiffArgStart(List<String> tokens) {
        // 先跳过前面的环境变量赋值（如 GIT_PAGER=cat git ...）并确认可执行文件是 git
        int idx = 0;
        while (idx < tokens.size() && isEnvAssignment(tokens.get(idx))) {
            idx++;
        }
        if (idx >= tokens.size() || !isGitExecutable(tokens.get(idx))) {
            return -1;
        }

        // 再越过 git 全局选项（像 -C <dir> 要连带跳过它的值），首个子命令必须是 diff
        idx++;
        while (idx < tokens.size()) {
            String token = tokens.get(idx);
            if (GIT_GLOBAL_VALUE_OPTIONS.contains(token)) {
                idx += 2;
            } else if (token.startsWith("-")) {
                idx++;
            } else {
                return "diff".equals(token) ? idx + 1 : -1;
            }
        }
        return -1;
    }

    /**
     * 检查 git diff 选项里是否指定了 >=10 行的上下文（-U10 / -U 10 / --unified=10）
     */
    private static boolean isWideOrFullGitDiffArgs(List<String> tokens, int start) {
        boolean hasWideContext = false;
        for (int idx = start; idx < tokens.size(); idx++) {
            String token = tokens.get(idx);
            // 遇到 "--" 后面都是路径参数了，不再当选项解析
            if ("--".equals(token)) {
                break;
            }
            if (token.startsWith("-U")) {
                String num =
                    token.length() > 2 ? token.substring(2) : (idx + 1 < tokens.size() ? tokens.get(++idx) : "");
                hasWideContext |= parsePositiveInt(num) >= 10;
            } else if (token.startsWith("--unified=")) {
                hasWideContext |= parsePositiveInt(token.substring("--unified=".length())) >= 10;
            }
        }
        return hasWideContext;
    }

    /**
     * 宽松解析整数文本，非数字返回 -1
     */
    private static int parsePositiveInt(String text) {
        if (text == null || text.isBlank()) {
            return -1;
        }
        try {
            return Integer.parseInt(text.strip());
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /**
     * 按 shell 分隔符（; | & 换行）把复合命令拆成独立子段，引号里的分隔符不拆
     */
    private static List<String> splitCommandSegments(String command) {
        return splitOutsideQuotes(command, true,
            ch -> ch == ';' || ch == '|' || ch == '&' || ch == '\n' || ch == '\r');
    }

    private static boolean isGitDiffSegment(String segment) {
        return findGitDiffArgStart(splitOutsideQuotes(segment, false, Character::isWhitespace)) >= 0;
    }

    /**
     * 在单/双引号外按指定分隔符切分文本；keepQuotes 控制结果里是否保留引号字符
     */
    private static List<String> splitOutsideQuotes(String text, boolean keepQuotes, IntPredicate delimiter) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            // 遇到引号整段吞掉，防止引号里面的空格或分号把参数切碎
            if (ch == '\'' || ch == '"') {
                appendIf(current, keepQuotes, ch);
                i = consumeQuotedSegment(text, i + 1, ch, keepQuotes, current);
                continue;
            }
            if (delimiter.test(ch)) {
                flushPart(current, parts);
                continue;
            }
            current.append(ch);
        }
        flushPart(current, parts);
        return parts;
    }

    /**
     * 从起始引号后一路读到配对结束引号，双引号内兼容 \" 和 \\ 转义
     */
    private static int consumeQuotedSegment(String text, int start, char quote, boolean keepQuotes,
        StringBuilder current) {
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : 0;
            // 双引号里支持反斜杠转义引号和反斜杠本身，单引号里全部按字面量走
            if (ch == '\\' && quote == '"' && (next == '"' || next == '\\')) {
                appendIf(current, keepQuotes, ch);
                current.append(next);
                i++;
                continue;
            }
            if (ch == quote) {
                appendIf(current, keepQuotes, ch);
                return i;
            }
            current.append(ch);
        }
        return text.length();
    }

    private static void appendIf(StringBuilder target, boolean condition, char ch) {
        if (condition) target.append(ch);
    }

    private static void flushPart(StringBuilder current, List<String> parts) {
        if (current.isEmpty()) return;
        parts.add(current.toString());
        current.setLength(0);
    }

    /**
     * 判断 token 是否是前置环境变量赋值（如 KEY=VAL）
     */
    private static boolean isEnvAssignment(String token) {
        int eq = token.indexOf('=');
        return eq > 0 && Character.isLetter(token.charAt(0));
    }

    /**
     * 兼容带路径前缀和 Windows .exe 后缀的 git 可执行文件判断
     */
    private static boolean isGitExecutable(String token) {
        int slash = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        String base = (slash >= 0 ? token.substring(slash + 1) : token).toLowerCase(Locale.ROOT);
        return "git".equals(base) || "git.exe".equals(base);
    }
}
