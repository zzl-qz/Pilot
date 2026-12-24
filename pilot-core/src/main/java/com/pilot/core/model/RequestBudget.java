package com.pilot.core.model;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.kit.util.Checks;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 完整可见模型请求的保守准入检查：统一做协议修复、图片投影、Token 预算校验与悬空工具调用闭合
 */
public final class RequestBudget {

    // 与 ToolResults.SKIPPED 保持同一开头，避免模型包反向依赖工具包形成循环依赖
    private static final String INTERRUPTED_TOOL_RESULT = "SKIPPED: 上次运行在写回工具结果前中断，这次调用没有执行。";

    private RequestBudget() {
    }

    public record Assessment(long estimatedInputTokens, long inputLimit, int attachments, boolean fits) {
    }

    public static class BudgetExceeded extends IllegalArgumentException {
        public BudgetExceeded(String message) {
            super(message);
        }
    }

    // 按本地配置的上下文水位（默认留 80% 给输入）快速估算本次请求是否装得下
    public static Assessment assess(List<Message> messages, List<ToolDefinition> tools, int configuredLimit) {
        int limit = Math.max(1, configuredLimit);
        ContextComposition composition = ContextComposition.estimateRequest(messages, tools, List.of());
        long inputLimit = Math.max(1L, (long) (limit * 0.80));
        return new Assessment(composition.totalTokens(), inputLimit, composition.attachments(),
                composition.totalTokens() <= inputLimit);
    }

    /**
     * 同时尊重本地上下文水位和端点容量（后者包含输出预留、协议与图片开销）
     */
    public static Assessment assessRequest(List<Message> messages, List<ToolDefinition> tools, int localLimit) {
        return assessRequest(messages, tools, localLimit, ModelCapacity.active());
    }

    /**
     * 同时尊重本地上下文水位和指定客户端的模型容量（避免备用模型/子代理沿用主模型全局窗口）
     */
    public static Assessment assessRequest(List<Message> messages, List<ToolDefinition> tools, int localLimit,
            ModelCapacity capacity) {
        Assessment local = assess(messages, tools, localLimit);
        Assessment wire = assess(messages, tools, capacity == null ? ModelCapacity.active() : capacity);
        long inputLimit = Math.min(local.inputLimit(), wire.inputLimit());
        return new Assessment(wire.estimatedInputTokens(), inputLimit, wire.attachments(),
                wire.estimatedInputTokens() <= inputLimit);
    }

    // 文字模型收到的是图片的替代说明，先按实际要发的内容换算，再看上下文够不够
    public static Assessment assess(List<Message> messages, List<ToolDefinition> tools, ModelCapacity capacity) {
        return assess(projectImages(messages, capacity, false), tools, capacity, null,
                capacity.limits().preservesThinking(tools != null && !tools.isEmpty()));
    }

    /**
     * 补齐未写回的工具结果并丢弃孤立结果：中断或续跑时，已发出的工具调用必须先闭合后才能再发给模型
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
     * 由所有端点适配器在序列化发送前调用，返回协议已对齐的消息列表而不改写不可变入参
     */
    public static List<Message> enforce(List<Message> messages, List<ToolDefinition> tools, ModelCapacity capacity) {
        return enforce(messages, tools, capacity, null);
    }

    // 按指定来源指纹校验协议、图片数与 Token 预算，自动按容量规则推导是否回放历史思考
    public static List<Message> enforce(List<Message> messages, List<ToolDefinition> tools, ModelCapacity capacity,
            String source) {
        return enforce(messages, tools, capacity, source,
                capacity.limits().preservesThinking(tools != null && !tools.isEmpty()));
    }

    /**
     * 按本次实际请求的来源和历史回放策略计量，避免切换模型后计入已经失效的签名或密文
     */
    // 按指定来源指纹校验协议、图片数与 Token 预算，自动按容量规则推导是否回放历史思考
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

    // 严格校验消息里的工具调用配对协议：不允许空/重复 callId、不允许孤立结果、不允许下一轮还没闭合就发新消息
    public static void validateProtocol(List<Message> messages) {
        Set<String> pending = new HashSet<>();
        Set<String> seen = new HashSet<>();

        // 顺序扫一遍：遇到 tool 必须消掉挂起的 callId；遇到非 tool 时挂起集合必须已全部清零
        for (Message message : messages) {
            if ("tool".equals(message.role())) {
                boolean matched = pending.remove(message.toolCallId());
                Checks.isTrue(matched, "INVALID_TOOL_PROTOCOL: 孤立或重复工具结果 " + message.toolCallId());
                continue;
            }
            Checks.isTrue(pending.isEmpty(), "INVALID_TOOL_PROTOCOL: 工具结果缺失 " + pending);
            for (ToolCall call : message.toolCalls()) {
                Checks.isNotBlank(call.callId(), "INVALID_TOOL_PROTOCOL: 重复或空调用 ID");
                boolean fresh = seen.add(call.callId());
                Checks.isTrue(fresh, "INVALID_TOOL_PROTOCOL: 重复或空调用 ID");
                pending.add(call.callId());
            }
        }
        Checks.isTrue(pending.isEmpty(), "INVALID_TOOL_PROTOCOL: 工具结果缺失 " + pending);
    }

    // 计算完整发送请求的保守 Token 账本：正文估算 + 协议结构开销 + 实际回放推理差额 + 图片差额
    private static Assessment assess(List<Message> messages, List<ToolDefinition> tools, ModelCapacity capacity,
            String source, boolean preserveHistory) {
        ContextComposition composition = ContextComposition.estimateRequest(messages, tools, List.of());

        // 叠加 JSON 封装、callId 和实际回放推理块的净增量（剔除已在 ContextComposition 算过的部分）
        long overhead = 16L * messages.size() + 32L * (tools == null ? 0 : tools.size()) + 256L;
        int lastUser = Message.lastRealUserTurnIndex(messages);
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            overhead += TokenEstimate.of(message.toolCallId());
            for (ToolCall call : message.toolCalls()) {
                overhead += TokenEstimate.of(call.callId());
            }
            overhead += reasoningOverheadDelta(message, i > lastUser, source, preserveHistory);
        }
        long input = composition.totalTokens() + overhead
                + composition.attachments() * (long) Math.max(0, capacity.imageTokens() - 1024);
        return new Assessment(input, capacity.inputBudget(), composition.attachments(),
                input <= capacity.inputBudget());
    }

    // 计算单条消息因“实际回放思考信封”与“基础可见估算”之间的 Token 净差额
    private static long reasoningOverheadDelta(Message message, boolean afterLastUser, String source,
            boolean preserveHistory) {
        String stored = message.reasoningContent();
        if (stored.isBlank()) return 0L;
        long delta = 0L;
        // ContextComposition 只计最后用户轮之后的可见推理，此处按实际回放替换该部分
        if (afterLastUser) {
            String visible = ReasoningEnvelope.displayText(stored);
            if (!visible.isBlank()) delta -= TokenEstimate.of(visible);
        }
        return delta + ReasoningEnvelope.replayTokens(message, source, preserveHistory || afterLastUser);
    }

    // 检查工具是否缺结果，缺的话就补一条调用中断，同时丢弃找不到主人的孤立 tool 结果
    private static List<Message> repairedDanglingToolCalls(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return messages;
        }
        try {
            validateProtocol(messages);
            return messages;
        } catch (IllegalArgumentException ignored) {
            // 合法记录直接返回；存在悬空或乱序工具结果时在下方重建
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

    // 剔除空白与重复的工具调用 ID，仅保留首次出现项
    private static Message withoutBrokenCalls(Message message, Set<String> seen) {
        if (message.toolCalls().isEmpty()) {
            return message;
        }

        // 过滤空 callId 和跨消息重复出现的 callId，全部合法时原样复用消息免分配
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

    // 切换至纯文本模型时仅调整本次请求：旧图保留缺失提示，本轮图片直接告知用户无法发送
    private static List<Message> projectImages(List<Message> messages, ModelCapacity capacity, boolean sending) {
        if (capacity.limits().maxImages != 0) {
            return messages;
        }

        // 历史轮图片摘除附件并补一句占位提示让对话继续；本轮刚发的图片在真正发送时直接报错提示换模型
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
            projected.set(i, new Message(message.role(), message.content() + "\n[当前模型仅支持文本，未发送这条历史消息中的图片]",
                    message.toolCalls(), message.toolCallId(),
                    message.attachments().stream().filter(a -> !a.image()).toList(), List.of(),
                    message.reasoningContent()));
        }
        return projected == null ? messages : projected;
    }
}
