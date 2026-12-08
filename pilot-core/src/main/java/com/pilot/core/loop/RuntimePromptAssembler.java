package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;

import com.pilot.core.message.Message;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 为单次模型请求在尾部追加 Cache-Safe 临时运行上下文，不修改会话历史，也绝不追加 {@code system} 消息破坏 KV Cache 前缀。
 */
public final class RuntimePromptAssembler {
    public record Input(List<Message> baseMessages, String runtimeGuidance, String phaseHint, String pathRules) {
        public Input {
            baseMessages = Copies.list(baseMessages);
            runtimeGuidance = Copies.text(runtimeGuidance);
            phaseHint = Copies.text(phaseHint);
            pathRules = Copies.text(pathRules);
        }
    }

    public List<Message> assemble(Input input) {
        Checks.isNotNull(input, () -> new IllegalArgumentException("input must not be null"));
        List<String> sections = new ArrayList<>(3);
        if (!input.phaseHint().isBlank()) {
            sections.add(input.phaseHint().strip());
        }
        String checkpoint = extractGuidance(sections, input.runtimeGuidance());
        if (!input.pathRules().isBlank()) {
            sections.add(input.pathRules().strip());
        }
        if (sections.isEmpty() && checkpoint.isEmpty()) {
            return input.baseMessages();
        }
        List<Message> request = new ArrayList<>(input.baseMessages().size() + 2);
        request.addAll(input.baseMessages());
        if (!sections.isEmpty()) {
            request.add(Message.ephemeralRuntime(String.join("\n\n", sections)));
        }
        if (!checkpoint.isEmpty()) {
            // 运行时检查点保持以 RUNTIME_CHECKPOINT_MARKER 开头的瞬态 user 消息（isEphemeralRuntimeContext=true），
            // 兼顾 Cache-Safe 尾部注入与检查点协议识别。
            request.add(Message.user(checkpoint));
        }
        return List.copyOf(request);
    }

    private static String extractGuidance(List<String> sections, String guidance) {
        String trimmed = guidance.strip();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.startsWith(Message.RUNTIME_CHECKPOINT_MARKER)) {
            return trimmed;
        }
        int marker = trimmed.indexOf("\n\n" + Message.RUNTIME_CHECKPOINT_MARKER);
        if (marker >= 0) {
            String before = trimmed.substring(0, marker).strip();
            String checkpoint = trimmed.substring(marker + 2).strip();
            if (!before.isEmpty()) {
                sections.add("[Runtime guidance; applies only to this request]\n" + before);
            }
            return checkpoint;
        }
        sections.add("[Runtime guidance; applies only to this request]\n" + trimmed);
        return "";
    }
}
