package com.pilot.core.event;

import com.pilot.kit.util.Copies;

import java.util.List;

/**
 * 计划清单更新事件（携带完整步骤列表与可选更新说明，前端直接整体重绘）
 */
public record PlanUpdated(List<PlanItemPayload> plan, String explanation) implements SessionEvent {

    public PlanUpdated {
        plan = Copies.list(plan);
        explanation = Copies.text(explanation);
    }

    @Override
    public EventType type() {
        return EventType.PLAN_UPDATED;
    }

    /**
     * 事件协议层计划项（与 core.plan.PlanItem 字段对齐，隔离内部领域模型）
     */
    public record PlanItemPayload(String step, String status, String note, String verification) {

        public PlanItemPayload {
            note = Copies.text(note);
            verification = Copies.text(verification);
        }

        public PlanItemPayload(String step, String status) {
            this(step, status, "", "");
        }

        public PlanItemPayload(String step, String status, String note) {
            this(step, status, note, "");
        }
    }
}
