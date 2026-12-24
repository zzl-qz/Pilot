package com.pilot.server.agent;

import static com.pilot.server.agent.GoalExecutionSupport.classifyGitRevert;
import static com.pilot.server.agent.GoalExecutionSupport.isCodePath;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.server.run.TaskControlService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 工作区“修改后又撤销回退”防空转守卫：识别全量/局部撤销震荡并在连续达到上限时触发熔断。
 */
@Slf4j
class GoalExecutionRevertGuard {

    private static final int MAX_REVERT_CYCLES_BEFORE_STOP = 3; // 连续改后撤销触发 NO_PROGRESS 熔断的上限
    private static final Set<String> COMMAND_TOOLS = Set.of(ToolNames.RUN_COMMAND, ToolNames.COMMAND_STATUS);

    private String initialSourceVersion; // 本轮首请求基线源码版本
    private String lastRevertedVersion; // 最近一次回退落点版本
    private final Set<String> observedSourceVersions = new LinkedHashSet<>(); // 观测过的源码版本轨迹
    private boolean sawCodeEditSinceBaseline; // 自基线或上次撤销以来是否发生过代码修改
    private boolean partialRevertPendingBaseline; // 是否已有局部撤销等待判定是否回到基线
    private int revertCycleCount; // 连续改后撤销循环计数
    private boolean pendingAntiRevertGuidance; // 下次请求是否需要下发防撤销提醒
    private boolean revertedSinceLastReview; // 自上次核验以来是否发生过撤销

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

    synchronized void ensureBaseline(String currentVersion) {
        if (initialSourceVersion == null) {
            initialSourceVersion = currentVersion;
            observedSourceVersions.add(initialSourceVersion);
        }
    }

    synchronized void onSteering() {
        resetCycleTracking();
    }

    synchronized void onRollbackApplied(String currentVersion) {
        observedSourceVersions.add(currentVersion);
        sawCodeEditSinceBaseline = !Objects.equals(currentVersion, initialSourceVersion);
    }

    synchronized void track(String session, ToolCall call, ToolExecutor.Outcome outcome, String path,
        String actualCommand, String startVersion, String endVersion, List<TaskControlService.Evidence> deltaEntries,
        boolean skipTracking) {
        if (initialSourceVersion == null) {
            initialSourceVersion = startVersion;
            observedSourceVersions.add(initialSourceVersion);
        }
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

    synchronized GuidanceResult consumeGuidance() {
        if (!pendingAntiRevertGuidance) return GuidanceResult.NONE;
        pendingAntiRevertGuidance = false;
        if (revertCycleCount >= MAX_REVERT_CYCLES_BEFORE_STOP) {
            String reason = "连续 " + revertCycleCount + " 次修改代码后又撤销回退，工作区仍未保留可验证的新改动，已停止以避免空转。请在保留局部改动的基础上针对具体报错增量修正。";
            return new GuidanceResult(null, reason);
        }
        String warning = revertCycleCount >= 2
            ? "【运行时防空转警告（第 " + revertCycleCount + " 次撤销回退）】你已连续 " + revertCycleCount
                + " 次修改代码后又撤销回退，继续清空重来将在下一次直接触发 NO_PROGRESS 熔断停止。立即停止使用 git checkout --、git restore、git reset 或批量删除来清空进度；请保留当前局部改动，先修通目标模块编译与 lint，再用最贴近的定向测试逐点迭代。"
            : "【运行时防空转提醒】检测到你刚撤销或清空了已修改的代码。请勿使用 git checkout --、git restore、git reset 或删除未完工实现把工作区清回干净重来；遇到编译错误、Checkstyle/lint 规范或单测失败时，保留现有局部改动，针对具体报错逐点增量修正并用定向单测验证。";
        return new GuidanceResult(warning, null);
    }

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

    private boolean didModifyCode(ToolCall call, ToolExecutor.Outcome outcome, String path, boolean versionChanged) {
        if (!versionChanged && outcome.changedPaths().isEmpty()) {
            return false;
        }
        return outcome.changedPaths().stream().anyMatch(GoalExecutionSupport::isCodePath)
            || (ToolNames.FILE_EDITS.contains(call.name()) && isCodePath(path)
                && outcome.status() == ToolExecutor.OutcomeStatus.SUCCESS);
    }

    private void updateCycleState(String session, String toolName, GoalExecutionPolicy.GitRevertKind gitRevert,
        String endVersion, boolean returnedToBaseline, boolean versionChanged, boolean modifiedCode) {
        if (sawCodeEditSinceBaseline
            && (returnedToBaseline || (gitRevert != GoalExecutionPolicy.GitRevertKind.NONE && versionChanged))) {
            boolean fullOrOscillating = returnedToBaseline || gitRevert == GoalExecutionPolicy.GitRevertKind.BULK
                || Objects.equals(endVersion, lastRevertedVersion);
            if (fullOrOscillating) {
                revertCycleCount++;
                partialRevertPendingBaseline = false;
            } else {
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
            sawCodeEditSinceBaseline = true;
            partialRevertPendingBaseline = false;
        }
    }
}
