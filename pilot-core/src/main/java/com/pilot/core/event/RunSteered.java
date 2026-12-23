package com.pilot.core.event;

import com.pilot.core.message.Attachment;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.List;

/**
 * 当前运行在安全边界消费的引导消息事件，包含原始附件与图片位置
 */
public record RunSteered(
        String input,
        List<Attachment> attachments,
        List<Integer> imagePositions) implements SessionEvent {

    public RunSteered(String input) {
        this(input, List.of(), List.of());
    }

    public RunSteered {
        attachments = Copies.list(attachments);
        imagePositions = Copies.list(imagePositions);
        input = Copies.trimmed(input);
        Checks.isTrue(!input.isBlank() || !attachments.isEmpty(), "input 与 attachments 不能同时为空");
    }

    @Override
    public EventType type() {
        return EventType.RUN_STEERED;
    }
}
