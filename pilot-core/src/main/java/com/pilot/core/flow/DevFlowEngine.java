// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.flow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pilot.core.ledger.RunLedger;
import com.pilot.kit.util.Checks;

/**
 * 程序员全流程研发状态机：支持快速通道与完整六阶段自适应切换、随时暂停给人类接管，
 * 并基于 {@link RunLedger} 的结构化证据强制拦截未经验证或审查的交付动作。
 */
public final class DevFlowEngine {
    private static final Map<DevStage, Set<DevStage>> FAST_TRANSITIONS =
        Map.of(DevStage.IMPLEMENT, Set.of(DevStage.VERIFY), DevStage.VERIFY,
            Set.of(DevStage.IMPLEMENT, DevStage.DELIVER), DevStage.DELIVER, Set.of());

    private static final Map<DevStage,
        Set<DevStage>> FULL_TRANSITIONS = Map.of(DevStage.EXPLORE, Set.of(DevStage.DESIGN, DevStage.PLAN),
            DevStage.DESIGN, Set.of(DevStage.PLAN, DevStage.EXPLORE), DevStage.PLAN,
            Set.of(DevStage.IMPLEMENT, DevStage.DESIGN), DevStage.IMPLEMENT, Set.of(DevStage.VERIFY), DevStage.VERIFY,
            Set.of(DevStage.IMPLEMENT, DevStage.REVIEW), DevStage.REVIEW, Set.of(DevStage.IMPLEMENT, DevStage.DELIVER),
            DevStage.DELIVER, Set.of());

    private final String flowId;
    private final DevTrack track;
    private final RunLedger ledger;
    private final List<DevStage> completedStages = new ArrayList<>();
    private DevStage currentStage;
    private DevStage stageBeforePause;
    private String pauseReason = "";

    private DevFlowEngine(String flowId, DevTrack track, RunLedger ledger) {
        this.flowId = Checks.isNotBlank(flowId,
            () -> new IllegalArgumentException("Flow id \"" + flowId + "\" is invalid: expected non-blank id"));
        Checks.isTrue(track != null && ledger != null,
            () -> new IllegalArgumentException("Track or ledger is null: expected non-null DevTrack and RunLedger"));
        this.track = track;
        this.ledger = ledger;
        this.currentStage = track == DevTrack.FAST_TRACK ? DevStage.IMPLEMENT : DevStage.EXPLORE;
    }

    /**
     * 按改动范围与风险级别自适应选择快速通道或完整六阶段轨道。
     *
     * <p>示例：{@code DevTrack track = DevFlowEngine.selectTrack(1, false, false);}
     */
    public static DevTrack selectTrack(int expectedFileCount, boolean hasArchitectureChange, boolean isHighRisk) {
        Checks.isTrue(expectedFileCount >= 0, () -> new IllegalArgumentException(
            "Expected file count " + expectedFileCount + " is invalid: expected >= 0"));
        if (hasArchitectureChange || isHighRisk || expectedFileCount > 2) {
            return DevTrack.FULL_SDLC;
        }
        return DevTrack.FAST_TRACK;
    }

    /**
     * 启动新的研发状态机实例并绑定本次运行的证据账本。
     *
     * <p>示例：{@code DevFlowEngine engine = DevFlowEngine.start("flow-1", DevTrack.FULL_SDLC, ledger);}
     */
    public static DevFlowEngine start(String flowId, DevTrack track, RunLedger ledger) {
        return new DevFlowEngine(flowId, track, ledger);
    }

    /**
     * 推进到下一个研发阶段；进入 {@code DELIVER} 前强制校验 {@link RunLedger} 验证与审查证据。
     *
     * <p>示例：{@code DevFlowState next = engine.advanceTo(DevStage.VERIFY);}
     */
    public synchronized DevFlowState advanceTo(DevStage nextStage) {
        Checks.isTrue(nextStage != null && nextStage != DevStage.PAUSED_FOR_USER,
            () -> new IllegalArgumentException("Target stage \"" + nextStage + "\" is invalid: expected active stage"));
        Checks.isTrue(currentStage != DevStage.PAUSED_FOR_USER,
            () -> new IllegalStateException("Flow \"" + flowId + "\" is paused: call resumeFromUser first"));
        assertTransitionAllowed(currentStage, nextStage);
        if (nextStage == DevStage.DELIVER) {
            assertDeliveryGatesSatisfied();
        }
        updateCompletedStages(currentStage, nextStage);
        currentStage = nextStage;
        return captureState();
    }

    /**
     * 在非终态边界挂起研发流程，交由人类程序员审阅或接管。
     *
     * <p>示例：{@code DevFlowState paused = engine.pauseForUser("等待确认数据库迁移方案");}
     */
    public synchronized DevFlowState pauseForUser(String reason) {
        String normalizedReason = Checks.isNotBlank(reason, () -> new IllegalArgumentException(
            "Pause reason \"" + reason + "\" is invalid: expected non-blank reason"));
        Checks.isTrue(currentStage != DevStage.DELIVER, () -> new IllegalStateException(
            "Flow \"" + flowId + "\" already reached terminal DELIVER: cannot pause completed flow"));
        if (currentStage != DevStage.PAUSED_FOR_USER) {
            stageBeforePause = currentStage;
        }
        currentStage = DevStage.PAUSED_FOR_USER;
        pauseReason = normalizedReason;
        return captureState();
    }

    /**
     * 在人类程序员确认后恢复执行，仅允许回到暂停前阶段、已完成的返工阶段或当前轨道的合法后继阶段。
     *
     * <p>示例：{@code DevFlowState resumed = engine.resumeFromUser(DevStage.IMPLEMENT);}
     */
    public synchronized DevFlowState resumeFromUser(DevStage targetStage) {
        Checks.isTrue(currentStage == DevStage.PAUSED_FOR_USER, () -> new IllegalStateException(
            "Flow \"" + flowId + "\" is in stage " + currentStage + ": expected PAUSED_FOR_USER"));
        DevStage restored = targetStage == null ? stageBeforePause : targetStage;
        assertResumeStageAllowed(restored);
        if (restored == DevStage.DELIVER) {
            assertDeliveryGatesSatisfied();
        }
        if (restored != stageBeforePause) {
            updateCompletedStages(stageBeforePause, restored);
        }
        currentStage = restored;
        pauseReason = "";
        return captureState();
    }

    /**
     * 返回当前研发流程的不可变状态快照。
     *
     * <p>示例：{@code DevFlowState current = engine.captureState();}
     */
    public synchronized DevFlowState captureState() {
        return new DevFlowState(flowId, track, currentStage, completedStages, pauseReason,
            List.copyOf(ledger.collectChangedPaths()));
    }

    private void updateCompletedStages(DevStage fromStage, DevStage toStage) {
        if (toStage.ordinal() < fromStage.ordinal()) {
            // 返工回退到更早阶段时，清理其后已失效的验证/审查完成标记。
            completedStages.removeIf(stage -> stage.ordinal() >= toStage.ordinal());
            return;
        }
        if (!completedStages.contains(fromStage)) {
            completedStages.add(fromStage);
        }
    }

    private void assertResumeStageAllowed(DevStage targetStage) {
        Map<DevStage, Set<DevStage>> table = activeTransitionTable();
        Checks.isTrue(targetStage != null && table.containsKey(targetStage), () -> new IllegalArgumentException(
            "Resume stage \"" + targetStage + "\" is invalid for " + track + ": expected one of " + table.keySet()));
        if (targetStage == stageBeforePause || completedStages.contains(targetStage)) {
            return;
        }
        assertTransitionAllowed(stageBeforePause, targetStage);
    }

    private void assertTransitionAllowed(DevStage fromStage, DevStage toStage) {
        Set<DevStage> allowed = activeTransitionTable().getOrDefault(fromStage, Set.of());
        Checks.isTrue(allowed.contains(toStage), () -> new IllegalStateException("Transition " + fromStage + " -> "
            + toStage + " is invalid for " + track + ": expected one of " + allowed));
    }

    private Map<DevStage, Set<DevStage>> activeTransitionTable() {
        return track == DevTrack.FAST_TRACK ? FAST_TRANSITIONS : FULL_TRANSITIONS;
    }

    private void assertDeliveryGatesSatisfied() {
        List<String> changedFiles = List.copyOf(ledger.collectChangedPaths());
        if (changedFiles.isEmpty()) {
            return;
        }
        Checks.isTrue(ledger.hasPassingVerificationAfterLastEdit(),
            () -> new IllegalStateException("Cannot enter DELIVER with changed files " + changedFiles
                + ": expected a passing VerifyOutcome recorded after the last edit"));
        Checks.isTrue(track != DevTrack.FULL_SDLC || ledger.hasPassingReviewAfterLastEdit(),
            () -> new IllegalStateException("Cannot enter DELIVER in FULL_SDLC with changed files " + changedFiles
                + ": expected ReviewVerdict.PASSED recorded after the last edit"));
    }
}
