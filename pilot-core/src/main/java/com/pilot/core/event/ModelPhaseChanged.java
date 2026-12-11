package com.pilot.core.event;

/**
 * 规划/执行双模型阶段切换事件：让前端直观展示当前是强模型规划、快模型执行还是回切复查。
 */
public record ModelPhaseChanged(String fromPhase, String toPhase, String model, String reason) implements SessionEvent {

    public ModelPhaseChanged {
        fromPhase = fromPhase == null ? "" : fromPhase;
        toPhase = toPhase == null ? "" : toPhase;
        model = model == null ? "" : model;
        reason = reason == null ? "" : reason;
    }

    @Override
    public EventType type() {
        return EventType.MODEL_PHASE_CHANGED;
    }
}
