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
        if (call == null || outcome == null || !outcome.changedPaths().isEmpty()
            || ToolResults.isError(outcome.result()) || ToolResults.isSkipped(outcome.result())) {
            return false;
        }
        if (outcome.status() != ToolExecutor.OutcomeStatus.SUCCESS
            && outcome.status() != ToolExecutor.OutcomeStatus.EMPTY) {
            return false;
        }
        if (GitDiffTool.NAME.equals(call.name())) {
            return true;
        }
        if (!ToolNames.RUN_COMMAND.equals(call.name()) || call.args() == null) {
            return false;
        }
        Object command = call.args().get("command");
        return command != null && isGitDiffCommand(String.valueOf(command));
    }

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

    static boolean isWideOrFullDiffInspection(ToolCall call, Set<String> changedFiles) {
        if (call == null) {
            return false;
        }
        if (GitDiffTool.NAME.equals(call.name())) {
            Object path = call.args() == null ? null : call.args().get("path");
            return path == null || String.valueOf(path).isBlank() || (changedFiles != null && changedFiles.size() <= 1);
        }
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

    private static boolean isWideOrFullGitDiffSegment(String segment) {
        List<String> tokens = splitOutsideQuotes(segment, false, Character::isWhitespace);
        int argStart = findGitDiffArgStart(tokens);
        return argStart >= 0 && isWideOrFullGitDiffArgs(tokens, argStart);
    }

    private static int findGitDiffArgStart(List<String> tokens) {
        int idx = 0;
        while (idx < tokens.size() && isEnvAssignment(tokens.get(idx))) {
            idx++;
        }
        if (idx >= tokens.size() || !isGitExecutable(tokens.get(idx))) {
            return -1;
        }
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

    private static boolean isWideOrFullGitDiffArgs(List<String> tokens, int start) {
        boolean hasWideContext = false;
        for (int idx = start; idx < tokens.size(); idx++) {
            String token = tokens.get(idx);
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

    private static List<String> splitCommandSegments(String command) {
        return splitOutsideQuotes(command, true,
            ch -> ch == ';' || ch == '|' || ch == '&' || ch == '\n' || ch == '\r');
    }

    private static boolean isGitDiffSegment(String segment) {
        return findGitDiffArgStart(splitOutsideQuotes(segment, false, Character::isWhitespace)) >= 0;
    }

    private static List<String> splitOutsideQuotes(String text, boolean keepQuotes, IntPredicate delimiter) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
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

    private static int consumeQuotedSegment(String text, int start, char quote, boolean keepQuotes,
        StringBuilder current) {
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : 0;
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

    private static boolean isEnvAssignment(String token) {
        int eq = token.indexOf('=');
        return eq > 0 && Character.isLetter(token.charAt(0));
    }

    private static boolean isGitExecutable(String token) {
        int slash = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        String base = (slash >= 0 ? token.substring(slash + 1) : token).toLowerCase(Locale.ROOT);
        return "git".equals(base) || "git.exe".equals(base);
    }
}
