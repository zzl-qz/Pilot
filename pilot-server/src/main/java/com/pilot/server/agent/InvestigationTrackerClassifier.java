package com.pilot.server.agent;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;

/**
 * 区分查询、修改和验证，去掉每次都会变的进程号等文字，再判断这次查询有没有新内容。
 */
final class InvestigationTrackerClassifier {

    private static final Pattern SEARCH_FILES_ONLY = Pattern.compile("^(.+?)\\s+\\(\\d+\\s*处匹配\\)$");
    private static final Pattern SEARCH_CONTENT_LINE = Pattern.compile("^(.+?)[:-]\\d+[:-]\\s.*$");
    private static final Pattern TRUNCATED_COMMAND_OUTPUT = Pattern.compile("(?m)^输出（[^\\n]*）:\\n");

    private InvestigationTrackerClassifier() {
    }

    /** 暂存文件和本地运行配置不代表项目功能向前推进了。 */
    static boolean isTemporaryPath(String raw) {
        if (VerificationCheck.scratchToken(raw) != null || VerificationCheck.isLocalRuntimeConfigPath(raw)) {
            return true;
        }
        String path = normalizePath(raw);
        for (String part : path.split("/")) {
            String name = part.toLowerCase(Locale.ROOT);
            if (name.equals(".analysis") || name.equals(".pilot") || name.startsWith("tmp-") || name.endsWith(".tmp")) {
                return true;
            }
        }
        return false;
    }

    /** 这里只挑纯查询命令，测试、格式检查和产物验证另算。 */
    static boolean isReadOnlyCommand(ToolCall call, ToolExecutor.Outcome outcome) {
        if (!ToolNames.RUN_COMMAND.equals(call.name()) || outcome.status() == ToolExecutor.OutcomeStatus.RUNNING
            || !outcome.changedPaths().isEmpty()) {
            return false;
        }
        if (hasVerificationOrArtifactCheck(outcome.checks())) return false;
        if (!outcome.checks().isEmpty()) return true;
        String rawCommand = arg(call, "command");
        VerificationCheck.Kind kind = VerificationCheck.classifyCommand(rawCommand);
        return !kind.qualifies() && kind != VerificationCheck.Kind.FORMAT_CHECK
            && !isArtifactVerificationCommand(rawCommand);
    }

    static boolean isFailureOutcome(String result, ToolExecutor.Outcome outcome) {
        return result.startsWith("ERROR:") || outcome.status() == ToolExecutor.OutcomeStatus.PERMANENT_FAILURE
            || outcome.status() == ToolExecutor.OutcomeStatus.TRANSIENT_FAILURE
            || outcome.status() == ToolExecutor.OutcomeStatus.DENIED
            || outcome.status() == ToolExecutor.OutcomeStatus.SKIPPED;
    }

    /** 剥离 RunCommandTool 每次运行都会变化的任务ID、PID、耗时与日志指针，只保留稳定正文或头字段用于重复判定。 */
    static String normalizeCommandOutput(String result) {
        if (result.isEmpty()) return "";
        String body = extractCommandBody(result);
        if (!body.isEmpty()) return body;
        // 找不到单独的输出段时，去掉每次执行都会变化的进程号、耗时等信息。
        StringBuilder stable = new StringBuilder();
        for (String line : result.lines().toList()) {
            String trimmed = line.strip();
            if (trimmed.startsWith("任务ID:") || trimmed.startsWith("PID:") || trimmed.startsWith("耗时:")
                || trimmed.startsWith("日志: command_logs(")) {
                continue;
            }
            if (!stable.isEmpty()) stable.append('\n');
            stable.append(trimmed);
        }
        return stable.toString();
    }

    /** 兼容完整输出和只保留部分日志的命令结果。 */
    private static String extractCommandBody(String result) {
        int outputMarker = result.indexOf("\n输出:\n");
        if (outputMarker >= 0) return result.substring(outputMarker + "\n输出:\n".length()).strip();
        if (result.startsWith("输出:\n")) return result.substring("输出:\n".length()).strip();
        Matcher truncatedHeader = TRUNCATED_COMMAND_OUTPUT.matcher(result);
        return truncatedHeader.find() ? result.substring(truncatedHeader.end()).strip() : "";
    }

    /** 搜索可能只列文件名，也可能带行号和命中内容，两种格式都要取到路径。 */
    static String extractSearchPath(String line) {
        Matcher filesOnly = SEARCH_FILES_ONLY.matcher(line);
        if (filesOnly.matches()) {
            return filesOnly.group(1);
        }
        Matcher content = SEARCH_CONTENT_LINE.matcher(line);
        if (content.matches()) {
            return content.group(1);
        }
        return null;
    }

    /** 只看最后一段有没有扩展名，避免把带点的目录名也当成文件。 */
    static boolean looksLikeFile(String path) {
        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = base.lastIndexOf('.');
        return dot > 0 && dot < base.length() - 1;
    }

    static String shortName(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    static String arg(ToolCall call, String key) {
        if (call.args() == null) {
            return "";
        }
        return Objects.toString(call.args().get(key), "").strip();
    }

    /** 用同一种斜杠记录相对路径，开头多写的 ./ 不算另一个文件。 */
    static String normalizePath(String raw) {
        String normalized = raw == null ? "" : raw.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }

    /** 除了常规测试，检查产物是否符合要求也算验证，不能当成普通搜索。 */
    private static boolean hasVerificationOrArtifactCheck(List<String> checks) {
        for (String check : checks) {
            VerificationCheck.Kind kind = VerificationCheck.classifySummary(check);
            if (kind.qualifies() || kind == VerificationCheck.Kind.FORMAT_CHECK
                || isArtifactVerificationSummary(check)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isArtifactVerificationSummary(String check) {
        for (String ref : VerificationCheck.extractReferencedPaths(check)) {
            if (VerificationCheck.isPassingArtifactCheck(check, ref)
                || VerificationCheck.isFailingArtifactCheck(check, ref)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isArtifactVerificationCommand(String command) {
        for (String ref : VerificationCheck.extractReferencedPaths(command)) {
            if (VerificationCheck.isPassingArtifactCheck(command, 0, ref)) {
                return true;
            }
        }
        return false;
    }
}
