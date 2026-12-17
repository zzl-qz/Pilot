package com.pilot.core.loop;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolCall;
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

    /**
     * 3-Strike 同错误熔断引导器：同一工具错误或验证失败签名连续出现 3 次时，
     * 注入精简 2 行 {@code <system-update>} 强制停手重读原始错误日志并切换策略或汇报阻塞点。
     */
    static final class FailureCircuitBreaker {
        static final int STRIKE_THRESHOLD = 3;
        private static final Pattern TRANSIENT_TOKENS = Pattern.compile(
            "(?i)\\b\\d+(?:\\.\\d+)?\\s*(?:ms|s|sec|seconds?)\\b|:\\d+(?::\\d+)?\\b|\\b(?:0x)?[0-9a-f]{8,}\\b");

        record StrikeAlert(String signature, String detail, int count) {
            String line1() {
                return "同一错误已连续失败 " + count + " 次（" + Texts.oneLine(detail, 100) + "）：立即停止重复相同修改，重新通读原始错误与日志定位根因。";
            }

            String line2() {
                return "请切换排查或实现策略；若属于环境、权限或外部依赖阻塞，直接向用户说明阻塞点，勿继续盲目试错。";
            }
        }

        private String lastToolSignature = "";
        private int toolErrorStreak;
        private String lastVerifySignature = "";
        private int verifyFailureStreak;

        void reset() {
            lastToolSignature = "";
            toolErrorStreak = 0;
            lastVerifySignature = "";
            verifyFailureStreak = 0;
        }

        Optional<StrikeAlert> observeBatch(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes) {
            if (outcomes == null || outcomes.isEmpty()) {
                return Optional.empty();
            }
            StrikeAlert triggered = null;
            for (int i = 0; i < outcomes.size(); i++) {
                ToolExecutor.Outcome outcome = outcomes.get(i);
                if (outcome == null || ToolResults.isSkipped(outcome.result())
                    || outcome.status() == ToolExecutor.OutcomeStatus.RUNNING) {
                    continue;
                }
                String toolName = calls != null && i < calls.size() && calls.get(i) != null ? calls.get(i).name()
                    : outcome.toolName();
                Optional<StrikeAlert> verifyAlert = observeVerification(outcome);
                if (verifyAlert.isPresent()) {
                    triggered = verifyAlert.get();
                    continue;
                }
                Optional<StrikeAlert> toolAlert = observeToolError(toolName, outcome);
                if (toolAlert.isPresent()) {
                    triggered = toolAlert.get();
                }
            }
            return Optional.ofNullable(triggered);
        }

        private Optional<StrikeAlert> observeVerification(ToolExecutor.Outcome outcome) {
            List<String> qualifying = outcome.checks().stream().filter(c -> c != null && !c.contains("→ STALE"))
                .filter(c -> VerificationCheck.classifyCommand(c).qualifies()).toList();
            if (qualifying.isEmpty()) {
                return Optional.empty();
            }
            String failing = qualifying.stream().filter(VerificationCheck::isFailing).findFirst().orElse(null);
            if (failing == null) {
                if (qualifying.stream().allMatch(c -> VerificationCheck.passingKind(c).qualifies())) {
                    lastVerifySignature = "";
                    verifyFailureStreak = 0;
                }
                return Optional.empty();
            }
            String sig = !outcome.failureSignature().isBlank() ? "verify:" + outcome.failureSignature()
                : "verify:" + shortHash(normalizeText(failing));
            if (sig.equals(lastVerifySignature)) {
                verifyFailureStreak++;
            } else {
                lastVerifySignature = sig;
                verifyFailureStreak = 1;
            }
            if (verifyFailureStreak >= STRIKE_THRESHOLD && verifyFailureStreak % STRIKE_THRESHOLD == 0) {
                String headline = firstErrorLine(outcome.failureDigest(), failing);
                return Optional.of(new StrikeAlert(sig, headline, verifyFailureStreak));
            }
            return Optional.empty();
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
                return Optional.of(new StrikeAlert(sig, headline, toolErrorStreak));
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
}
