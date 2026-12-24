package com.pilot.core.ledger;

import com.pilot.kit.util.Checks;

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
 * 线程安全的追加式运行事实账本：为上下文压缩、完成门、代码审查与前端投影提供单一强类型事实源
 */
public class RunLedger {

    private final List<LedgerEntry> entries = new ArrayList<>(); // 按写入顺序保存的不可变事实条目
    private final Object ledgerLock = new Object(); // 账本读写互斥锁

    /**
     * 向账本追加一条不可变事实记录
     */
    public void appendEntry(LedgerEntry entry) {
        Checks.isNotNull(entry, "entry 不能为空");
        synchronized (ledgerLock) {
            entries.add(entry);
        }
    }

    /**
     * 返回当前全部账本条目的不可变快照
     */
    public List<LedgerEntry> snapshotEntries() {
        synchronized (ledgerLock) {
            return List.copyOf(entries);
        }
    }

    /**
     * 汇总账本中所有已修改的文件路径（按首次修改顺序去重）
     */
    public Set<String> collectChangedPaths() {
        Set<String> paths = new LinkedHashSet<>();
        for (LedgerEntry entry : snapshotEntries()) {
            if (entry instanceof LedgerEntry.ToolFactEntry toolEntry) {
                paths.addAll(toolEntry.getOutcome().changedPaths());
            }
        }
        // Set.copyOf 不保证迭代顺序；包装 LinkedHashSet 以保留首次修改顺序
        return Collections.unmodifiableSet(paths);
    }

    /**
     * 返回最近一次验证结果（若尚未验证则返回空）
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
     * 判断最近一次验证是否真实通过且匹配指定源码版本
     */
    public boolean hasFreshPassingVerification(String expectedSourceVersion) {
        return findLatestVerification()
                .filter(entry -> entry.getOutcome().isSucceeded())
                .filter(entry -> Objects.equals(entry.getSourceVersion(), expectedSourceVersion))
                .isPresent();
    }

    /**
     * 判断在最后一次文件修改之后，所有已执行验证适配器的最新结果是否全部通过
     */
    public boolean hasPassingVerificationAfterLastEdit() {
        List<LedgerEntry> snapshot = snapshotEntries();
        int lastEditIndex = findLastEditIndex(snapshot);

        // 按适配器维度保留最后一次修改之后的最新结论，防止先通过后失败绕过
        Map<String, Boolean> latestByAdapter = new LinkedHashMap<>();
        for (int i = lastEditIndex + 1; i < snapshot.size(); i++) {
            if (snapshot.get(i) instanceof LedgerEntry.VerificationEntry verification) {
                latestByAdapter.put(verification.getOutcome().getAdapterName(), verification.getOutcome().isSucceeded());
            }
        }
        return !latestByAdapter.isEmpty() && latestByAdapter.values().stream().allMatch(Boolean::booleanValue);
    }

    /**
     * 判断在最后一次文件修改之后，最近一条独立审查结论是否为 PASSED
     */
    public boolean hasPassingReviewAfterLastEdit() {
        List<LedgerEntry> snapshot = snapshotEntries();
        int lastEditIndex = findLastEditIndex(snapshot);
        for (int i = snapshot.size() - 1; i > lastEditIndex; i--) {
            if (snapshot.get(i) instanceof LedgerEntry.ReviewVerdictEntry review) {
                return review.getVerdict() == LedgerEntry.ReviewVerdict.PASSED;
            }
        }
        return false;
    }

    /**
     * 提取账本中全部已记录的失败工具结果，供重试策略与上下文压缩避免重复踩坑
     */
    public List<ToolOutcome.FailureOutcome> collectFailures() {
        List<ToolOutcome.FailureOutcome> failures = new ArrayList<>();
        for (LedgerEntry entry : snapshotEntries()) {
            if (entry instanceof LedgerEntry.ToolFactEntry toolEntry
                    && toolEntry.getOutcome() instanceof ToolOutcome.FailureOutcome failure) {
                failures.add(failure);
            }
        }
        return List.copyOf(failures);
    }

    // 倒序找最后一次真正改了文件的条目下标，用来判断之后的验证和审查是否还新鲜有效
    private static int findLastEditIndex(List<LedgerEntry> snapshot) {
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            if (snapshot.get(i) instanceof LedgerEntry.ToolFactEntry toolEntry
                    && !toolEntry.getOutcome().changedPaths().isEmpty()) {
                return i;
            }
        }
        return -1;
    }
}
