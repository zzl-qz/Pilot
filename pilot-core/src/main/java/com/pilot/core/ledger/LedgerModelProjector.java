// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.ledger;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 账本到模型上下文的确定性投影器：基于单次原子快照生成精简摘要，彻底消除正则捞取历史聊天记录与并发读撕裂。
 */
public final class LedgerModelProjector {
    private LedgerModelProjector() {
    }

    /**
     * 将 {@link RunLedger} 的单次原子快照投影为结构清晰、可直接注入上下文压缩交接块的事实摘要。
     *
     * <p>示例：
     * <pre>{@code
     * String summary = LedgerModelProjector.renderCompactSummary(ledger);
     * }</pre>
     */
    public static String renderCompactSummary(RunLedger ledger) {
        Objects.requireNonNull(ledger, "Invalid ledger \"null\": expected non-null RunLedger");
        List<LedgerEntry> snapshot = ledger.snapshotEntries();
        StringBuilder builder = new StringBuilder("## Run Facts\n");
        appendGoalsSection(builder, snapshot);
        appendChangedFilesSection(builder, extractChangedPaths(snapshot));
        appendVerificationSection(builder, findLatestVerification(snapshot));
        appendFailuresSection(builder, extractFailures(snapshot));
        return builder.toString().strip();
    }

    private static Set<String> extractChangedPaths(List<LedgerEntry> snapshot) {
        Set<String> paths = new LinkedHashSet<>();
        for (LedgerEntry entry : snapshot) {
            if (entry instanceof LedgerEntry.ToolFactEntry toolEntry) {
                paths.addAll(toolEntry.outcome().changedPaths());
            }
        }
        return paths;
    }

    private static Optional<LedgerEntry.VerificationEntry> findLatestVerification(List<LedgerEntry> snapshot) {
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            if (snapshot.get(i) instanceof LedgerEntry.VerificationEntry verification) {
                return Optional.of(verification);
            }
        }
        return Optional.empty();
    }

    private static List<ToolOutcome.FailureOutcome> extractFailures(List<LedgerEntry> snapshot) {
        List<ToolOutcome.FailureOutcome> failures = new ArrayList<>();
        for (LedgerEntry entry : snapshot) {
            if (entry instanceof LedgerEntry.ToolFactEntry toolEntry
                && toolEntry.outcome() instanceof ToolOutcome.FailureOutcome failure) {
                failures.add(failure);
            }
        }
        return failures;
    }

    private static void appendGoalsSection(StringBuilder builder, List<LedgerEntry> entries) {
        for (LedgerEntry entry : entries) {
            if (entry instanceof LedgerEntry.UserGoalEntry goal) {
                builder.append("- Goal: ").append(goal.goalText()).append('\n');
                appendConstraints(builder, goal.constraints());
            }
        }
    }

    private static void appendConstraints(StringBuilder builder, List<String> constraints) {
        for (String constraint : constraints) {
            builder.append("  - Constraint: ").append(constraint).append('\n');
        }
    }

    private static void appendChangedFilesSection(StringBuilder builder, Set<String> changedPaths) {
        if (!changedPaths.isEmpty()) {
            builder.append("- Changed Files: ").append(String.join(", ", changedPaths)).append('\n');
        }
    }

    private static void appendVerificationSection(StringBuilder builder,
        Optional<LedgerEntry.VerificationEntry> latest) {
        latest.ifPresent(entry -> {
            ToolOutcome.VerifyOutcome outcome = entry.outcome();
            builder.append("- Latest Verification: ").append(outcome.adapterName())
                .append(outcome.isSucceeded() ? " PASSED" : " FAILED").append(" (passed=").append(outcome.passedCount())
                .append(", failed=").append(outcome.failedCount()).append(")\n");
        });
    }

    private static void appendFailuresSection(StringBuilder builder, List<ToolOutcome.FailureOutcome> failures) {
        if (failures.isEmpty()) {
            return;
        }
        builder.append("- Recorded Failures: ").append(failures.size()).append('\n');
        int startIndex = Math.max(0, failures.size() - 3);
        for (int i = startIndex; i < failures.size(); i++) {
            ToolOutcome.FailureOutcome failure = failures.get(i);
            builder.append("  - [").append(failure.errorCode()).append("] ").append(failure.message()).append('\n');
        }
    }
}
