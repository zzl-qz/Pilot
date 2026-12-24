package com.pilot.server.agent;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.TaskControlService;

import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * 一次运行结束时的进展快照：通过已完成步骤、已改文件路径与稳定检查结果判断预算分段续跑是否真正推进。
 */
@Getter
@EqualsAndHashCode
class BudgetProgress {

    private final Set<String> completedSteps; // 已完成的计划步骤标题集合
    private final Set<String> changedPaths; // 本轮累计修改的文件路径集合
    private final Set<List<String>> checks; // 稳定检查结果签名（命令、源码版本、状态）

    BudgetProgress(Set<String> completedSteps, Set<String> changedPaths, Set<List<String>> checks) {
        this.completedSteps = completedSteps == null ? Set.of() : Set.copyOf(completedSteps);
        this.changedPaths = changedPaths == null ? Set.of() : Set.copyOf(changedPaths);
        this.checks = checks == null ? Set.of() : Set.copyOf(checks);
    }

    /** 记下做完的步骤、改过的文件和各项检查的最后结果，给下一段做对照。 */
    static BudgetProgress from(List<PlanItem> plan, TaskControlService.TaskContract task) {
        List<PlanItem> items = plan == null ? List.of() : plan;
        Set<String> done = items.stream().filter(PlanItem::done).map(PlanItem::step).collect(Collectors.toSet());
        TaskControlService.Execution execution = task == null ? null : task.execution();
        if (execution == null) {
            return new BudgetProgress(done, Set.of(), Set.of());
        }
        // 同一个检查对同一份源码得到同样结果，即使重跑时间或任务 ID 不同，也不算新证据
        Set<List<String>> checks = GoalEvidence.latestChecks(execution.evidence()).entrySet().stream()
            .filter(entry -> WireEnum.in(entry.getValue().status(), EvidenceStatus.SUCCESS,
                EvidenceStatus.PERMANENT_FAILURE))
            .map(entry -> List.of(entry.getKey(), entry.getValue().endVersion(), entry.getValue().status()))
            .collect(Collectors.toSet());
        return new BudgetProgress(done, Set.copyOf(execution.changedPaths()), checks);
    }

    /** 任一项有新增才算前进，删掉一项或调整顺序都不算。 */
    boolean advancedFrom(BudgetProgress before) {
        BudgetProgress previous = Checks.isNotNull(before, "before 不能为空");
        return !previous.completedSteps.containsAll(completedSteps) || !previous.changedPaths.containsAll(changedPaths)
            || !previous.checks.containsAll(checks);
    }
}
