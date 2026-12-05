package com.pilot.server.agent;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.util.WireEnum;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.TaskControlService;

/**
 * 一次运行结束时的进展快照，用来判断预算分段续跑有没有真的推进：
 * 完成的计划步骤、改过的文件、以及同一个检查得到的稳定结果。
 */
record BudgetProgress(Set<String> completedSteps, Set<String> changedPaths, Set<List<String>> checks) {
    static BudgetProgress from(List<PlanItem> plan, TaskControlService.TaskContract task) {
        Set<String> done = plan.stream().filter(PlanItem::done).map(PlanItem::step).collect(Collectors.toSet());
        TaskControlService.Execution execution = task == null ? null : task.execution();
        if (execution == null) {
            return new BudgetProgress(done, Set.of(), Set.of());
        }
        // 同一个检查对同一份源码得到同样的结果，即使重跑时间、任务 ID 不同，也不算新证据。
        Set<List<String>> checks = GoalEvidence.latestChecks(execution.evidence()).entrySet().stream().filter(
            entry -> WireEnum.in(entry.getValue().status(), EvidenceStatus.SUCCESS, EvidenceStatus.PERMANENT_FAILURE))
            .map(entry -> List.of(entry.getKey(), entry.getValue().endVersion(), entry.getValue().status()))
            .collect(Collectors.toSet());
        return new BudgetProgress(done, Set.copyOf(execution.changedPaths()), checks);
    }

    boolean advancedFrom(BudgetProgress before) {
        return !before.completedSteps.containsAll(completedSteps) || !before.changedPaths.containsAll(changedPaths)
            || !before.checks.containsAll(checks);
    }
}
