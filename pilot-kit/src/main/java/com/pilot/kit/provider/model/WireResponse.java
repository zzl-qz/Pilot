package com.pilot.kit.provider.model;

import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 协议无关的模型响应结果模型
 */
@Getter
@Setter
public class WireResponse {

    private String content = ""; // 最终文本回复
    private List<WireToolCall> toolCalls = List.of(); // 模型请求执行的工具调用列表
    private String reasoning = ""; // 汇总后的思考文本
    private String finishReason = "stop"; // 结束原因（stop / tool_calls / incomplete 等）
    private WireUsage usage = WireUsage.EMPTY; // 本次调用 Token 用量统计

    public WireResponse() {
    }

    public WireResponse(String content, List<WireToolCall> toolCalls, String reasoning,
                        String finishReason, WireUsage usage) {
        this.content = Copies.text(content);
        this.toolCalls = Copies.list(toolCalls);
        this.reasoning = Copies.text(reasoning);
        this.finishReason = finishReason == null ? "stop" : finishReason;
        this.usage = usage == null ? WireUsage.EMPTY : usage;
    }
}
