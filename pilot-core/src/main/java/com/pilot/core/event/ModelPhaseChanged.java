package com.pilot.core.event;

import com.pilot.kit.util.Copies;

/**
 * 规划与执行双模型阶段切换事件，用于前端展示当前处于规划、执行还是回切复查
 */
public record ModelPhaseChanged(
        String fromPhase,
        String toPhase,
        String model,
        String reason) implements SessionEvent {

    public ModelPhaseChanged {
        fromPhase = Copies.text(fromPhase);
        toPhase = Copies.text(toPhase);
        model = Copies.text(model);
        reason = Copies.text(reason);
    }

    @Override
    public EventType type() {
        return EventType.MODEL_PHASE_CHANGED;
    }
}
