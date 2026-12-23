package com.pilot.core.event;

import com.pilot.kit.util.Copies;

import java.util.List;

/**
 * 运行完成事件：携带结果摘要、变更文件、已执行验证项与计划完成度（计数采用 Integer 兼容无此字段的历史事件反序列化）
 */
public record RunCompleted(
        String summary,
        List<String> changedFiles,
        List<String> checks,
        Integer planDone,
        Integer planTotal,
        List<String> openSteps) implements SessionEvent {

    public RunCompleted {
        changedFiles = Copies.list(changedFiles);
        checks = Copies.list(checks);
        openSteps = Copies.list(openSteps);
        planDone = planDone == null ? 0 : Math.max(0, planDone);
        planTotal = Math.max(planDone, planTotal == null ? 0 : planTotal);
    }

    /**
     * 兼容不携带计划信息的历史调用与旧事件
     */
    public RunCompleted(String summary, List<String> changedFiles, List<String> checks) {
        this(summary, changedFiles, checks, 0, 0, List.of());
    }

    /**
     * 计划清单中是否仍有未完成步骤
     */
    public boolean planOpen() {
        return !openSteps.isEmpty();
    }

    @Override
    public EventType type() {
        return EventType.RUN_COMPLETED;
    }
}
