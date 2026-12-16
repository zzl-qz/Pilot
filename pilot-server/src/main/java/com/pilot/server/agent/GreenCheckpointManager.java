package com.pilot.server.agent;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.util.Texts;
import com.pilot.kit.util.Copies;

import lombok.extern.slf4j.Slf4j;

/**
 * Goal 模式全绿检查点（Green Checkpoint）记录与防死循环安全回滚管理器。
 *
 * <p>核心防死循环不变量：
 * <ul>
 *   <li>全局硬上限：单次 Goal 最多回滚 {@value #MAX_ROLLBACKS_PER_GOAL} 次，计数器单调递增永不重置；</li>
 *   <li>单检查点硬上限：同一个绿点（按检查点 ID 与源码指纹双重约束）最多回滚 {@value #MAX_ROLLBACKS_PER_CHECKPOINT} 次；</li>
 *   <li>仅允许回滚到早于当前 {@code sourceVersion} 的全绿检查点，杜绝原地自回滚；</li>
 *   <li>每次回滚均把当前失败路径与错误签名写入 {@code failedApproaches}，供下轮换路并禁止重复旧补丁。</li>
 * </ul>
 */
@Slf4j
final class GreenCheckpointManager {
    /** 单次 Goal 全局最大回滚次数硬上限。 */
    static final int MAX_ROLLBACKS_PER_GOAL = 2;
    /** 同一个全绿检查点最多允许回滚一次。 */
    static final int MAX_ROLLBACKS_PER_CHECKPOINT = 1;
    private static final int MAX_CHECKPOINTS = 16;
    private static final int MAX_FAILED_APPROACHES = 16;

    /** 捕获当前工作区快照句柄的函数式接口（默认安全空实现，供外部快照引擎按需注入）。 */
    @FunctionalInterface
    interface CheckpointSnapshotter {
        Optional<String> capture(String sourceVersion, List<String> passedChecks);

        static CheckpointSnapshotter noop() {
            return (version, checks) -> Optional.empty();
        }
    }

    /** 将工作区安全回滚至指定 Green Checkpoint 的函数式接口（默认安全空实现）。 */
    @FunctionalInterface
    interface RollbackHandler {
        boolean rollback(GreenCheckpoint checkpoint);

        static RollbackHandler noop() {
            return ignored -> false;
        }
    }

    record GreenCheckpoint(String id, String sourceVersion, List<String> passedChecks, String snapshotHandle,
        long recordedAtEpochMillis) {
        GreenCheckpoint {
            id = Copies.trimmed(id);
            sourceVersion = Copies.trimmed(sourceVersion);
            passedChecks = Copies.list(passedChecks);
            snapshotHandle = Copies.trimmed(snapshotHandle);
        }
    }

    record FailedApproach(String sourceVersion, String errorSignature, String summary, long recordedAtEpochMillis) {
        FailedApproach {
            sourceVersion = Copies.trimmed(sourceVersion);
            errorSignature = Copies.trimmed(errorSignature);
            summary = Copies.trimmed(summary);
        }
    }

    record RollbackOutcome(boolean rolledBack, GreenCheckpoint target, FailedApproach failedApproach, String reason) {
        RollbackOutcome {
            reason = Copies.trimmed(reason);
        }
    }

    private final CheckpointSnapshotter snapshotter;
    private final RollbackHandler rollbackHandler;
    private final int maxRollbacksPerGoal;
    private final Clock clock;
    private final List<GreenCheckpoint> checkpoints = new ArrayList<>();
    private final List<FailedApproach> failedApproaches = new ArrayList<>();
    private final Map<String, Integer> rollbackCountByCheckpoint = new HashMap<>();
    private final Set<String> rolledBackSourceVersions = new HashSet<>();
    private int sequence;
    private int totalRollbacks;
    private RollbackOutcome lastRollback;

    GreenCheckpointManager() {
        this(CheckpointSnapshotter.noop(), RollbackHandler.noop(), MAX_ROLLBACKS_PER_GOAL, Clock.systemUTC());
    }

    GreenCheckpointManager(CheckpointSnapshotter snapshotter, RollbackHandler rollbackHandler) {
        this(snapshotter, rollbackHandler, MAX_ROLLBACKS_PER_GOAL, Clock.systemUTC());
    }

    GreenCheckpointManager(CheckpointSnapshotter snapshotter, RollbackHandler rollbackHandler, int maxRollbacksPerGoal,
        Clock clock) {
        this.snapshotter = snapshotter == null ? CheckpointSnapshotter.noop() : snapshotter;
        this.rollbackHandler = rollbackHandler == null ? RollbackHandler.noop() : rollbackHandler;
        this.maxRollbacksPerGoal = Math.max(0, Math.min(maxRollbacksPerGoal, MAX_ROLLBACKS_PER_GOAL));
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 记录当前全绿版本的检查点；同一源码版本重复通过时仅在通过清单扩展时原地更新，避免重复快照。 */
    synchronized Optional<GreenCheckpoint> recordGreen(String sourceVersion, List<String> passedChecks) {
        String version = Copies.trimmed(sourceVersion);
        List<String> checks = normalizeChecks(passedChecks);
        if (version.isEmpty() || checks.isEmpty()) {
            return Optional.empty();
        }
        int existingIndex = findIndexByVersion(version);
        if (existingIndex >= 0) {
            GreenCheckpoint existing = checkpoints.get(existingIndex);
            if (existing.passedChecks().containsAll(checks)) {
                return Optional.of(existing);
            }
            List<String> merged = new ArrayList<>(existing.passedChecks());
            for (String check : checks) {
                if (!merged.contains(check)) {
                    merged.add(check);
                }
            }
            String handle = existing.snapshotHandle();
            if (handle.isEmpty()) {
                handle = captureHandleSafely(version, merged);
            }
            GreenCheckpoint updated =
                new GreenCheckpoint(existing.id(), version, List.copyOf(merged), handle, clock.millis());
            checkpoints.set(existingIndex, updated);
            return Optional.of(updated);
        }
        String handle = captureHandleSafely(version, checks);
        GreenCheckpoint created = new GreenCheckpoint("gcp_" + (++sequence), version, checks, handle, clock.millis());
        checkpoints.add(created);
        if (checkpoints.size() > MAX_CHECKPOINTS) {
            checkpoints.removeFirst();
        }
        return Optional.of(created);
    }

    /** 记录一条已验证失败的尝试路径与错误签名，用于提示模型禁止重复旧补丁。 */
    synchronized FailedApproach recordFailedApproach(String sourceVersion, String errorSignature, String summary) {
        String version = Copies.trimmed(sourceVersion);
        String signature = Copies.trimmed(errorSignature);
        String cleanSummary = Texts.oneLine(Copies.trimmed(summary), 240);
        FailedApproach entry = new FailedApproach(version, signature, cleanSummary, clock.millis());
        for (int i = 0; i < failedApproaches.size(); i++) {
            FailedApproach existing = failedApproaches.get(i);
            if (existing.sourceVersion().equals(version) && existing.errorSignature().equals(signature)) {
                failedApproaches.set(i, entry);
                return entry;
            }
        }
        failedApproaches.add(entry);
        if (failedApproaches.size() > MAX_FAILED_APPROACHES) {
            failedApproaches.removeFirst();
        }
        return entry;
    }

    /** 查找最近一个早于当前源码版本、且尚未消耗回滚配额的全绿检查点。 */
    synchronized Optional<GreenCheckpoint> findEligibleTarget(String currentSourceVersion) {
        if (totalRollbacks >= maxRollbacksPerGoal) {
            return Optional.empty();
        }
        String current = Copies.trimmed(currentSourceVersion);
        for (int i = checkpoints.size() - 1; i >= 0; i--) {
            GreenCheckpoint candidate = checkpoints.get(i);
            if (candidate.sourceVersion().equals(current)) {
                continue;
            }
            if (rollbackCountByCheckpoint.getOrDefault(candidate.id(), 0) >= MAX_ROLLBACKS_PER_CHECKPOINT) {
                continue;
            }
            if (rolledBackSourceVersions.contains(candidate.sourceVersion())) {
                continue;
            }
            return Optional.of(candidate);
        }
        return Optional.empty();
    }

    /**
     * 尝试触发安全回滚到最近可用的全绿检查点。
     * 无论是否回滚成功，都会把当前失败路径记入 {@code failedApproaches}；达到上限后绝不再回滚。
     */
    synchronized RollbackOutcome tryRollback(String currentSourceVersion, String errorSignature, String failedSummary) {
        FailedApproach recorded = null;
        if (!Copies.trimmed(errorSignature).isEmpty() || !Copies.trimmed(failedSummary).isEmpty()) {
            recorded = recordFailedApproach(currentSourceVersion, errorSignature, failedSummary);
        }
        if (totalRollbacks >= maxRollbacksPerGoal) {
            return new RollbackOutcome(false, null, recorded,
                "已达到单次 Goal 最大回滚上限（" + totalRollbacks + "/" + maxRollbacksPerGoal + "），禁止继续回滚");
        }
        Optional<GreenCheckpoint> targetOpt = findEligibleTarget(currentSourceVersion);
        if (targetOpt.isEmpty()) {
            return new RollbackOutcome(false, null, recorded, "没有可回退的更早全绿检查点（或最近绿点已使用过唯一一次回滚配额）");
        }
        GreenCheckpoint target = targetOpt.get();
        boolean restored;
        try {
            restored = rollbackHandler.rollback(target);
        } catch (RuntimeException failure) {
            log.warn("回滚到全绿检查点 {} 失败：{}", target.id(), failure.getMessage());
            return new RollbackOutcome(false, target, recorded,
                "回滚回调执行异常：" + Texts.oneLine(Objects.toString(failure.getMessage(), "未知错误"), 160));
        }
        if (!restored) {
            return new RollbackOutcome(false, target, recorded, "未配置或回滚处理器拒绝执行回滚");
        }
        totalRollbacks++;
        rollbackCountByCheckpoint.merge(target.id(), 1, Integer::sum);
        rolledBackSourceVersions.add(target.sourceVersion());
        RollbackOutcome outcome = new RollbackOutcome(true, target, recorded,
            "已自动回退到上次全绿检查点 " + target.id() + "（第 " + totalRollbacks + "/" + maxRollbacksPerGoal + " 次回滚）");
        lastRollback = outcome;
        return outcome;
    }

    synchronized boolean hasRollbacksRemaining() {
        return totalRollbacks < maxRollbacksPerGoal;
    }

    synchronized int totalRollbacks() {
        return totalRollbacks;
    }

    synchronized int maxRollbacksPerGoal() {
        return maxRollbacksPerGoal;
    }

    synchronized List<GreenCheckpoint> checkpoints() {
        return List.copyOf(checkpoints);
    }

    synchronized Optional<GreenCheckpoint> latestCheckpoint() {
        return checkpoints.isEmpty() ? Optional.empty() : Optional.of(checkpoints.getLast());
    }

    synchronized List<FailedApproach> failedApproaches() {
        return List.copyOf(failedApproaches);
    }

    synchronized Optional<RollbackOutcome> lastRollback() {
        return Optional.ofNullable(lastRollback);
    }

    /** 构造注入下轮 continuation contract 的结构化失败路径与回滚提示数据。 */
    synchronized Map<String, Object> continuationMetadata(RollbackOutcome currentRollback) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (currentRollback != null && currentRollback.rolledBack() && currentRollback.target() != null) {
            GreenCheckpoint cp = currentRollback.target();
            Map<String, Object> rollbackInfo = new LinkedHashMap<>();
            rollbackInfo.put("checkpoint_id", cp.id());
            rollbackInfo.put("source_version", shortVersion(cp.sourceVersion()));
            rollbackInfo.put("snapshot_handle", cp.snapshotHandle());
            rollbackInfo.put("passed_checks", cp.passedChecks());
            rollbackInfo.put("rollback_count", totalRollbacks);
            rollbackInfo.put("rollback_limit", maxRollbacksPerGoal);
            rollbackInfo.put("directive", "已自动回退到上次全绿检查点，必须换用不同方案，禁止重复旧补丁");
            metadata.put("green_checkpoint_rollback", rollbackInfo);
        }
        if (!failedApproaches.isEmpty()) {
            metadata.put("failed_approaches", failedApproaches.stream().map(approach -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("source_version", shortVersion(approach.sourceVersion()));
                item.put("error_signature", approach.errorSignature());
                item.put("summary", approach.summary());
                return item;
            }).toList());
        }
        return metadata;
    }

    /** 构造下轮续跑附加指令文本，明确告知已回退的绿点与禁止重复的失败路径。 */
    synchronized String rollbackPromptNotice(RollbackOutcome currentRollback) {
        if (currentRollback == null || !currentRollback.rolledBack() || currentRollback.target() == null) {
            return "";
        }
        GreenCheckpoint target = currentRollback.target();
        StringBuilder sb = new StringBuilder();
        sb.append("【Green Checkpoint 自动回滚与换路指令】\n");
        sb.append("已自动回退到上次全绿检查点 ").append(target.id()).append("（版本 ").append(shortVersion(target.sourceVersion()));
        if (!target.snapshotHandle().isEmpty()) {
            sb.append("，快照句柄 ").append(target.snapshotHandle());
        }
        sb.append("，已通过检查：").append(String.join("；", target.passedChecks())).append("；本 Goal 已用回滚 ")
            .append(totalRollbacks).append('/').append(maxRollbacksPerGoal).append(" 次）。\n");
        sb.append("必须换用不同方案，禁止重复旧补丁。\n");
        if (!failedApproaches.isEmpty()) {
            sb.append("已失败路径清单：\n");
            for (FailedApproach approach : failedApproaches) {
                sb.append("- [").append(shortVersion(approach.sourceVersion())).append("] ")
                    .append(approach.errorSignature().isEmpty() ? "未命名错误" : approach.errorSignature());
                if (!approach.summary().isEmpty()) {
                    sb.append("：").append(approach.summary());
                }
                sb.append('\n');
            }
        }
        return sb.toString().strip();
    }

    /** 停机诊断摘要：在 NO_PROGRESS 时清晰列出绿点、回滚消耗和失败路径。 */
    synchronized String diagnosticSummary() {
        if (checkpoints.isEmpty() && failedApproaches.isEmpty() && totalRollbacks == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("【Green Checkpoint 诊断】绿点记录 ").append(checkpoints.size()).append(" 个，已执行回滚 ").append(totalRollbacks)
            .append('/').append(maxRollbacksPerGoal).append(" 次");
        if (!failedApproaches.isEmpty()) {
            sb.append("；已失败路径：")
                .append(failedApproaches.stream()
                    .map(a -> (a.errorSignature().isEmpty() ? a.summary() : a.errorSignature()))
                    .filter(s -> !s.isEmpty()).collect(Collectors.joining(" | ")));
        }
        return sb.toString();
    }

    private int findIndexByVersion(String version) {
        for (int i = checkpoints.size() - 1; i >= 0; i--) {
            if (checkpoints.get(i).sourceVersion().equals(version)) {
                return i;
            }
        }
        return -1;
    }

    private String captureHandleSafely(String version, List<String> checks) {
        try {
            return snapshotter.capture(version, checks).map(Copies::trimmed).orElse("");
        } catch (RuntimeException failure) {
            log.debug("捕获全绿检查点快照句柄失败 version={}: {}", shortVersion(version), failure.getMessage());
            return "";
        }
    }

    private static List<String> normalizeChecks(List<String> passedChecks) {
        if (passedChecks == null || passedChecks.isEmpty()) {
            return List.of();
        }
        return passedChecks.stream().filter(Objects::nonNull).map(String::strip).filter(s -> !s.isBlank()).distinct()
            .sorted().toList();
    }

    private static String shortVersion(String version) {
        if (version == null || version.isBlank()) {
            return "unknown";
        }
        return version.length() <= 12 ? version : version.substring(0, 12);
    }
}
