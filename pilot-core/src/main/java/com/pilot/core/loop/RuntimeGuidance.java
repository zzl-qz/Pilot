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
}
