package com.pilot.core.loop;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolCall;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;

/**
 * 单次采样可见的运行时控制提示：不进入持久化 messages，避免伪装成用户意图或污染前缀缓存。
 */
class RuntimeGuidance {

    private final LinkedHashSet<String> pending = new LinkedHashSet<>();

    void add(String value) {
        if (value != null && !value.isBlank()) {
            pending.add(value.strip());
        }
    }

    /** 注入精简的两行 <system-update> 控制提示，避免冗长说教挤占上下文 */
    void addSystemUpdate(String line1, String line2) {
        String first = line1 == null ? "" : line1.strip();
        String second = line2 == null ? "" : line2.strip();
        if (first.isEmpty() && second.isEmpty()) {
            return;
        }
        String body = second.isEmpty() ? first : (first.isEmpty() ? second : first + "\n" + second);
        add("<system-update>\n" + body + "\n</system-update>");
    }

    /** 将运行态反模式提示以两行 <system-update> 挂接到本轮尾部，绝不改写首条 system 前缀 */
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

    static boolean isExternalBlocker(ToolExecutor.Outcome outcome) {
        return RuntimeGuidanceBlockerRules.isExternalBlocker(outcome);
    }

    static boolean isExternalBlockerText(String text) {
        return RuntimeGuidanceBlockerRules.isExternalBlockerText(text);
    }

    /**
     * 3-Strike 同错误熔断引导器：同一非验证工具错误签名连续出现 3 次时注入精简纠偏提示；
     * 构建/测试验证失败连击由 VerificationLoopTracker 单一状态机追踪。
     */
    static class FailureCircuitBreaker {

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
            String safeFallback = fallback == null ? "未知错误" : fallback;
            if (raw == null || raw.isBlank()) return safeFallback;
            for (String line : raw.lines().toList()) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty() && !trimmed.startsWith("[结构化错误分析") && !trimmed.startsWith("自修正指引")) {
                    return trimmed;
                }
            }
            return safeFallback;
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
     * 同轮运行态 OS 沙箱拒绝追踪器：按归一化 (workdir, trimmedCommand) 记录已确认命中 [SANDBOX_DENIED] 的命令，
     * 同轮原样重复直接 0ms 短路；新 run、命令/目录变更或 unsandboxed=true 立即放行。
     */
    static class SandboxDenialTracker {

        static final String SHORT_CIRCUIT_MARKER = "[SANDBOX_DENIED_SHORT_CIRCUIT]";

        private final Map<RuntimeGuidanceBlockerRules.CommandKey, RuntimeGuidanceBlockerRules.DenialRecord> denied =
            new ConcurrentHashMap<>();

        static boolean isShortCircuited(String result) {
            return result != null && result.contains(SHORT_CIRCUIT_MARKER);
        }

        void reset() {
            denied.clear();
        }

        Optional<String> checkShortCircuit(ToolCall call) {
            RuntimeGuidanceBlockerRules.CommandKey key = RuntimeGuidanceBlockerRules.keyOf(call);
            if (key == null) {
                return Optional.empty();
            }
            RuntimeGuidanceBlockerRules.DenialRecord record = denied.get(key);
            return record == null ? Optional.empty()
                : Optional.of(RuntimeGuidanceBlockerRules.formatShortCircuit(SHORT_CIRCUIT_MARKER, key, record));
        }

        void observe(ToolCall call, String primaryResult, boolean succeeded, boolean blocked, boolean shortCircuited) {
            if (shortCircuited || blocked) {
                return;
            }
            RuntimeGuidanceBlockerRules.CommandKey key = RuntimeGuidanceBlockerRules.keyOf(call);
            if (key == null) {
                return;
            }
            RuntimeGuidanceBlockerRules.DenialRecord extracted =
                RuntimeGuidanceBlockerRules.extractDenial(primaryResult, key.getCommand());
            if (extracted == null) {
                if (succeeded) {
                    denied.remove(key);
                }
                return;
            }
            denied.put(key, extracted);
        }
    }

    /**
     * 轻量运行态反模式检测器：检测连续编辑失败与连续纯只读停滞，仅在当轮尾部注入精简纠偏提示。
     */
    static class AntiPatternTracker {

        static final int EDIT_FAILURE_THRESHOLD = 2;
        static final int READ_ONLY_TURN_THRESHOLD = 4;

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
            RuntimeGuidanceAntiPatternRules.TurnSummary summary =
                RuntimeGuidanceAntiPatternRules.summarizeTurn(calls, outcomes);
            updateEditStreak(summary);
            updateReadOnlyStreak(summary);
            if (summary.getEditFailures() > 0 && consecutiveEditFailures >= EDIT_FAILURE_THRESHOLD) {
                return Optional
                    .of(RuntimeGuidanceAntiPatternRules.buildEditFailureAlert(consecutiveEditFailures,
                        lastFailedEditPath));
            }
            if (summary.isPureReadOnlyTurn() && consecutiveReadOnlyTurns >= READ_ONLY_TURN_THRESHOLD) {
                return Optional.of(RuntimeGuidanceAntiPatternRules.buildReadOnlyStallAlert(consecutiveReadOnlyTurns));
            }
            return Optional.empty();
        }

        private void updateEditStreak(RuntimeGuidanceAntiPatternRules.TurnSummary summary) {
            if (summary.isHasEditSuccess()) {
                consecutiveEditFailures = 0;
                lastFailedEditPath = "";
            } else if (summary.getEditFailures() > 0) {
                consecutiveEditFailures += summary.getEditFailures();
                if (!summary.getFailedEditPath().isEmpty()) {
                    lastFailedEditPath = summary.getFailedEditPath();
                }
            }
        }

        private void updateReadOnlyStreak(RuntimeGuidanceAntiPatternRules.TurnSummary summary) {
            if (summary.isHasNonReadOnly()) {
                consecutiveReadOnlyTurns = 0;
            } else if (summary.isPureReadOnlyTurn()) {
                consecutiveReadOnlyTurns++;
            }
        }
    }
}
