package com.pilot.server.agent;

import java.util.List;

import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.run.RunStarter.QueuedMessage;

import tools.jackson.databind.ObjectMapper;

/**
 * 排队消息在 {@code queued_messages.content} 中的统一 JSON 编解码工具。
 */
final class QueuedMessageCodec {

    private static final ObjectMapper MAPPER = Jsons.mapper(); // 共享 JSON 序列化器

    private QueuedMessageCodec() {
    }

    static String encode(QueuedMessage item) {
        return MAPPER.writeValueAsString(Checks.isNotNull(item, "排队消息不能为空"));
    }

    /** 旧消息损坏时保留队列中的位置，请用户重发，后面的消息还能照常读。 */
    static QueuedMessage decode(String raw) {
        if (raw == null || raw.isBlank()) {
            return new QueuedMessage("", List.of(), List.of());
        }
        try {
            return MAPPER.readValue(raw, QueuedMessage.class);
        } catch (RuntimeException e) {
            return new QueuedMessage("（这条排队消息已损坏，请重新发送）", List.of(), List.of());
        }
    }
}
