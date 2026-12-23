package com.pilot.core.event;

import com.pilot.core.plan.PlanItem;
import com.pilot.kit.util.Copies;

import java.util.List;

/**
 * 非完全成功终态事件（部分交付、阻塞、等待用户、预算用尽等），保留改动、证据、阻塞项与下一步动作以便继续
 */
public record RunEnded(
        RunOutcome outcome,
        String code,
        String summary,
        List<String> changedFiles,
        List<String> checks,
        Integer planDone,
        Integer planTotal,
        List<String> openSteps,
        List<String> blockedSteps,
        List<String> nextActions,
        Boolean resumable) implements SessionEvent {

    public RunEnded {
        outcome = outcome == null ? RunOutcome.PARTIAL : outcome;
        code = Copies.trimmed(code);
        summary = Copies.text(summary);
        changedFiles = Copies.list(changedFiles);
        checks = Copies.list(checks);
        openSteps = Copies.list(openSteps);
        blockedSteps = Copies.list(blockedSteps);
        nextActions = Copies.list(nextActions);
        planDone = planDone == null ? 0 : Math.max(0, planDone);
        planTotal = Math.max(planDone, planTotal == null ? 0 : planTotal);
        resumable = resumable == null ? outcome.resumable() : resumable;
    }

    /**
     * 根据计划快照自动汇总完成度、未完成项与阻塞项
     */
    public static RunEnded of(
            RunOutcome outcome,
            String code,
            String summary,
            List<String> changedFiles,
            List<String> checks,
            List<PlanItem> plan,
            List<String> nextActions) {
        List<PlanItem> items = plan == null ? List.of() : plan;
        int done = (int) items.stream().filter(PlanItem::done).count();
        List<String> open = items.stream().filter(PlanItem::open).map(PlanItem::step).toList();
        List<String> blocked = items.stream().filter(PlanItem::blocked).map(PlanItem::step).toList();
        return new RunEnded(
                outcome, code, summary, changedFiles, checks, done, items.size(), open, blocked, nextActions,
                outcome.resumable());
    }

    @Override
    public EventType type() {
        return EventType.RUN_ENDED;
    }
}
