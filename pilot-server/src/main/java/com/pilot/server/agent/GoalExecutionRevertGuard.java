package com.pilot.server.agent;

import static com.pilot.server.agent.GoalExecutionSupport.classifyGitRevert;
import static com.pilot.server.agent.GoalExecutionSupport.isCodePath;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.server.run.TaskControlService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 识别反复修改又撤回的情况。偶尔撤掉一部分先提醒，一直回到原点就停下来。
 */
@Slf4j
class GoalExecutionRevertGuard {

    private static final int MAX_REVERT_CYCLES_BEFORE_STOP = 3; // 连续改后撤销触发 NO_PROGRESS 熔断的上限
    private static final Set<String> COMMAND_TOOLS = Set.of(ToolNames.RUN_COMMAND, ToolNames.COMMAND_STATUS);

    private final PromptLibrary prompts; // 提示词模板库
    private String initialSourceVersion; // 本轮首请求基线源码版本
    private String lastRevertedVersion; // 最近一次回退落点版本
    private final Set<String> observedSourceVersions = new LinkedHashSet<>(); // 观测过的源码版本轨迹
    private boolean sawCodeEditSinceBaseline; // 自基线或上次撤销以来是否发生过代码修改
    private boolean partialRevertPendingBaseline; // 是否已有局部撤销等待判定是否回到基线
    private int revertCycleCount; // 连续改后撤销循环计数
    private boolean pendingAntiRevertGuidance; // 下次请求是否需要下发防撤销提醒
    private boolean revertedSinceLastReview; // 自上次核验以来是否发生过撤销

    GoalExecutionRevertGuard() {
        this(PromptLibrary.standard());
    }

    GoalExecutionRevertGuard(PromptLibrary prompts) {
        this.prompts = prompts == null ? PromptLibrary.standard() : prompts;
    }

    @Getter
    static class GuidanceResult {

        static final GuidanceResult NONE = new GuidanceResult(null, null);

        private final String guidance; // 注入下轮请求的防撤销提醒文案
        private final String stopReason; // 触发熔断时的 NO_PROGRESS 停止原因

        GuidanceResult(String guidance, String stopReason) {
            this.guidance = guidance;
            this.stopReason = stopReason;
        }
    }

    /** 只记第一次看到的版本，后面才能认出所有改动又被撤掉的情况。 */
    synchronized void ensureBaseline(String currentVersion) {
        if (initialSourceVersion == null) {
            initialSourceVersion = currentVersion;
            observedSourceVersions.add(initialSourceVersion);
        }
    }

    synchronized void onSteering() {
        resetCycleTracking();
    }

    /** 系统主动恢复检查点后，后续判断以恢复后的实际文件为准。 */
    synchronized void onRollbackApplied(String currentVersion) {
        observedSourceVersions.add(currentVersion);
        sawCodeEditSinceBaseline = !Objects.equals(currentVersion, initialSourceVersion);
    }

    /** 每次操作后比较版本，判断是否又回到了先前改过的状态。 */
    synchronized void track(String session, ToolCall call, ToolExecutor.Outcome outcome, String path,
        String actualCommand, String startVersion, String endVersion, List<TaskControlService.Evidence> deltaEntries,
        boolean skipTracking) {
        if (initialSourceVersion == null) {
            initialSourceVersion = startVersion;
            observedSourceVersions.add(initialSourceVersion);
        }
        // 新改动真正验证通过，之前那轮反复尝试就算告一段落。
        boolean returnedToBaseline = Objects.equals(endVersion, initialSourceVersion);
        if (!returnedToBaseline && deltaEntries.stream().anyMatch(GoalEvidence::isQualifyingVerification)) {
            resetCycleTracking();
        }
        trackCycleIfApplicable(session, call, outcome, path, actualCommand, startVersion, endVersion,
            returnedToBaseline, skipTracking);
        observedSourceVersions.add(endVersion);
    }

    private void trackCycleIfApplicable(String session, ToolCall call, ToolExecutor.Outcome outcome, String path,
        String actualCommand, String startVersion, String endVersion, boolean returnedToBaseline,
        boolean skipTracking) {
        if (skipTracking) return;
        boolean versionChanged = !Objects.equals(startVersion, endVersion);
        GoalExecutionPolicy.GitRevertKind gitRevert = COMMAND_TOOLS.contains(call.name())
            ? classifyGitRevert(actualCommand) : GoalExecutionPolicy.GitRevertKind.NONE;
        boolean modifiedCode = didModifyCode(call, outcome, path, versionChanged);
        updateCycleState(session, call.name(), gitRevert, endVersion, returnedToBaseline, versionChanged, modifiedCode);
    }

    /** 同一次回退只提醒一次，连续反复撤销到上限再停止。 */
    synchronized GuidanceResult consumeGuidance() {
        if (!pendingAntiRevertGuidance) return GuidanceResult.NONE;
        pendingAntiRevertGuidance = false;
        if (revertCycleCount >= MAX_REVERT_CYCLES_BEFORE_STOP) {
            String reason = "连续 " + revertCycleCount + " 次修改代码后又撤销回退，工作区仍未保留可验证的新改动，已停止以避免空转。请在保留局部改动的基础上针对具体报错增量修正。";
            return new GuidanceResult(null, reason);
        }
        String warning = revertCycleCount >= 2
            ? prompts.render("goal/revert-warning", Map.of("count", Integer.toString(revertCycleCount))).strip()
            : prompts.render("goal/revert-reminder", Map.of()).strip();
        return new GuidanceResult(warning, null);
    }

    /** 给续跑补一次防止重复撤销的提醒，已经退回起点时仍要强调。 */
    synchronized boolean consumeContinuationAntiRevert(String currentVersion) {
        boolean include =
            revertedSinceLastReview || (revertCycleCount > 0 && Objects.equals(currentVersion, initialSourceVersion));
        revertedSinceLastReview = false;
        return include;
    }

    private void resetCycleTracking() {
        revertCycleCount = 0;
        lastRevertedVersion = null;
        partialRevertPendingBaseline = false;
        pendingAntiRevertGuidance = false;
        revertedSinceLastReview = false;
    }

    /** 即使工具名叫编辑文件，也得有实际变化才记成改过代码。 */
    private boolean didModifyCode(ToolCall call, ToolExecutor.Outcome outcome, String path, boolean versionChanged) {
        if (!versionChanged && outcome.changedPaths().isEmpty()) {
            return false;
        }
        return outcome.changedPaths().stream().anyMatch(GoalExecutionSupport::isCodePath)
            || (ToolNames.FILE_EDITS.contains(call.name()) && isCodePath(path)
                && outcome.status() == ToolExecutor.OutcomeStatus.SUCCESS);
    }

    /** 区分只撤回局部修改和把整轮改动清空，后者才累计重来的次数。 */
    private void updateCycleState(String session, String toolName, GoalExecutionPolicy.GitRevertKind gitRevert,
        String endVersion, boolean returnedToBaseline, boolean versionChanged, boolean modifiedCode) {
        if (sawCodeEditSinceBaseline
            && (returnedToBaseline || (gitRevert != GoalExecutionPolicy.GitRevertKind.NONE && versionChanged))) {
            // 回到起点、批量撤销或再次退回同一版本，都说明在走回头路。
            boolean fullOrOscillating = returnedToBaseline || gitRevert == GoalExecutionPolicy.GitRevertKind.BULK
                || Objects.equals(endVersion, lastRevertedVersion);
            if (fullOrOscillating) {
                revertCycleCount++;
                partialRevertPendingBaseline = false;
            } else {
                // 先记下局部撤销，后面又退回起点才算完整的一次。
                partialRevertPendingBaseline = true;
            }
            lastRevertedVersion = endVersion;
            pendingAntiRevertGuidance = true;
            revertedSinceLastReview = true;
            sawCodeEditSinceBaseline = false;
            log.info("Detected edit-then-revert cycle: session={} count={} tool={} kind={} returnedToBaseline={}",
                session, revertCycleCount, toolName, gitRevert, returnedToBaseline);
        } else if (partialRevertPendingBaseline && returnedToBaseline) {
            revertCycleCount++;
            partialRevertPendingBaseline = false;
        } else if (modifiedCode && !returnedToBaseline) {
            // 已经转去改新代码，上次的局部撤销就不再累加。
            sawCodeEditSinceBaseline = true;
            partialRevertPendingBaseline = false;
        }
    }
}
