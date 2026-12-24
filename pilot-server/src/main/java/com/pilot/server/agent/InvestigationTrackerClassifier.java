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
 * 调查追踪器的无状态工具分类与路径/命令输出归一化工具。
 */
final class InvestigationTrackerClassifier {

    private static final Pattern SEARCH_FILES_ONLY = Pattern.compile("^(.+?)\\s+\\(\\d+\\s*处匹配\\)$");
    private static final Pattern SEARCH_CONTENT_LINE = Pattern.compile("^(.+?)[:-]\\d+[:-]\\s.*$");
    private static final Pattern TRUNCATED_COMMAND_OUTPUT = Pattern.compile("(?m)^输出（[^\\n]*）:\\n");

    private InvestigationTrackerClassifier() {
    }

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

    private static String extractCommandBody(String result) {
        int outputMarker = result.indexOf("\n输出:\n");
        if (outputMarker >= 0) return result.substring(outputMarker + "\n输出:\n".length()).strip();
        if (result.startsWith("输出:\n")) return result.substring("输出:\n".length()).strip();
        Matcher truncatedHeader = TRUNCATED_COMMAND_OUTPUT.matcher(result);
        return truncatedHeader.find() ? result.substring(truncatedHeader.end()).strip() : "";
    }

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

    static String normalizePath(String raw) {
        String normalized = raw == null ? "" : raw.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }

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
