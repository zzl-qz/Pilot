package com.pilot.core.event;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 上下文压缩事件：早期消息被折叠为交接摘要
 */
public record ContextCompacted(
        int coveredMessages,
        int charactersBefore,
        int charactersAfter,
        String summary) implements SessionEvent {

    public ContextCompacted {
        Checks.isTrue(coveredMessages >= 0, "coveredMessages 不能为负数");
        Checks.isTrue(charactersBefore >= 0 && charactersAfter >= 0, "字符计数不能为负数");
        summary = Copies.text(summary);
    }

    @Override
    public EventType type() {
        return EventType.CONTEXT_COMPACTED;
    }
}
