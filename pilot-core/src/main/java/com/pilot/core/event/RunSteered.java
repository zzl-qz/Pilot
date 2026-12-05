package com.pilot.core.event;

import java.util.List;

import com.pilot.core.message.Attachment;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/** 当前运行在安全边界消费的引导消息，包含原始图片与位置。 */
public record RunSteered(String input, List<Attachment> attachments,
    List<Integer> imagePositions) implements SessionEvent {
    public RunSteered(String input) {
        this(input, List.of(), List.of());
    }

    public RunSteered {
        attachments = Copies.list(attachments);
        imagePositions = Copies.list(imagePositions);
        input = Copies.trimmed(input);
        Checks.isTrue(!input.isBlank() || !attachments.isEmpty(),
            () -> new IllegalArgumentException("input must not be blank"));
    }

    @Override
    public EventType type() {
        return EventType.RUN_STEERED;
    }
}
