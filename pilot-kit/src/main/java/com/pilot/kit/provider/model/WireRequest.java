package com.pilot.kit.provider.model;

import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用模型请求对象：把不同厂商共有的模型名、对话历史、工具清单和超时配置收口到一起
 */
@Getter
@Setter
public class WireRequest {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(90); // 未显式指定超时时的默认 90 秒兜底

    private String model; // 目标模型名
    private List<WireMessage> messages = List.of(); // 完整对话消息列表
    private List<WireTool> tools = List.of(); // 可用工具声明列表
    private Duration timeout = DEFAULT_TIMEOUT; // 单次请求总超时
    private Duration idleTimeout = DEFAULT_TIMEOUT; // 流式读取空闲超时
    private Map<String, Object> attributes = Map.of(); // 扩展属性（如 maxOutputTokens、thinkingMode）

    public WireRequest() {
    }

    public WireRequest(String model, List<WireMessage> messages, List<WireTool> tools, Duration timeout,
                       Duration idleTimeout, Map<String, Object> attributes) {
        this.model = model;
        this.messages = Copies.list(messages);
        this.tools = Copies.list(tools);
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        this.idleTimeout = idleTimeout == null ? this.timeout : idleTimeout;
        this.attributes = Copies.map(attributes);
    }

    /**
     * 基于当前请求复制一份并追加或覆盖指定扩展属性
     */
    public WireRequest withAttribute(String key, Object value) {
        Map<String, Object> copy = new LinkedHashMap<>(attributes);
        copy.put(key, value);
        return new WireRequest(model, messages, tools, timeout, idleTimeout, copy);
    }
}
