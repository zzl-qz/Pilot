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

    private final LinkedHashSet<String> pending = new LinkedHashSet<>(); // 本轮待注入的去重瞬态提示集合

    /** 追加一条本轮生效的控制提示（空串忽略，相同内容自动去重） */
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

    /** 把本轮本地瞬态提示和外部策略提示合并成最终单次可见文案 */
    String render(String policyGuidance) {
        String local = pending.isEmpty() ? null : String.join("\n\n", pending);
        return merge(local, policyGuidance);
    }

    /** 合并两段控制提示并顺手去重（右边已包含在左边时不重复拼接） */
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

        static final int STRIKE_THRESHOLD = 3; // 同一非验证工具错误连撞 3 次触发纠偏提醒
        private static final Pattern TRANSIENT_TOKENS = Pattern.compile( // 替换耗时、行号和十六进制地址，防止同错算出不同哈希
            "(?i)\\b\\d+(?:\\.\\d+)?\\s*(?:ms|s|sec|seconds?)\\b|:\\d+(?::\\d+)?\\b|\\b(?:0x)?[0-9a-f]{8,}\\b");

        /** 触发 3-Strike 后的提醒载体，按是否外部阻塞切换第二行行动建议 */
        record StrikeAlert(String signature, String detail, int count, boolean externalBlocker) {
            StrikeAlert(String signature, String detail, int count) {
                this(signature, detail, count, false);
            }

            String line1() {
                return "同一错误已连续失败 " + count + " 次（" + Texts.oneLine(detail, 100) + "）：立即停止重复相同修改，重新通读原始错误与日志定位根因。";
            }

            /** 外部权限/环境阻塞提醒换路，普通代码错误提醒重读源码换思路 */
            String line2() {
                if (externalBlocker) {
                    return "该错误涉及权限、沙箱或外部环境限制：请改用可用的替代路径，若确无可行替代再向用户说明具体阻塞点。";
                }
                return "请重读相关源码、核对类型与调用方约束并切换排查或实现思路，避免沿用同一无效改法。";
            }
        }

        private String lastToolSignature = ""; // 上次非验证工具错误签名（toolName:shortHash）
        private int toolErrorStreak; // 同一非验证工具错误连续次数

        void reset() {
            lastToolSignature = "";
            toolErrorStreak = 0;
        }

        /** 扫描本批工具输出，只统计非验证类工具报错（构建/测试失败留给 VerificationLoopTracker） */
        Optional<StrikeAlert> observeBatch(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes) {
            if (outcomes == null || outcomes.isEmpty()) {
                return Optional.empty();
            }

            // 逐个检查工具结果：跳过被 skip、运行中或带合格构建/测试检查的条目，避免与验证追踪器重复告警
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

        /** 判断工具结果里有没有未过期的合格构建/测试检查 */
        private static boolean hasQualifyingVerificationCheck(ToolExecutor.Outcome outcome) {
            return outcome.checks().stream().anyMatch(check -> check != null && !check.contains("→ STALE")
                && VerificationCheck.classifyCommand(check).qualifies());
        }

        /** 追踪单个工具的报错连击：同工具成功即清零，同签名每满 3 次（3/6/9...）发一次提醒 */
        private Optional<StrikeAlert> observeToolError(String toolName, ToolExecutor.Outcome outcome) {
            // 1. 本次工具没报错：若正好是之前连错的那个工具恢复正常了，就清零连击
            String raw = outcome.result() == null ? "" : outcome.result().strip();
            if (!ToolResults.isError(raw)) {
                if (toolName != null && lastToolSignature.startsWith(toolName + ":")) {
                    lastToolSignature = "";
                    toolErrorStreak = 0;
                }
                return Optional.empty();
            }

            // 2. 抽取首行错误并剥掉易变耗时/行号，拼出稳定签名更新连击数
            String headline = firstErrorLine(raw, toolName == null ? "tool error" : toolName + " failed");
            String norm = normalizeText(headline);
            String sig = (toolName == null ? "tool" : toolName) + ":" + shortHash(norm);
            if (sig.equals(lastToolSignature)) {
                toolErrorStreak++;
            } else {
                lastToolSignature = sig;
                toolErrorStreak = 1;
            }

            // 3. 每逢 3 的倍数触发一次纠偏提醒，既不每步刷屏，也不放任无限连错
            if (toolErrorStreak >= STRIKE_THRESHOLD && toolErrorStreak % STRIKE_THRESHOLD == 0) {
                return Optional.of(new StrikeAlert(sig, headline, toolErrorStreak, isExternalBlocker(outcome)));
            }
            return Optional.empty();
        }

        /** 跳过结构化分析标题行，取第一条真实错误文本 */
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

        /** 抹掉耗时、行号和十六进制地址后再压平空白并小写 */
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

        static final String SHORT_CIRCUIT_MARKER = "[SANDBOX_DENIED_SHORT_CIRCUIT]"; // 0ms 短路回执标记

        private final Map<RuntimeGuidanceBlockerRules.CommandKey, RuntimeGuidanceBlockerRules.DenialRecord> denied = // 同轮已确认被沙箱拒掉的命令缓存
            new ConcurrentHashMap<>();

        static boolean isShortCircuited(String result) {
            return result != null && result.contains(SHORT_CIRCUIT_MARKER);
        }

        void reset() {
            denied.clear();
        }

        /** 执行前查表：同目录同命令之前已被沙箱拒过就直接返回 0ms 短路提示，省掉白起子进程 */
        Optional<String> checkShortCircuit(ToolCall call) {
            RuntimeGuidanceBlockerRules.CommandKey key = RuntimeGuidanceBlockerRules.keyOf(call);
            if (key == null) {
                return Optional.empty();
            }
            RuntimeGuidanceBlockerRules.DenialRecord record = denied.get(key);
            return record == null ? Optional.empty()
                : Optional.of(RuntimeGuidanceBlockerRules.formatShortCircuit(SHORT_CIRCUIT_MARKER, key, record));
        }

        /** 执行后更新沙箱拒绝表：命中 [SANDBOX_DENIED] 就记下来，后续若真跑通了则移出缓存 */
        void observe(ToolCall call, String primaryResult, boolean succeeded, boolean blocked, boolean shortCircuited) {
            // 已经被短路或外层拦掉的调用没有真实跑子进程，不要覆盖缓存记录
            if (shortCircuited || blocked) {
                return;
            }
            RuntimeGuidanceBlockerRules.CommandKey key = RuntimeGuidanceBlockerRules.keyOf(call);
            if (key == null) {
                return;
            }

            // 只从受信任的命令头里提取 [SANDBOX_DENIED]；没命中且这次成功了说明环境已恢复，清掉旧记录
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

        static final int EDIT_FAILURE_THRESHOLD = 2; // 编辑工具连续失败 2 次触发核对原文提醒
        static final int READ_ONLY_TURN_THRESHOLD = 4; // 连续 4 轮纯只读检索提醒转入实施

        /** 反模式类别枚举 */
        enum Kind {
            CONSECUTIVE_EDIT_FAILURE, READ_ONLY_STALL
        }

        /** 触发反模式时产出的两行精简纠偏提醒 */
        record AntiPatternAlert(Kind kind, int streak, String line1, String line2) {
        }

        private int consecutiveEditFailures; // 连续编辑失败累计次数
        private int consecutiveReadOnlyTurns; // 连续纯只读探索轮数
        private String lastFailedEditPath = ""; // 最近一次编辑失败的目标文件路径

        void reset() {
            consecutiveEditFailures = 0;
            consecutiveReadOnlyTurns = 0;
            lastFailedEditPath = "";
        }

        /** 汇总本轮工具行为并更新两个反模式计数器：优先报连续编辑失败，其次报纯只读停滞 */
        Optional<AntiPatternAlert> observeTurn(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes) {
            if (outcomes == null || outcomes.isEmpty()) {
                return Optional.empty();
            }

            // 1. 统计本轮的编辑成败和只读探索占比，更新连续计数器
            RuntimeGuidanceAntiPatternRules.TurnSummary summary =
                RuntimeGuidanceAntiPatternRules.summarizeTurn(calls, outcomes);
            updateEditStreak(summary);
            updateReadOnlyStreak(summary);

            // 2. 本轮刚发生编辑失败且连错达标优先提醒；否则若本轮仍是纯只读且连读达标则催促动手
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

        /** 只要有一次编辑成功就清零编辑连错计数，否则累加失败次数并记住出错路径 */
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

        /** 出现任意非只读工具就清零纯只读轮次，否则纯只读轮数加 1 */
        private void updateReadOnlyStreak(RuntimeGuidanceAntiPatternRules.TurnSummary summary) {
            if (summary.isHasNonReadOnly()) {
                consecutiveReadOnlyTurns = 0;
            } else if (summary.isPureReadOnlyTurn()) {
                consecutiveReadOnlyTurns++;
            }
        }
    }
}
