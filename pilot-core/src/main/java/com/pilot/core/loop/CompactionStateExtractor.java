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
        Set<String> constraints = new LinkedHashSet<>();
        for (LedgerEntry entry : ledger.snapshotEntries()) {
            if (!(entry instanceof LedgerEntry.UserGoalEntry goal)) continue;
            if (objective.isBlank()) objective = goal.goalText();
            constraints.addAll(goal.constraints());
        }
        Set<String> changed = new LinkedHashSet<>(ledger.collectChangedPaths());
        Set<String> failures = new LinkedHashSet<>();
        List<ToolOutcome.FailureOutcome> ledgerFailures = ledger.collectFailures();
        for (int i = ledgerFailures.size() - 1; i >= 0 && failures.size() < MAX_RECENT_FAILURES; i--) {
            ToolOutcome.FailureOutcome item = ledgerFailures.get(i);
            failures.add("[" + item.errorCode() + "] " + item.message());
        }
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
        JsonNode reqs = metadata.path("user_requests");
        String objective = reqs.isArray() && !reqs.isEmpty() ? reqs.get(0).asString("") : "";
        List<String> nonGoals = new ArrayList<>();
        JsonNode constraints = metadata.path("user_constraints");
        if (constraints.isArray()) constraints.forEach(item -> nonGoals.add(item.asString("")));
        JsonNode pinModified = metadata.path("modified_files");
        if (pinModified.isArray()) pinModified.forEach(item -> files.add(item.asString("")));
        CompactionStateSnapshot.VerificationSummary verification =
            extractPinVerification(metadata.path("verification_state").path("checks"));
        return new CompactionStateSnapshot(objective, inheritedPlanPath, nonGoals, List.copyOf(files), List.of(),
            verification);
    }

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
        int start = handoffText.lastIndexOf(CompactionStateSnapshot.START_TAG);
        int end = start < 0 ? -1
            : handoffText.indexOf(CompactionStateSnapshot.END_TAG, start + CompactionStateSnapshot.START_TAG.length());
        if (start < 0 || end <= start) return;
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

    private static void capturePlanPathIfUnset(String candidate, String[] planPathHolder) {
        if (candidate.isEmpty() || "none".equalsIgnoreCase(candidate) || planPathHolder == null
            || planPathHolder.length == 0 || (planPathHolder[0] != null && !planPathHolder[0].isBlank())) {
            return;
        }
        planPathHolder[0] = candidate;
    }

    private static void addTrackedPathIfValid(String path, Set<String> modifiedTarget) {
        if (ToolCallPaths.validTrackedPath(path)) modifiedTarget.add(path);
    }

    private static CompactionStateSnapshot.VerificationSummary extractLedgerVerification(RunLedger ledger) {
        var latestOpt = ledger.findLatestVerification();
        if (latestOpt.isPresent()) {
            ToolOutcome.VerifyOutcome v = latestOpt.get().outcome();
            String status =
                v.isSucceeded() ? "PASSED" : "FAILED (passed=" + v.passedCount() + ", failed=" + v.failedCount() + ")";
            String fingerprint = "";
            if (!v.isSucceeded()) {
                fingerprint = !v.failureSummaries().isEmpty() ? v.failureSummaries().getFirst()
                    : latestFailureFingerprint(ledger);
            }
            return new CompactionStateSnapshot.VerificationSummary(v.adapterName(), status, fingerprint);
        }
        String failure = latestFailureFingerprint(ledger);
        return failure.isBlank() ? null : new CompactionStateSnapshot.VerificationSummary("", "FAILED", failure);
    }

    private static String latestFailureFingerprint(RunLedger ledger) {
        List<ToolOutcome.FailureOutcome> failures = ledger.collectFailures();
        if (failures.isEmpty()) {
            return "";
        }
        ToolOutcome.FailureOutcome last = failures.getLast();
        return "[" + last.errorCode() + "] " + last.message();
    }
}
