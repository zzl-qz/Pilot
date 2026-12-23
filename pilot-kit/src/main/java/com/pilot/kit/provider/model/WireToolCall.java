package com.pilot.kit.provider.model;

import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/**
 * 模型返回或历史消息中的单次工具调用
 */
@Getter
@Setter
public class WireToolCall {

    private String callId; // 本次调用唯一标识
    private String name; // 目标工具名
    private Map<String, Object> args; // 调用入参
    private String thoughtSignature = ""; // 思考链签名（如 Gemini thoughtSignature）

    public WireToolCall() {
    }

    public WireToolCall(String callId, String name, Map<String, Object> args) {
        this(callId, name, args, "");
    }

    public WireToolCall(String callId, String name, Map<String, Object> args, String thoughtSignature) {
        this.callId = callId;
        this.name = name;
        this.args = args;
        this.thoughtSignature = Copies.text(thoughtSignature);
    }
}
