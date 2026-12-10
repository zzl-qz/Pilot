// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.ledger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 线程安全的追加式运行事实账本：为上下文压缩、完成门、代码审查与前端投影提供单一强类型事实源。
 */
public final class RunLedger {
    private final List<LedgerEntry> entries = new ArrayList<>();
    private final Object ledgerLock = new Object();

    /**
     * 向账本追加一条不可变事实记录。
     *
     * <p>示例：
     * <pre>{@code
     * ledger.appendEntry(new LedgerEntry.UserGoalEntry("Fix bug", List.of("Keep API"), Instant.now()));
     * }</pre>
     */
    public void appendEntry(LedgerEntry entry) {
        Objects.requireNonNull(entry, "Invalid entry \"null\": expected non-null LedgerEntry");
        synchronized (ledgerLock) {
            entries.add(entry);
        }
    }

    /**
     * 返回当前全部账本条目的不可变快照。
     *
     * <p>示例：
     * <pre>{@code
     * List<LedgerEntry> history = ledger.snapshotEntries();
     * }</pre>
     */
    public List<LedgerEntry> snapshotEntries() {
        synchronized (ledgerLock) {
            return List.copyOf(entries);
        }
    }

    /**
     * 汇总账本中所有已修改的文件路径（按修改顺序去重）。
     *
     * <p>示例：
     * <pre>{@code
     * Set<String> touched = ledger.collectChangedPaths();
     * }</pre>
     */
    public Set<String> collectChangedPaths() {
        Set<String> paths = new LinkedHashSet<>();
        for (LedgerEntry entry : snapshotEntries()) {
            if (entry instanceof LedgerEntry.ToolFactEntry toolEntry) {
                paths.addAll(toolEntry.outcome().changedPaths());
            }
        }
        // Set.copyOf 不保证迭代顺序；使用 unmodifiableSet 包装 LinkedHashSet 严格遵守首次修改顺序契约。
        return Collections.unmodifiableSet(paths);
    }

    /**
     * 返回最近一次验证结果（若尚未验证则返回空）。
     *
     * <p>示例：
     * <pre>{@code
     * Optional<LedgerEntry.VerificationEntry> latest = ledger.findLatestVerification();
     * }</pre>
     */
    public Optional<LedgerEntry.VerificationEntry> findLatestVerification() {
        List<LedgerEntry> snapshot = snapshotEntries();
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            if (snapshot.get(i) instanceof LedgerEntry.VerificationEntry verification) {
                return Optional.of(verification);
            }
        }
        return Optional.empty();
    }

    /**
     * 判断最近一次验证是否真实通过且匹配指定源码版本。
     *
     * <p>示例：
     * <pre>{@code
     * boolean isVerified = ledger.hasFreshPassingVerification("v1");
     * }</pre>
     */
    public boolean hasFreshPassingVerification(String expectedSourceVersion) {
        return findLatestVerification().filter(entry -> entry.outcome().isSucceeded())
            .filter(entry -> Objects.equals(entry.sourceVersion(), expectedSourceVersion)).isPresent();
    }

    /**
     * 判断在最后一次文件修改之后，所有已执行验证适配器的最新结果是否全部通过（杜绝先通过后失败绕过）。
     *
     * <p>示例：{@code boolean isFreshlyVerified = ledger.hasPassingVerificationAfterLastEdit();}
     */
    public boolean hasPassingVerificationAfterLastEdit() {
        List<LedgerEntry> snapshot = snapshotEntries();
        int lastEditIndex = findLastEditIndex(snapshot);
        Map<String, Boolean> latestByAdapter = new LinkedHashMap<>();
        for (int i = lastEditIndex + 1; i < snapshot.size(); i++) {
            if (snapshot.get(i) instanceof LedgerEntry.VerificationEntry verification) {
                latestByAdapter.put(verification.outcome().adapterName(), verification.outcome().isSucceeded());
            }
        }
        return !latestByAdapter.isEmpty() && latestByAdapter.values().stream().allMatch(Boolean::booleanValue);
    }

    /**
     * 判断在最后一次文件修改之后，最近一条独立审查结论是否为 {@code PASSED}（不跨越更晚的失败结论）。
     *
     * <p>示例：{@code boolean isFreshlyReviewed = ledger.hasPassingReviewAfterLastEdit();}
     */
    public boolean hasPassingReviewAfterLastEdit() {
        List<LedgerEntry> snapshot = snapshotEntries();
        int lastEditIndex = findLastEditIndex(snapshot);
        for (int i = snapshot.size() - 1; i > lastEditIndex; i--) {
            if (snapshot.get(i) instanceof LedgerEntry.ReviewVerdictEntry review) {
                return review.verdict() == LedgerEntry.ReviewVerdict.PASSED;
            }
        }
        return false;
    }

    private static int findLastEditIndex(List<LedgerEntry> snapshot) {
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            if (snapshot.get(i) instanceof LedgerEntry.ToolFactEntry toolEntry
                && !toolEntry.outcome().changedPaths().isEmpty()) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 提取账本中全部已记录的失败工具结果，供重试策略与上下文压缩避免重复踩坑。
     *
     * <p>示例：
     * <pre>{@code
     * List<ToolOutcome.FailureOutcome> failures = ledger.collectFailures();
     * }</pre>
     */
    public List<ToolOutcome.FailureOutcome> collectFailures() {
        List<ToolOutcome.FailureOutcome> failures = new ArrayList<>();
        for (LedgerEntry entry : snapshotEntries()) {
            if (entry instanceof LedgerEntry.ToolFactEntry toolEntry
                && toolEntry.outcome() instanceof ToolOutcome.FailureOutcome failure) {
                failures.add(failure);
            }
        }
        return List.copyOf(failures);
    }
}
