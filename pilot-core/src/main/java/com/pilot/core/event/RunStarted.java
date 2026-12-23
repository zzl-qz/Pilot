package com.pilot.core.event;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.core.message.Attachment;
import com.pilot.kit.util.Copies;

import java.util.List;

/**
 * 运行开始事件：携带用户输入、附件、图片位置及可选推理力度
 */
public record RunStarted(
        String input,
        List<Attachment> attachments,
        List<Integer> imagePositions,
        @JsonInclude(JsonInclude.Include.NON_NULL) String reasoningEffort) implements SessionEvent {

    public RunStarted(String input) {
        this(input, List.of(), List.of(), null);
    }

    public RunStarted(String input, List<Attachment> attachments) {
        this(input, attachments, List.of(), null);
    }

    public RunStarted(String input, List<Attachment> attachments, List<Integer> imagePositions) {
        this(input, attachments, imagePositions, null);
    }

    public RunStarted {
        attachments = Copies.list(attachments);
        imagePositions = Copies.list(imagePositions);
        reasoningEffort = reasoningEffort == null || reasoningEffort.isBlank() ? null : reasoningEffort.strip();
    }

    @Override
    public EventType type() {
        return EventType.RUN_STARTED;
    }
}
