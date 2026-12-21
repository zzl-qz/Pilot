package com.pilot.core.loop;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;

/**
 * 单次采样可见的运行时控制提示。它不进入 messages，因此不会伪装成用户意图，
 * checkpoint 与最终 conversation 也不会把它永久保存下来。
 */
final class RuntimeGuidance {
    private final LinkedHashSet<String> pending = new LinkedHashSet<>();

    void add(String value) {
        if (value != null && !value.isBlank()) {
            pending.add(value.strip());
        }
    }

    /** 注入精简的两行 {@code <system-update>} 控制提示，避免冗长说教挤占上下文。 */
    void addSystemUpdate(String line1, String line2) {
        String first = line1 == null ? "" : line1.strip();
        String second = line2 == null ? "" : line2.strip();
        if (first.isEmpty() && second.isEmpty()) {
            return;
        }
        String body = second.isEmpty() ? first : (first.isEmpty() ? second : first + "\n" + second);
        add("<system-update>\n" + body + "\n</system-update>");
    }

    /** 将运行态反模式提示以两行 {@code <system-update>} 挂接到本轮尾部，绝不改写首条 system 前缀。 */
    void addAntiPatternAlert(AntiPatternTracker.AntiPatternAlert alert) {
        if (alert != null) {
            addSystemUpdate(alert.line1(), alert.line2());
        }
    }

    void clear() {
        pending.clear();
    }

    String render(String policyGuidance) {
        String local = pending.isEmpty() ? null : String.join("\n\n", pending);
        return merge(local, policyGuidance);
    }

    static String merge(String first, String second) {
        boolean hasFirst = first != null && !first.isBlank();
        boolean hasSecond = second != null && !second.isBlank();
        if (!hasFirst) {
            return hasSecond ? second.strip() : null;
        }
        if (!hasSecond) {
            return first.strip();
        }
        String left = first.strip();
        String right = second.strip();
        return left.equals(right) || left.contains(right) ? left : left + "\n\n" + right;
    }

    private static final List<String> COMMAND_HEADER_PREFIXES =
        List.of("隔离：", "隔离:", "退出码：", "退出码:", "耗时：", "耗时:", "工作目录：", "工作目录:", "命令：", "命令:");

    private static final Pattern EXTERNAL_BLOCKER_TEXT = Pattern.compile(
        "(?i)(?:permission\\s+denied|operation\\s+not\\s+permitted|read-only\\s+file\\s+system|access\\s+is\\s+denied"
            + "|sandbox(?:[-\\s]+(?:denied|blocked|violation|rejected|error|failed)|_denied)"
            + "|seatbelt[-\\s]+(?:denied|blocked|violation|error|failed)"
            + "|sandbox-exec:[^\\n]*(?:denied|operation\\s+not\\s+permitted|not\\s+permitted|failed)"
            + "|\\b(?:eacces|eperm|erofs|econnrefused|enotfound|etimedout)\\b"
            + "|command\\s+not\\s+found|not\\s+recognized\\s+as\\s+an\\s+internal\\s+or\\s+external\\s+command"
            + "|executable\\s+file\\s+not\\s+found|connection\\s+refused|could\\s+not\\s+resolve\\s+host"
            + "|name\\s+or\\s+service\\s+not\\s+known|network\\s+is\\s+unreachable|certificate\\s+verify\\s+failed"
            + "|401\\s+unauthorized|403\\s+forbidden|权限拒绝|权限不足|用户拒绝|沙箱拒绝|沙箱限制|沙箱未能建立|严格沙箱模式"
            + "|只读文件系统|找不到命令|未安装|无网络|网络不可用|缺少凭据|缺少密钥)");

    /** 判定单次工具执行是否遇到了真实的权限、沙箱、缺失环境或网络等外部阻塞（区别于普通编译/单测/补丁错误）。 */
    static boolean isExternalBlocker(ToolExecutor.Outcome outcome) {
        if (outcome == null) {
            return false;
        }
        String raw = outcome.result() == null ? "" : outcome.result();
        if (outcome.status() == ToolExecutor.OutcomeStatus.DENIED || ToolResults.isDenied(raw)
            || ToolResults.isNestedSandboxFailure(raw)) {
            return true;
        }
        boolean failed = ToolResults.isError(raw) || outcome.status() == ToolExecutor.OutcomeStatus.PERMANENT_FAILURE
            || outcome.status() == ToolExecutor.OutcomeStatus.TRANSIENT_FAILURE;
        return failed && isExternalBlockerText(raw);
    }

    static boolean isExternalBlockerText(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String sanitized = stripCommandHeaderLines(text);
        return !sanitized.isBlank() && EXTERNAL_BLOCKER_TEXT.matcher(sanitized).find();
    }

    /** 剥离 Pilot 命令工具写入的结构化状态头（如 macOS Seatbelt 隔离横幅与退出码），避免普通单测失败误触发外部阻塞。 */
    private static String stripCommandHeaderLines(String text) {
        StringBuilder filtered = new StringBuilder(text.length());
        boolean inCommandOutput = false;
        int start = 0;
        while (start <= text.length()) {
            int nl = text.indexOf('\n', start);
            String line = nl < 0 ? text.substring(start) : text.substring(start, nl);
            String trimmed = line.strip();
            if (!inCommandOutput && ("输出:".equals(trimmed) || "输出：".equals(trimmed))) {
                inCommandOutput = true;
            }
            if (inCommandOutput || !isCommandHeaderLine(trimmed)) {
                if (!filtered.isEmpty()) {
                    filtered.append('\n');
                }
                filtered.append(line);
            }
            if (nl < 0) {
                break;
            }
            start = nl + 1;
        }
        return filtered.toString();
    }

    private static boolean isCommandHeaderLine(String trimmed) {
        if (trimmed.isEmpty()) {
            return false;
        }
        if ((trimmed.startsWith("隔离：") || trimmed.startsWith("隔离:"))
            && (trimmed.contains("命令未启动") || trimmed.contains("严格沙箱模式下拒绝"))) {
            return false;
        }
        for (String prefix : COMMAND_HEADER_PREFIXES) {
            if (trimmed.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 3-Strike 同错误熔断引导器：同一非验证工具错误签名连续出现 3 次时，
     * 注入精简 2 行 {@code <system-update>} 提醒停手重读原始错误并调整排查或实现思路。
     * （构建/测试验证失败连击统一交由 {@link VerificationLoopTracker} 单一状态机追踪，避免双重催办冲突。）
     */
    static final class FailureCircuitBreaker {
        static final int STRIKE_THRESHOLD = 3;
        private static final Pattern TRANSIENT_TOKENS = Pattern.compile(
            "(?i)\\b\\d+(?:\\.\\d+)?\\s*(?:ms|s|sec|seconds?)\\b|:\\d+(?::\\d+)?\\b|\\b(?:0x)?[0-9a-f]{8,}\\b");

        record StrikeAlert(String signature, String detail, int count, boolean externalBlocker) {
            StrikeAlert(String signature, String detail, int count) {
                this(signature, detail, count, false);
            }

            String line1() {
                return "同一错误已连续失败 " + count + " 次（" + Texts.oneLine(detail, 100) + "）：立即停止重复相同修改，重新通读原始错误与日志定位根因。";
            }

            String line2() {
                if (externalBlocker) {
                    return "该错误涉及权限、沙箱或外部环境限制：请改用可用的替代路径，若确无可行替代再向用户说明具体阻塞点。";
                }
                return "请重读相关源码、核对类型与调用方约束并切换排查或实现思路，避免沿用同一无效改法。";
            }
        }

        private String lastToolSignature = "";
        private int toolErrorStreak;

        void reset() {
            lastToolSignature = "";
            toolErrorStreak = 0;
        }

        Optional<StrikeAlert> observeBatch(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes) {
            if (outcomes == null || outcomes.isEmpty()) {
                return Optional.empty();
            }
            StrikeAlert triggered = null;
            for (int i = 0; i < outcomes.size(); i++) {
                ToolExecutor.Outcome outcome = outcomes.get(i);
                if (outcome == null || ToolResults.isSkipped(outcome.result())
                    || outcome.status() == ToolExecutor.OutcomeStatus.RUNNING
                    || hasQualifyingVerificationCheck(outcome)) {
                    continue;
                }
                String toolName = calls != null && i < calls.size() && calls.get(i) != null ? calls.get(i).name()
                    : outcome.toolName();
                Optional<StrikeAlert> toolAlert = observeToolError(toolName, outcome);
                if (toolAlert.isPresent()) {
                    triggered = toolAlert.get();
                }
            }
            return Optional.ofNullable(triggered);
        }

        private static boolean hasQualifyingVerificationCheck(ToolExecutor.Outcome outcome) {
            return outcome.checks().stream().anyMatch(check -> check != null && !check.contains("→ STALE")
                && VerificationCheck.classifyCommand(check).qualifies());
        }

        private Optional<StrikeAlert> observeToolError(String toolName, ToolExecutor.Outcome outcome) {
            String raw = outcome.result() == null ? "" : outcome.result().strip();
            if (!ToolResults.isError(raw)) {
                if (toolName != null && lastToolSignature.startsWith(toolName + ":")) {
                    lastToolSignature = "";
                    toolErrorStreak = 0;
                }
                return Optional.empty();
            }
            String headline = firstErrorLine(raw, toolName == null ? "tool error" : toolName + " failed");
            String norm = normalizeText(headline);
            String sig = (toolName == null ? "tool" : toolName) + ":" + shortHash(norm);
            if (sig.equals(lastToolSignature)) {
                toolErrorStreak++;
            } else {
                lastToolSignature = sig;
                toolErrorStreak = 1;
            }
            if (toolErrorStreak >= STRIKE_THRESHOLD && toolErrorStreak % STRIKE_THRESHOLD == 0) {
                return Optional.of(new StrikeAlert(sig, headline, toolErrorStreak, isExternalBlocker(outcome)));
            }
            return Optional.empty();
        }

        private static String firstErrorLine(String raw, String fallback) {
            if (raw != null && !raw.isBlank()) {
                for (String line : raw.lines().toList()) {
                    String trimmed = line.strip();
                    if (!trimmed.isEmpty() && !trimmed.startsWith("[结构化错误分析") && !trimmed.startsWith("自修正指引")) {
                        return trimmed;
                    }
                }
            }
            return fallback == null ? "未知错误" : fallback;
        }

        private static String normalizeText(String text) {
            String cleaned = text == null ? "" : TRANSIENT_TOKENS.matcher(text).replaceAll("#");
            return cleaned.replace('\\', '/').replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
        }

        private static String shortHash(String text) {
            return Sha256.hex(text).substring(0, 12);
        }
    }

    /**
     * 同轮运行态 OS 沙箱拒绝追踪器：按归一化 {@code (workdir, trimmedCommand)} 记录本轮已确认命中
     * {@code [SANDBOX_DENIED]} 的沙箱命令及其 {@code resource=} 原因与换路建议。
     * 仅追踪真实 {@code [SANDBOX_DENIED]}，绝不拦截普通编译/单测失败；新 run、文件修改或命令参数变更即自动放行。
     */
    static final class SandboxDenialTracker {
        static final String SHORT_CIRCUIT_MARKER = "[SANDBOX_DENIED_SHORT_CIRCUIT]";
        private static final Pattern SANDBOX_DENIED_RESOURCE =
            Pattern.compile("\\[SANDBOX_DENIED\\]\\s+resource=([A-Za-z0-9._-]+)");
        private static final Pattern FRONTEND_CACHE_CMD = Pattern.compile(
            "(?i)(?:^|[\\s/\\\\\"'=:-])(?:tsc|typecheck|type-check|lint|eslint|biome|build|vite|vitest|jest)(?:$|[\\s/\\\\\"'=:-])");
        private static final Pattern NON_FRONTEND_BUILD_TOOL = Pattern.compile(
            "(?i)(?:^|[\\s/\\\\\"'=:-])(?:mvn|mvnw|gradle|gradlew|cargo|pip|pytest|poetry)(?:$|[\\s/\\\\\"'=:-])");
        private static final Pattern FRONTEND_CACHE_HEADER =
            Pattern.compile("(?i)(?:tsbuildinfo|node_modules[/\\\\]\\.(?:cache|tmp|vite|jest)|\\.eslintcache)");
        private static final String DEFAULT_FRONTEND_CACHE_HINT =
            "沙箱禁止写入外部缓存软链；请改用 --incremental false（如 ./node_modules/.bin/tsc --noEmit --incremental false）或将缓存/临时目录指向工作区内，不要重复原命令。";
        private static final String DEFAULT_GENERIC_HINT = "请改用替代参数或工作区内路径，切勿原样重试。";

        record CommandKey(String workdir, String command) {
        }

        record DenialRecord(String resource, String rerouteHint, String suggestion) {
        }

        private final Map<CommandKey, DenialRecord> denied = new ConcurrentHashMap<>();

        static boolean isShortCircuited(String result) {
            return result != null && result.contains(SHORT_CIRCUIT_MARKER);
        }

        void reset() {
            denied.clear();
        }

        Optional<String> checkShortCircuit(ToolCall call) {
            CommandKey key = keyOf(call);
            if (key == null) {
                return Optional.empty();
            }
            DenialRecord record = denied.get(key);
            return record == null ? Optional.empty() : Optional.of(formatShortCircuit(key, record));
        }

        void observe(ToolCall call, String primaryResult, List<String> changedPaths, boolean succeeded, boolean blocked,
            boolean shortCircuited) {
            if (changedPaths != null && !changedPaths.isEmpty() && succeeded && !blocked) {
                denied.clear();
                return;
            }
            if (shortCircuited || blocked) {
                return;
            }
            CommandKey key = keyOf(call);
            if (key == null) {
                return;
            }
            DenialRecord extracted = extractDenial(primaryResult, key.command());
            if (extracted == null) {
                if (succeeded) {
                    denied.remove(key);
                }
                return;
            }
            denied.put(key, extracted);
        }

        static CommandKey keyOf(ToolCall call) {
            if (call == null || !ToolNames.RUN_COMMAND.equals(call.name()) || call.args() == null) {
                return null;
            }
            Map<String, Object> args = call.args();
            if (Boolean.TRUE.equals(args.get("unsandboxed"))) {
                return null;
            }
            if (args.get("sandboxMode") instanceof String mode && !mode.isBlank()
                && !"sandboxed".equalsIgnoreCase(mode.strip())) {
                return null;
            }
            if (!(args.get("command") instanceof String rawCmd) || rawCmd.isBlank()) {
                return null;
            }
            return new CommandKey(normalizeWorkdir(args.get("workdir")), rawCmd.strip());
        }

        private static String normalizeWorkdir(Object rawWorkdir) {
            if (!(rawWorkdir instanceof String dir) || dir.isBlank()) {
                return "";
            }
            String normalized = dir.strip().replace('\\', '/');
            while (normalized.startsWith("./")) {
                normalized = normalized.substring(2);
            }
            while (normalized.endsWith("/") && normalized.length() > 1) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            return ".".equals(normalized) ? "" : normalized;
        }

        private static DenialRecord extractDenial(String result, String command) {
            String header = trustedHeader(result);
            Matcher matcher = SANDBOX_DENIED_RESOURCE.matcher(header);
            if (!matcher.find()) {
                return null;
            }
            String resource = matcher.group(1);
            String rerouteHint = "";
            String suggestion = "";
            for (String line : header.lines().toList()) {
                String trimmed = line.strip();
                if (rerouteHint.isEmpty() && (trimmed.startsWith("提示：") || trimmed.startsWith("提示:"))) {
                    rerouteHint = trimmed.substring(3).strip();
                } else if (suggestion.isEmpty() && (trimmed.startsWith("建议：") || trimmed.startsWith("建议:"))) {
                    suggestion = trimmed.substring(3).strip();
                }
            }
            if (rerouteHint.isEmpty()) {
                rerouteHint = fallbackRerouteHint(resource, command, header);
            }
            return new DenialRecord(resource, rerouteHint, suggestion);
        }

        private static String trustedHeader(String result) {
            if (result == null || result.isEmpty()) {
                return "";
            }
            int plainOut = result.indexOf("\n输出:\n");
            int sizedOut = result.indexOf("\n输出（");
            int cut = plainOut >= 0 && sizedOut >= 0 ? Math.min(plainOut, sizedOut) : Math.max(plainOut, sizedOut);
            return cut >= 0 ? result.substring(0, cut) : result;
        }

        private static String fallbackRerouteHint(String resource, String command, String header) {
            if ("host-cache".equals(resource) && (FRONTEND_CACHE_HEADER.matcher(header).find()
                || (!NON_FRONTEND_BUILD_TOOL.matcher(command).find() && FRONTEND_CACHE_CMD.matcher(command).find()))) {
                return DEFAULT_FRONTEND_CACHE_HINT;
            }
            return DEFAULT_GENERIC_HINT;
        }

        private static String formatShortCircuit(CommandKey key, DenialRecord record) {
            StringBuilder out = new StringBuilder();
            out.append("ERROR: ").append(SHORT_CIRCUIT_MARKER).append(" 该命令在本次运行中此前已因 [SANDBOX_DENIED] resource=")
                .append(record.resource()).append(" 失败，已 0ms 短路拦截，未再次启动子进程。\n");
            out.append("[SANDBOX_DENIED] resource=").append(record.resource()).append('\n');
            out.append("命令: ").append(key.command()).append('\n');
            if (!key.workdir().isEmpty()) {
                out.append("工作目录: ").append(key.workdir()).append('\n');
            }
            out.append("换路建议：").append(record.rerouteHint());
            if (!record.suggestion().isBlank() && !record.suggestion().equals(record.rerouteHint())) {
                out.append("\n补充建议: ").append(record.suggestion());
            }
            return out.toString();
        }
    }

    /**
     * 轻量运行态反模式检测器：仅在当轮尾部注入精简 {@code <system-update>} 提示，不改动首条 system 消息。
     * <ul>
     *   <li>连续 ≥2 次文件编辑失败：提醒先核对原文再缩小替换块；</li>
     *   <li>连续 ≥4 轮纯只读探索未写入：提醒尽快转入代码实施与定向验证。</li>
     * </ul>
     */
    static final class AntiPatternTracker {
        static final int EDIT_FAILURE_THRESHOLD = 2;
        static final int READ_ONLY_TURN_THRESHOLD = 4;
        private static final Set<String> READ_ONLY_EXPLORE_TOOLS =
            Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR, ToolNames.GLOB_FILES, ToolNames.SEARCH_TEXT,
                ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS, ToolNames.READ_TOOL_OUTPUT, ToolNames.SEARCH_HISTORY,
                ToolNames.SEARCH_MEMORY, "code_symbol", "file_outline");

        enum Kind {
            CONSECUTIVE_EDIT_FAILURE, READ_ONLY_STALL
        }

        record AntiPatternAlert(Kind kind, int streak, String line1, String line2) {
        }

        private int consecutiveEditFailures;
        private int consecutiveReadOnlyTurns;
        private String lastFailedEditPath = "";

        void reset() {
            consecutiveEditFailures = 0;
            consecutiveReadOnlyTurns = 0;
            lastFailedEditPath = "";
        }

        Optional<AntiPatternAlert> observeTurn(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes) {
            if (outcomes == null || outcomes.isEmpty()) {
                return Optional.empty();
            }
            TurnSummary summary = summarizeTurn(calls, outcomes);
            updateEditStreak(summary);
            updateReadOnlyStreak(summary);
            if (summary.editFailures() > 0 && consecutiveEditFailures >= EDIT_FAILURE_THRESHOLD) {
                return Optional.of(buildEditFailureAlert(consecutiveEditFailures, lastFailedEditPath));
            }
            if (summary.isPureReadOnlyTurn() && consecutiveReadOnlyTurns >= READ_ONLY_TURN_THRESHOLD) {
                return Optional.of(buildReadOnlyStallAlert(consecutiveReadOnlyTurns));
            }
            return Optional.empty();
        }

        private TurnSummary summarizeTurn(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes) {
            int editFailures = 0;
            boolean hasEditSuccess = false;
            boolean hasReadOnly = false;
            boolean hasNonReadOnly = false;
            String failedPath = "";
            for (int i = 0; i < outcomes.size(); i++) {
                ToolExecutor.Outcome outcome = outcomes.get(i);
                if (outcome == null || ToolResults.isSkipped(outcome.result())) {
                    continue;
                }
                ToolCall call = calls != null && i < calls.size() ? calls.get(i) : null;
                String toolName = call != null && call.name() != null ? call.name() : outcome.toolName();
                if (ToolNames.FILE_EDITS.contains(toolName)) {
                    hasNonReadOnly = true;
                    if (isEditFailure(outcome)) {
                        editFailures++;
                        failedPath = extractPathArg(call, failedPath);
                    } else if (!isDeniedOrRunning(outcome)) {
                        hasEditSuccess = true;
                    }
                } else if (READ_ONLY_EXPLORE_TOOLS.contains(toolName)) {
                    hasReadOnly = true;
                } else if (toolName != null && !toolName.isBlank()) {
                    hasNonReadOnly = true;
                }
            }
            return new TurnSummary(editFailures, hasEditSuccess, hasReadOnly && !hasNonReadOnly, hasNonReadOnly,
                failedPath);
        }

        private void updateEditStreak(TurnSummary summary) {
            if (summary.hasEditSuccess()) {
                consecutiveEditFailures = 0;
                lastFailedEditPath = "";
            } else if (summary.editFailures() > 0) {
                consecutiveEditFailures += summary.editFailures();
                if (!summary.failedEditPath().isEmpty()) {
                    lastFailedEditPath = summary.failedEditPath();
                }
            }
        }

        private void updateReadOnlyStreak(TurnSummary summary) {
            if (summary.hasNonReadOnly()) {
                consecutiveReadOnlyTurns = 0;
            } else if (summary.isPureReadOnlyTurn()) {
                consecutiveReadOnlyTurns++;
            }
        }

        private static boolean isEditFailure(ToolExecutor.Outcome outcome) {
            String raw = outcome.result() == null ? "" : outcome.result();
            return !isDeniedOrRunning(outcome) && ToolResults.isError(raw);
        }

        private static boolean isDeniedOrRunning(ToolExecutor.Outcome outcome) {
            String raw = outcome.result() == null ? "" : outcome.result();
            return outcome.status() == ToolExecutor.OutcomeStatus.DENIED
                || outcome.status() == ToolExecutor.OutcomeStatus.RUNNING || ToolResults.isDenied(raw);
        }

        private static String extractPathArg(ToolCall call, String fallback) {
            if (call != null && call.args() != null && call.args().get("path") instanceof String pathText
                && !pathText.isBlank()) {
                return Texts.oneLine(pathText, 80);
            }
            return fallback;
        }

        private static AntiPatternAlert buildEditFailureAlert(int streak, String failedPath) {
            String target = failedPath.isEmpty() ? "" : "（" + failedPath + "）";
            String line1 = "编辑工具已连续失败 " + streak + " 次" + target + "：请先用 read_file 核对目标行原文与缩进，再缩小替换块重试。";
            String line2 = "避免盲目提交大段替换或沿用失配片段，每次仅替换最小且唯一匹配的上下文锚点。";
            return new AntiPatternAlert(Kind.CONSECUTIVE_EDIT_FAILURE, streak, line1, line2);
        }

        private static AntiPatternAlert buildReadOnlyStallAlert(int streak) {
            String line1 = "已连续 " + streak + " 轮只读检索而未写入改动：请停止继续泛读，立即转入代码实施阶段。";
            String line2 = "先对已确认的核心文件做出最小化修改并运行定向验证，必要时再按报错补充读取。";
            return new AntiPatternAlert(Kind.READ_ONLY_STALL, streak, line1, line2);
        }

        private record TurnSummary(int editFailures, boolean hasEditSuccess, boolean isPureReadOnlyTurn,
            boolean hasNonReadOnly, String failedEditPath) {
        }
    }
}
