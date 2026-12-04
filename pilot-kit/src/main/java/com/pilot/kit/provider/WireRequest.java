package com.pilot.kit.provider;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 协议无关的模型请求载体（P3），供 {@link WireAdapter} 编码为各厂商具体线格式。
 */
public record WireRequest(String model, List<WireMessage> messages, List<WireTool> tools, Duration timeout,
    Duration idleTimeout, Map<String, Object> attributes) {
    public record WireMessage(String role, String content, List<WireToolCall> toolCalls, String toolCallId,
        String reasoning) {
        public static WireMessage system(String content) {
            return new WireMessage("system", content, List.of(), null, "");
        }

        public static WireMessage user(String content) {
            return new WireMessage("user", content, List.of(), null, "");
        }

        public static WireMessage assistant(String content, List<WireToolCall> toolCalls) {
            return new WireMessage("assistant", content, toolCalls == null ? List.of() : List.copyOf(toolCalls), null,
                "");
        }
    }

    public record WireTool(String name, String description, Map<String, Object> parameters) {
    }

    public record WireToolCall(String callId, String name, Map<String, Object> args) {
    }

    public WireRequest {
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
        timeout = timeout == null ? Duration.ofSeconds(90) : timeout;
        idleTimeout = idleTimeout == null ? timeout : idleTimeout;
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    public WireRequest withAttribute(String key, Object value) {
        var copy = new LinkedHashMap<>(attributes);
        copy.put(key, value);
        return new WireRequest(model, messages, tools, timeout, idleTimeout, copy);
    }
}
