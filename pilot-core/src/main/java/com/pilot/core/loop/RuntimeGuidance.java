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

    private static final Pattern EXTERNAL_BLOCKER_TEXT = Pattern.compile(
        "(?i)(?:permission\\s+denied|operation\\s+not\\s+permitted|read-only\\s+file\\s+system|access\\s+is\\s+denied"
            + "|sandbox|seatbelt|\\b(?:eacces|eperm|erofs|econnrefused|enotfound|etimedout)\\b"
            + "|command\\s+not\\s+found|not\\s+recognized\\s+as\\s+an\\s+internal\\s+or\\s+external\\s+command"
            + "|executable\\s+file\\s+not\\s+found|connection\\s+refused|could\\s+not\\s+resolve\\s+host"
            + "|name\\s+or\\s+service\\s+not\\s+known|network\\s+is\\s+unreachable|certificate\\s+verify\\s+failed"
            + "|401\\s+unauthorized|403\\s+forbidden|权限拒绝|权限不足|用户拒绝|沙箱拒绝|沙箱限制|只读文件系统|找不到命令|未安装|无网络|网络不可用|缺少凭据|缺少密钥)");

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
        return text != null && !text.isBlank() && EXTERNAL_BLOCKER_TEXT.matcher(text).find();
    }

    /**
     * 3-Strike 同错误熔断引导器：同一工具错误或验证失败签名连续出现 3 次时，
     * 注入精简 2 行 {@code <system-update>} 提醒停手重读原始错误并调整排查或实现思路。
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
                return Optional.of(new StrikeAlert(sig, headline, verifyFailureStreak, isExternalBlocker(outcome)));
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
}
