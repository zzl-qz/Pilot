package com.pilot.kit.provider;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.kit.util.Copies;

/**
 * 协议无关的模型请求载体（P3），供 {@link WireAdapter} 编码为各厂商具体线格式。
 */
public record WireRequest(String model, List<WireMessage> messages, List<WireTool> tools, Duration timeout,
    Duration idleTimeout, Map<String, Object> attributes) {
    public record WireAttachment(String mediaType, String base64Data, String name) {
        public WireAttachment {
            mediaType = Copies.text(mediaType);
            base64Data = Copies.text(base64Data);
            name = Copies.text(name);
        }
    }

    public record WireMessage(String role, String content, List<WireToolCall> toolCalls, String toolCallId,
        String reasoning, List<WireAttachment> attachments) {
        public WireMessage {
            toolCalls = Copies.list(toolCalls);
            attachments = Copies.list(attachments);
        }

        public WireMessage(String role, String content, List<WireToolCall> toolCalls, String toolCallId,
            String reasoning) {
            this(role, content, toolCalls, toolCallId, reasoning, List.of());
        }

        public static WireMessage system(String content) {
            return new WireMessage("system", content, List.of(), null, "", List.of());
        }

        public static WireMessage user(String content) {
            return new WireMessage("user", content, List.of(), null, "", List.of());
        }

        public static WireMessage assistant(String content, List<WireToolCall> toolCalls) {
            return new WireMessage("assistant", content, Copies.list(toolCalls), null, "", List.of());
        }
    }

    public record WireTool(String name, String description, Map<String, Object> parameters) {
    }

    public record WireToolCall(String callId, String name, Map<String, Object> args, String thoughtSignature) {
        public WireToolCall {
            thoughtSignature = Copies.text(thoughtSignature);
        }

        public WireToolCall(String callId, String name, Map<String, Object> args) {
            this(callId, name, args, "");
        }
    }

    public WireRequest {
        messages = Copies.list(messages);
        tools = Copies.list(tools);
        timeout = timeout == null ? Duration.ofSeconds(90) : timeout;
        idleTimeout = idleTimeout == null ? timeout : idleTimeout;
        attributes = Copies.map(attributes);
    }

    public WireRequest withAttribute(String key, Object value) {
        var copy = new LinkedHashMap<>(attributes);
        copy.put(key, value);
        return new WireRequest(model, messages, tools, timeout, idleTimeout, copy);
    }
}
