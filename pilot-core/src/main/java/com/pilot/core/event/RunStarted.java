package com.pilot.core.event;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 一次运行开始：携带触发这次运行的用户输入与可选推理力度。 */
public record RunStarted(String input, java.util.List<com.pilot.core.message.Attachment> attachments,
    java.util.List<Integer> imagePositions,
    @JsonInclude(JsonInclude.Include.NON_NULL) String reasoningEffort) implements SessionEvent {
    public RunStarted(String input) {
        this(input, java.util.List.of(), java.util.List.of(), null);
    }

    public RunStarted(String input, java.util.List<com.pilot.core.message.Attachment> attachments) {
        this(input, attachments, java.util.List.of(), null);
    }

    public RunStarted(String input, java.util.List<com.pilot.core.message.Attachment> attachments,
        java.util.List<Integer> imagePositions) {
        this(input, attachments, imagePositions, null);
    }

    public RunStarted {
        attachments = attachments == null ? java.util.List.of() : java.util.List.copyOf(attachments);
        imagePositions = imagePositions == null ? java.util.List.of() : java.util.List.copyOf(imagePositions);
        reasoningEffort = reasoningEffort == null || reasoningEffort.isBlank() ? null : reasoningEffort.strip();
    }

    @Override
    public EventType type() {
        return EventType.RUN_STARTED;
    }
}
