package com.pilot.kit.provider.model;

import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 协议无关的对话消息模型
 */
@Getter
@Setter
public class WireMessage {

    private String role; // 角色：system / user / assistant / tool
    private String content; // 文本正文
    private List<WireToolCall> toolCalls = List.of(); // 助手发起的工具调用列表
    private String toolCallId; // role=tool 时关联的 callId
    private String reasoning; // 思考过程文本
    private List<WireAttachment> attachments = List.of(); // 附带的图片或文件列表

    public WireMessage() {
    }

    public WireMessage(String role, String content, List<WireToolCall> toolCalls, String toolCallId,
                       String reasoning) {
        this(role, content, toolCalls, toolCallId, reasoning, List.of());
    }

    public WireMessage(String role, String content, List<WireToolCall> toolCalls, String toolCallId,
                       String reasoning, List<WireAttachment> attachments) {
        this.role = role;
        this.content = content;
        this.toolCalls = Copies.list(toolCalls);
        this.toolCallId = toolCallId;
        this.reasoning = reasoning;
        this.attachments = Copies.list(attachments);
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
