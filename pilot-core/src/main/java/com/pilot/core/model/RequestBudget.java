package com.pilot.core.model;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.kit.util.Checks;

/** Conservative admission check for the complete visible model request. */
public final class RequestBudget {
    /**
     * 与 {@code ToolResults.SKIPPED} 同一开头，工具层仍认得出这是跳过而不是执行失败。
     * 模型包不能引用工具包，否则会和 tool → model 接成环。
     */
    private static final String INTERRUPTED_TOOL_RESULT = "SKIPPED: 上次运行在写回工具结果前中断，这次调用没有执行。";

    private RequestBudget() {
    }

    public record Assessment(long estimatedInputTokens, long inputLimit, int attachments, boolean fits) {
    }

    public static Assessment assess(List<Message> messages, List<ToolDefinition> tools, int configuredLimit) {
        int limit = Math.max(1, configuredLimit);
        ContextComposition composition = ContextComposition.estimateRequest(messages, tools, List.of());
        long inputLimit = Math.max(1L, (long)(limit * 0.80));
        return new Assessment(composition.totalTokens(), inputLimit, composition.attachments(),
            composition.totalTokens() <= inputLimit);
    }

    /** 同时尊重本地上下文水位和端点容量；后者包含输出预留、协议和图片开销。 */
    public static Assessment assessRequest(List<Message> messages, List<ToolDefinition> tools, int localLimit) {
        return assessRequest(messages, tools, localLimit, ModelCapacity.active());
    }

    /** 同时尊重本地上下文水位和指定客户端的模型容量（避免备用模型/子代理沿用主模型全局窗口）。 */
    public static Assessment assessRequest(List<Message> messages, List<ToolDefinition> tools, int localLimit,
        ModelCapacity capacity) {
        Assessment local = assess(messages, tools, localLimit);
        Assessment wire = assess(messages, tools, capacity == null ? ModelCapacity.active() : capacity);
        long inputLimit = Math.min(local.inputLimit(), wire.inputLimit());
        return new Assessment(wire.estimatedInputTokens(), inputLimit, wire.attachments(),
            wire.estimatedInputTokens() <= inputLimit);
    }

    public static final class BudgetExceeded extends IllegalArgumentException {
        public BudgetExceeded(String message) {
            super(message);
        }
    }

    public static Assessment assess(List<Message> messages, List<ToolDefinition> tools, ModelCapacity capacity) {
        return assess(projectImages(messages, capacity, false), tools, capacity, null,
            capacity.limits().preservesThinking(tools != null && !tools.isEmpty()));
    }

    private static Assessment assess(List<Message> messages, List<ToolDefinition> tools, ModelCapacity capacity,
        String source, boolean preserveHistory) {
        ContextComposition composition = ContextComposition.estimateRequest(messages, tools, List.of());
        long overhead = 16L * messages.size() + 32L * (tools == null ? 0 : tools.size()) + 256L;
        int lastUser = Message.lastRealUserTurnIndex(messages);
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            overhead += TokenEstimate.of(message.toolCallId());
            for (ToolCall call : message.toolCalls()) {
                overhead += TokenEstimate.of(call.callId());
            }
            if (!message.reasoningContent().isBlank()) {
                // ContextComposition 只计最后用户轮之后的可见推理，按实际回放替换这部分。
                String stored = message.reasoningContent();
                if (i > lastUser) {
                    String visible = ReasoningEnvelope.displayText(stored);
                    if (!visible.isBlank()) {
                        overhead -= TokenEstimate.of(visible);
                    }
                }
                overhead += ReasoningEnvelope.replayTokens(message, source, preserveHistory || i > lastUser);
            }
        }
        long input = composition.totalTokens() + overhead
            + composition.attachments() * (long)Math.max(0, capacity.imageTokens() - 1024);
        return new Assessment(input, capacity.inputBudget(), composition.attachments(),
            input <= capacity.inputBudget());
    }

    /**
     * 补上没写回的工具结果，并丢掉对不上任何调用的结果。
     * 中断或续跑时，助手已经说出要调用工具，结果却没落盘。这种记录不能再发给模型。
     */
    public static void closeDanglingToolCalls(List<Message> messages) {
        List<Message> repaired = repairedDanglingToolCalls(messages);
        if (repaired == messages) {
            return;
        }
        messages.clear();
        messages.addAll(repaired);
    }

    /**
     * 检查工具是否缺结果，缺的话就补一条调用中断
     */
    private static List<Message> repairedDanglingToolCalls(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return messages;
        }
        try {
            validateProtocol(messages);
            return messages;
        } catch (IllegalArgumentException ignored) {
            // 下面按调用把结果重新排好。已经合法的记录不会进到这里。
        }
        List<Message> rebuilt = new ArrayList<>(messages.size());
        Map<String, Message> results = new LinkedHashMap<>();
        for (Message message : messages) {
            if ("tool".equals(message.role()) && message.toolCallId() != null && !message.toolCallId().isBlank()) {
                results.putIfAbsent(message.toolCallId(), message);
            }
        }
        Set<String> seen = new HashSet<>();
        for (Message message : messages) {
            if ("tool".equals(message.role())) {
                continue;
            }
            Message sanitized = withoutBrokenCalls(message, seen);
            rebuilt.add(sanitized);
            for (ToolCall call : sanitized.toolCalls()) {
                Message existing = results.get(call.callId());
                rebuilt.add(existing != null ? existing : Message.tool(call.callId(), INTERRUPTED_TOOL_RESULT));
            }
        }
        return rebuilt;
    }

    /** 空的、重复的调用编号不能发给模型。保留第一次出现的那个。 */
    private static Message withoutBrokenCalls(Message message, Set<String> seen) {
        if (message.toolCalls().isEmpty()) {
            return message;
        }
        List<ToolCall> kept = new ArrayList<>();
        for (ToolCall call : message.toolCalls()) {
            if (call.callId() == null || call.callId().isBlank() || !seen.add(call.callId())) {
                continue;
            }
            kept.add(call);
        }
        if (kept.size() == message.toolCalls().size()) {
            return message;
        }
        return new Message(message.role(), message.content(), kept, message.toolCallId(), message.attachments(),
            message.imagePositions(), message.reasoningContent());
    }

    /** 由所有端点适配器在序列化并发送之前调用，包括摘要、审查、收尾和子代理；返回协议已对齐的消息列表而不改写不可变入参。 */
    public static List<Message> enforce(List<Message> messages, List<ToolDefinition> tools, ModelCapacity capacity) {
        return enforce(messages, tools, capacity, null);
    }

    public static List<Message> enforce(List<Message> messages, List<ToolDefinition> tools, ModelCapacity capacity,
        String source) {
        return enforce(messages, tools, capacity, source,
            capacity.limits().preservesThinking(tools != null && !tools.isEmpty()));
    }

    /** 按本次实际请求的来源和历史回放策略计量，避免变更模型后计入已经失效的签名或密文。 */
    public static List<Message> enforce(List<Message> messages, List<ToolDefinition> tools, ModelCapacity capacity,
        String source, boolean preserveHistory) {
        List<Message> safe = projectImages(repairedDanglingToolCalls(messages), capacity, true);
        validateProtocol(safe);
        Assessment budget = assess(safe, tools, capacity, source, preserveHistory);
        Checks.isTrue(budget.attachments() <= capacity.limits().maxImages,
            () -> new ModelClientException(ModelFailureKind.PERMANENT,
                "当前模型每次最多接收 " + capacity.limits().maxImages + " 张图片，请减少图片数量后重试。"));
        Checks.isTrue(budget.fits(), () -> new BudgetExceeded("CONTEXT_TOO_LARGE: 完整请求估算 "
            + budget.estimatedInputTokens() + " token，输入预算 " + budget.inputLimit() + "；未发送请求"));
        return safe;
    }

    /** 切换至纯文本模型时只改变本次请求，旧图保留缺失说明，本轮图片必须让用户知道无法发送。 */
    private static List<Message> projectImages(List<Message> messages, ModelCapacity capacity, boolean sending) {
        if (capacity.limits().maxImages != 0) {
            return messages;
        }
        List<Message> projected = null;
        int lastUser = Message.lastRealUserTurnIndex(messages);
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            if (!message.hasAttachments() || message.attachments().stream().noneMatch(Attachment::image)) {
                continue;
            }
            if (i >= lastUser) {
                Checks.isTrue(!sending, () -> new ModelClientException(ModelFailureKind.PERMANENT,
                    "当前模型仅支持文本，无法发送本轮图片。请切换到支持图片的模型，或改用文字描述。"));
                continue;
            }
            if (projected == null) {
                projected = new ArrayList<>(messages);
            }
            projected.set(i,
                new Message(message.role(), message.content() + "\n[当前模型仅支持文本，未发送这条历史消息中的图片]", message.toolCalls(),
                    message.toolCallId(), message.attachments().stream().filter(a -> !a.image()).toList(), List.of(),
                    message.reasoningContent()));
        }
        return projected == null ? messages : projected;
    }

    public static void validateProtocol(List<Message> messages) {
        Set<String> pending = new HashSet<>();
        Set<String> seen = new HashSet<>();
        for (Message message : messages) {
            if ("tool".equals(message.role())) {
                boolean matched = pending.remove(message.toolCallId());
                Checks.isTrue(matched,
                    () -> new IllegalArgumentException("INVALID_TOOL_PROTOCOL: 孤立或重复工具结果 " + message.toolCallId()));
            } else {
                Checks.isTrue(pending.isEmpty(),
                    () -> new IllegalArgumentException("INVALID_TOOL_PROTOCOL: 工具结果缺失 " + pending));
                for (var call : message.toolCalls()) {
                    Checks.isNotBlank(call.callId(),
                        () -> new IllegalArgumentException("INVALID_TOOL_PROTOCOL: 重复或空调用 ID"));
                    boolean fresh = seen.add(call.callId());
                    Checks.isTrue(fresh, () -> new IllegalArgumentException("INVALID_TOOL_PROTOCOL: 重复或空调用 ID"));
                    pending.add(call.callId());
                }
            }
        }
        Checks.isTrue(pending.isEmpty(),
            () -> new IllegalArgumentException("INVALID_TOOL_PROTOCOL: 工具结果缺失 " + pending));
    }
}
