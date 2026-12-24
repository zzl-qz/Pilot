package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.ledger.ToolOutcome;

import tools.jackson.databind.JsonNode;

/**
 * 压缩工作态快照采集与继承辅助：负责从运行账本、ContextPins 元数据 JSON 与上轮交接文本提取状态快照
 */
final class CompactionStateExtractor {

    static final int MAX_RECENT_FAILURES = 5; // 快照保留的最近工具失败条数上限

    private CompactionStateExtractor() {
    }

    /** 从运行账本与活跃失败追踪器构建运行态事实快照 */
    static CompactionStateSnapshot fromLedger(String activeGoal, RunLedger ledger,
        CompactionStateSnapshot.VerificationSummary activeFailure) {
        String objective = activeGoal == null ? "" : activeGoal;
        if (ledger == null) {
            return new CompactionStateSnapshot(objective, "", List.of(), List.of(), List.of(), activeFailure, List.of());
        }

        // 先从账本里捞出用户目标和约束；外部没显式传 activeGoal 时，拿第一条目标补位
        Set<String> constraints = new LinkedHashSet<>();
        for (LedgerEntry entry : ledger.snapshotEntries()) {
            if (!(entry instanceof LedgerEntry.UserGoalEntry goal)) continue;
            if (objective.isBlank()) objective = goal.goalText();
            constraints.addAll(goal.constraints());
        }

        // 再把已改文件和最近几条失败倒序收集出来，最近的排前面方便模型一眼看到坑
        Set<String> changed = new LinkedHashSet<>(ledger.collectChangedPaths());
        Set<String> failures = new LinkedHashSet<>();
        List<ToolOutcome.FailureOutcome> ledgerFailures = ledger.collectFailures();
        for (int i = ledgerFailures.size() - 1; i >= 0 && failures.size() < MAX_RECENT_FAILURES; i--) {
            ToolOutcome.FailureOutcome item = ledgerFailures.get(i);
            failures.add("[" + item.errorCode() + "] " + item.message());
        }

        // 有现场刚捕获的活跃失败就优先用它，否则回退读账本里最近一次验证结果
        CompactionStateSnapshot.VerificationSummary verification =
            activeFailure != null ? activeFailure : extractLedgerVerification(ledger);
        return new CompactionStateSnapshot(objective, "", List.copyOf(constraints), List.copyOf(changed), List.of(),
            verification, List.copyOf(failures));
    }

    /** 从 ContextPins 元数据 JSON 与工具历史已改文件构建回退快照 */
    static CompactionStateSnapshot fromPinsJson(JsonNode metadata, Collection<String> historyModified,
        String inheritedPlanPath) {
        Set<String> files = new LinkedHashSet<>();
        if (historyModified != null) files.addAll(historyModified);
        if (metadata == null || !metadata.isObject()) {
            return new CompactionStateSnapshot("", inheritedPlanPath, List.of(), List.copyOf(files), List.of(), null);
        }

        // 取第一条用户诉求当主目标，约束和已改文件直接并进来去重
        JsonNode reqs = metadata.path("user_requests");
        String objective = reqs.isArray() && !reqs.isEmpty() ? reqs.get(0).asString("") : "";
        List<String> nonGoals = new ArrayList<>();
        JsonNode constraints = metadata.path("user_constraints");
        if (constraints.isArray()) constraints.forEach(item -> nonGoals.add(item.asString("")));
        JsonNode pinModified = metadata.path("modified_files");
        if (pinModified.isArray()) pinModified.forEach(item -> files.add(item.asString("")));

        // 顺手把验证检查里的最新状态（优先挑未解决的失败）拎出来
        CompactionStateSnapshot.VerificationSummary verification =
            extractPinVerification(metadata.path("verification_state").path("checks"));
        return new CompactionStateSnapshot(objective, inheritedPlanPath, nonGoals, List.copyOf(files), List.of(),
            verification);
    }

    // 从 pins 的 checks 数组里挑一条最有代表性的验证记录：倒着找，优先留最近一次 FAIL，都没挂才拿最后一条
    private static CompactionStateSnapshot.VerificationSummary extractPinVerification(JsonNode checks) {
        if (!checks.isArray() || checks.isEmpty()) return null;
        String chosen = checks.get(checks.size() - 1).asString("");
        for (int i = checks.size() - 1; i >= 0; i--) {
            String item = checks.get(i).asString("");
            if (!item.startsWith("FAIL ")) continue;
            chosen = item;
            break;
        }
        return CompactionStateSnapshot.VerificationSummary.fromPinCheck(chosen);
    }

    /** 从上一轮交接消息的 <state_snapshot> 继承计划路径与已改文件清单（绝不继承过期运行中服务） */
    static void inheritFromHandoff(String handoffText, Set<String> modifiedTarget, String[] planPathHolder) {
        if (handoffText == null || handoffText.isBlank()) return;

        // 只取最后一个快照块，防止历史里嵌套多次压缩时读到陈年旧快照
        int start = handoffText.lastIndexOf(CompactionStateSnapshot.START_TAG);
        int end = start < 0 ? -1
            : handoffText.indexOf(CompactionStateSnapshot.END_TAG, start + CompactionStateSnapshot.START_TAG.length());
        if (start < 0 || end <= start) return;

        // 逐行扫描 YAML 风格的键值对，只认 plan_path 和 modified_files 两段，遇到其他段落立刻关掉标记
        String block = handoffText.substring(start + CompactionStateSnapshot.START_TAG.length(), end);
        boolean inModified = false;
        for (String rawLine : block.lines().toList()) {
            String line = rawLine.strip();
            if (line.startsWith("plan_path:")) {
                inModified = false;
                capturePlanPathIfUnset(line.substring("plan_path:".length()).strip(), planPathHolder);
            } else if ("modified_files:".equals(line)) {
                inModified = true;
            } else if (line.endsWith(":")) {
                inModified = false;
            } else if (inModified && line.startsWith("- ")) {
                addTrackedPathIfValid(line.substring(2).strip(), modifiedTarget);
            }
        }
    }

    // 仅在调用方还没填过计划路径时写入，且忽略占位值 "none"
    private static void capturePlanPathIfUnset(String candidate, String[] planPathHolder) {
        if (candidate.isEmpty() || "none".equalsIgnoreCase(candidate) || planPathHolder == null
            || planPathHolder.length == 0 || (planPathHolder[0] != null && !planPathHolder[0].isBlank())) {
            return;
        }
        planPathHolder[0] = candidate;
    }

    // 过滤掉非法或伪造路径，确认像真实文件路径再收进已改清单
    private static void addTrackedPathIfValid(String path, Set<String> modifiedTarget) {
        if (ToolCallPaths.validTrackedPath(path)) modifiedTarget.add(path);
    }

    // 把账本里最近一次验证结果转成快照摘要；没跑过验证但有工具报错时，退化挂出最后一条报错指纹
    private static CompactionStateSnapshot.VerificationSummary extractLedgerVerification(RunLedger ledger) {
        var latestOpt = ledger.findLatestVerification();
        if (latestOpt.isPresent()) {
            ToolOutcome.VerifyOutcome v = latestOpt.get().outcome();
            String status =
                v.isSucceeded() ? "PASSED" : "FAILED (passed=" + v.passedCount() + ", failed=" + v.failedCount() + ")";
            // 验证没过时优先拿验证器自己的首条失败摘要，没有再兜底取最近的工具失败
            String fingerprint = "";
            if (!v.isSucceeded()) {
                fingerprint = !v.failureSummaries().isEmpty() ? v.failureSummaries().getFirst()
                    : latestFailureFingerprint(ledger);
            }
            return new CompactionStateSnapshot.VerificationSummary(v.adapterName(), status, fingerprint);
        }

        // 还没跑过验证时，有工具失败也照样带进快照提醒下一轮别踩同一个坑
        String failure = latestFailureFingerprint(ledger);
        return failure.isBlank() ? null : new CompactionStateSnapshot.VerificationSummary("", "FAILED", failure);
    }

    // 取账本里最后一条工具失败，拼成 "[错误码] 报错消息" 指纹
    private static String latestFailureFingerprint(RunLedger ledger) {
        List<ToolOutcome.FailureOutcome> failures = ledger.collectFailures();
        if (failures.isEmpty()) {
            return "";
        }
        ToolOutcome.FailureOutcome last = failures.getLast();
        return "[" + last.errorCode() + "] " + last.message();
    }
}
