package com.pilot.core.event;

/**
 * `/boost` 深度推理对照假设与证伪账本事件。
 */
public record HypothesisUpdated(String hypothesisId, String title, String status, String falsificationCriteria,
    String evidence, int round) implements SessionEvent {

    public HypothesisUpdated {
        hypothesisId = hypothesisId == null ? "" : hypothesisId;
        title = title == null ? "" : title;
        status = status == null ? "OPEN" : status;
        falsificationCriteria = falsificationCriteria == null ? "" : falsificationCriteria;
        evidence = evidence == null ? "" : evidence;
    }

    @Override
    public EventType type() {
        return EventType.HYPOTHESIS_UPDATED;
    }
}
