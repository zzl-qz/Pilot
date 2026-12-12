package com.pilot.core.event;

import com.pilot.kit.schema.Param;
import com.pilot.kit.util.Copies;

/**
 * `/boost` 深度推理对照假设与证伪账本事件。
 */
public record HypothesisUpdated(String hypothesisId, String title, String status, String falsificationCriteria,
    String evidence, int round, @Param(required = false) String evidenceCallId,
    @Param(required = false) int evidenceVersion, @Param(required = false) String reason) implements SessionEvent {

    public HypothesisUpdated(String hypothesisId, String title, String status, String falsificationCriteria,
        String evidence, int round) {
        this(hypothesisId, title, status, falsificationCriteria, evidence, round, "", 0, "");
    }

    public HypothesisUpdated {
        hypothesisId = hypothesisId == null ? "" : hypothesisId;
        title = title == null ? "" : title;
        status = status == null ? "OPEN" : status;
        falsificationCriteria = falsificationCriteria == null ? "" : falsificationCriteria;
        evidence = evidence == null ? "" : evidence;
        evidenceCallId = Copies.text(evidenceCallId);
        reason = Copies.text(reason);
    }

    @Override
    public EventType type() {
        return EventType.HYPOTHESIS_UPDATED;
    }
}
