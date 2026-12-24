package com.pilot.server.run;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import com.pilot.core.event.RunOutcome;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.TaskControlService.Acceptance;
import com.pilot.server.run.TaskControlService.CacheUsage;
import com.pilot.server.run.TaskControlService.Evidence;
import com.pilot.server.run.TaskControlService.Execution;
import com.pilot.server.run.TaskControlService.Requirements;
import com.pilot.server.run.TaskControlService.TaskContract;
import com.pilot.server.run.TaskControlService.Usage;

import lombok.Getter;

/**
 * 任务要求变了、模型跑完了或用户撤回验收时，在这里算出新的状态，由调用方决定何时保存。
 */
final class TaskControlServiceTransitions {

    private TaskControlServiceTransitions() {
    }

    /** 更新约束和验收条件；若要求有变化且已存在执行记录，则回退为中断态并使旧核验失效。 */
    static TaskContract applyUpdate(TaskContract task, List<String> constraints, List<Acceptance> acceptance) {
        Requirements requirements = new Requirements(constraints, acceptance);
        String status = task.status();
        // 已交给用户验收的任务，勾选或撤销一项都可能改变完成状态。
        if (WireEnum.in(status, TaskControlStatus.AWAITING_REVIEW, TaskControlStatus.COMPLETED)) {
            status = reviewedStatus(requirements.acceptance()).name();
        }
        // 只补证据不算改需求，改了约束或验收文字才要重新做核验。
        boolean changed = !task.constraints().equals(requirements.constraints())
            || !acceptanceTexts(task.acceptance()).equals(acceptanceTexts(requirements.acceptance()));
        if (changed && task.execution() != null) {
            status = TaskControlStatus.INTERRUPTED.name();
        }
        return new TaskContract(task.taskId(), task.originalGoal(), requirements.constraints(),
            requirements.acceptance(), task.corrections(), status,
            changed ? invalidate(task.execution()) : task.execution(), task.automation());
    }

    /** 直接执行被打断后，记下停下来的原因，已有结论就不再覆盖。 */
    static Execution settleDirectRun(TaskContract task, RunOutcome outcome, String detail) {
        if (task == null || task.execution() == null || !ExecutionMode.DIRECT.is(task.execution().mode())
            || !WireEnum.in(task.execution().phase(), ExecutionPhase.EXECUTING, ExecutionPhase.VERIFYING)
            || outcome == null || outcome == RunOutcome.COMPLETED) {
            return null;
        }
        // 当前停在哪儿要保留下来，等用户输入和自动核验失败的处理方式不同。
        ExecutionPhase phase = switch (outcome) {
            case BLOCKED -> ExecutionPhase.BLOCKED;
            case NEED_INPUT -> ExecutionPhase.NEED_INPUT;
            case WAITING -> ExecutionPhase.WAIT;
            case NO_PROGRESS -> ExecutionPhase.NO_PROGRESS;
            case VERIFICATION_FAILED, REVIEW_UNAVAILABLE -> ExecutionPhase.VERIFICATION_FAILED;
            default -> ExecutionPhase.UNVERIFIED;
        };
        // 有具体原因就记下具体原因，没写时至少留下退出类型。
        String gap = detail == null || detail.isBlank() ? outcome.name() : detail.strip();
        return task.execution().withPhase(phase.name(), gap);
    }

    /** 任务准备结束时，先看工作是否已经做完，再判断还要不要用户验收。 */
    static TaskContract finish(TaskContract task) {
        if (task == null) return null;
        Execution execution = task.execution();
        // 只是这一轮停止了，任务还没达到结束条件时仍要允许继续。
        if (execution != null && !ExecutionPhase.VERIFIED.is(execution.phase()) && !execution.directFinished()) {
            return withStatus(task, TaskControlStatus.INTERRUPTED.name());
        }
        if (task.automation() == null || execution == null || !ExecutionPhase.VERIFIED.is(execution.phase())) {
            return withStatus(task, reviewedStatus(task.acceptance()).name());
        }
        // 只有自动化任务确实通过核验才能代为勾选，附上的编号也只取成功的证据。
        String evidence = "自动核验通过；证据：" + execution.evidence().stream()
            .filter(e -> EvidenceStatus.SUCCESS.is(e.status())).map(Evidence::id).collect(Collectors.joining(", "));
        List<Acceptance> checked =
            task.acceptance().stream().map(a -> new Acceptance(a.text(), true, evidence)).toList();
        return new TaskContract(task.taskId(), task.originalGoal(), task.constraints(), checked, task.corrections(),
            TaskControlStatus.COMPLETED.name(), execution, task.automation());
    }

    /** 证据过期后撤销人工验收勾选，保留原验收文案和证据；若原本无勾选则返回 revokedCount=0。 */
    static RevokeResult revokeStaleAcceptance(TaskContract task) {
        if (task == null) {
            return new RevokeResult(null, 0);
        }
        int checkedCount = (int)task.acceptance().stream().filter(item -> Boolean.TRUE.equals(item.checked())).count();
        if (checkedCount == 0) {
            return new RevokeResult(task, 0);
        }
        List<Acceptance> acceptance =
            task.acceptance().stream().map(item -> new Acceptance(item.text(), false, item.evidence())).toList();
        // 只有原先已完成的任务需要退回待验收，执行中任务保持原状态
        String status =
            TaskControlStatus.COMPLETED.is(task.status()) ? TaskControlStatus.AWAITING_REVIEW.name() : task.status();
        TaskContract updated = new TaskContract(task.taskId(), task.originalGoal(), task.constraints(), acceptance,
            task.corrections(), status, task.execution(), task.automation());
        return new RevokeResult(updated, checkedCount);
    }

    /** 追加用户纠正记录并重置勾选状态与旧核验结果。 */
    static TaskContract applyCorrection(TaskContract task, String text) {
        List<String> corrections = new ArrayList<>(task.corrections());
        corrections.add(Checks.isNotBlank(text, "纠正内容不能为空"));
        // 方向变更后保留既有验收证据供回看，但需重新确认
        List<Acceptance> acceptance =
            task.acceptance().stream().map(item -> new Acceptance(item.text(), false, item.evidence())).toList();
        return new TaskContract(task.taskId(), task.originalGoal(), task.constraints(), acceptance, corrections,
            TaskControlStatus.ACTIVE.name(), invalidate(task.execution()), task.automation());
    }

    /** 只有因为预算用完才停下的任务，可以从当前进度再给一段预算。 */
    static Execution extendBudget(TaskContract task) {
        Execution current = task.execution();
        if (current == null || !TaskControlStatus.BUDGET_LIMITED.is(task.status())) {
            return null;
        }
        // 在已有累计用量上划出新起点，历史消耗还要显示，不能直接清零。
        Usage usage = current.usage();
        Usage nextUsage = new Usage(usage.inputTokens(), usage.outputTokens(), usage.reasoningTokens(),
            usage.inputTokens(), usage.outputTokens(), usage.continuationRounds(),
            new CacheUsage(usage.cache().cachedInputTokens(), usage.cache().cachedInputTokens()));
        // 请求次数和运行时长也从当前累计值重新起算，之前的进度与证据照旧。
        return new Execution(current.mode(), current.reason(), current.criteria(), current.unknowns(),
            current.requests(), current.activeMillis(), current.evidence(), ExecutionPhase.EXECUTING.name(),
            current.gap(), current.idleReviews(), current.progress(), current.requests(), current.activeMillis(),
            current.assessmentVersion(), nextUsage, current.changedPaths(), current.nextAction(),
            current.expectedObservation(), current.budgetSegments() + 1);
    }

    static TaskContract withStatus(TaskContract task, String status) {
        return new TaskContract(task.taskId(), task.originalGoal(), task.constraints(), task.acceptance(),
            task.corrections(), status, task.execution(), task.automation());
    }

    /** 用户改了方向，清掉旧的完成条件、核验记录和证据，从新要求重新开始。 */
    static Execution invalidate(Execution old) {
        if (old == null) {
            return null;
        }
        return old.withMode(ExecutionMode.DIRECT.name(), "任务要求已更新，按最新要求重新执行", List.of(), List.of())
            .withEvidence(List.of()).withPhase(ExecutionPhase.EXECUTING.name(), "").withReview(0, "", "", "");
    }

    /** 只比对任务身份和用户要求，验收勾选与证据变化不影响这次比较。 */
    static boolean matchesRequirements(TaskContract current, TaskContract expected) {
        return current.taskId().equals(expected.taskId()) && current.constraints().equals(expected.constraints())
            && current.corrections().equals(expected.corrections())
            && acceptanceTexts(current.acceptance()).equals(acceptanceTexts(expected.acceptance()));
    }

    /** 验收条件全部勾选且带有效证据才算完成，否则停在待复核。 */
    static TaskControlStatus reviewedStatus(List<Acceptance> acceptance) {
        boolean allChecked = acceptance.stream().allMatch(item -> item.checked() && !item.evidence().isBlank());
        return allChecked ? TaskControlStatus.COMPLETED : TaskControlStatus.AWAITING_REVIEW;
    }

    /** 可以不设约束，填了就不能只留空白。 */
    static List<String> normalizeConstraints(List<String> constraints) {
        if (constraints == null) {
            return List.of();
        }
        return constraints.stream().map(value -> Checks.isNotBlank(value, "约束内容不能为空")).toList();
    }

    /** 同一个文件多次改动只记一次，固定顺序后也方便比较前后两份记录。 */
    static List<String> normalizePaths(List<String> changedPaths) {
        if (changedPaths == null) {
            return List.of();
        }
        return changedPaths.stream().filter(Objects::nonNull).map(String::strip).filter(value -> !value.isBlank())
            .distinct().sorted().toList();
    }

    static long nonNeg(Long value) {
        return value == null ? 0L : Math.max(0L, value);
    }

    private static List<String> acceptanceTexts(List<Acceptance> acceptance) {
        return acceptance.stream().map(Acceptance::text).toList();
    }

    @Getter
    static class RevokeResult {
        private final TaskContract updated; // 撤销勾选后的最新任务契约
        private final int revokedCount; // 本次实际撤销的验收条目数量

        RevokeResult(TaskContract updated, int revokedCount) {
            this.updated = updated;
            this.revokedCount = revokedCount;
        }
    }
}
