package com.pilot.core.model;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 请求上下文构成估算：对实际请求做可复核的文本估算，图片采用保守容量估值，不将厂商隐藏开销伪造为精确 Token
 */
public record ContextComposition(long totalTokens, boolean estimated, int attachments, List<Part> parts) {

    public record Part(String category, String label, long tokens) {
    }

    public record Source(String category, String text) {
    }

    // 系统提示词静态前缀与动态后缀分界标记，供提示词缓存在此放置断点
    public static final String DYNAMIC_SYSTEM_BOUNDARY = "[Dynamic session context]";
    private static final String RUNTIME_SYSTEM_BOUNDARY = "[Runtime task context]";
    private static final Map<String, String> LABELS = labels();
    private static final ObjectMapper JSON = Jsons.mapper();

    /**
     * 返回系统提示词中静态前缀与动态上下文分界符的起始偏移；未出现返回 -1
     */
    public static int dynamicBoundaryIndex(String systemPrompt) {
        if (systemPrompt == null || systemPrompt.isEmpty()) {
            return -1;
        }
        int dynamicAt = systemPrompt.indexOf("\n\n" + DYNAMIC_SYSTEM_BOUNDARY);
        int runtimeAt = systemPrompt.indexOf("\n\n" + RUNTIME_SYSTEM_BOUNDARY);
        if (dynamicAt > 0 && runtimeAt > 0) {
            return Math.min(dynamicAt, runtimeAt);
        }
        return dynamicAt > 0 ? dynamicAt : runtimeAt;
    }

    // 按系统提示、工具定义、技能、压缩摘要与对话等维度拆分估算整次请求的 Token 分布
    public static ContextComposition estimate(List<Message> messages, List<ToolDefinition> tools,
            List<Source> sources) {
        Map<String, Long> totals = new LinkedHashMap<>();
        Map<String, String> calledTools = new HashMap<>();
        int attachments = 0;

        // 1. 逐条累加消息正文、最后用户轮之后的可见思考以及工具调用入参
        int lastRealUser = Message.lastRealUserTurnIndex(messages);
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            attachments += (int) message.attachments().stream().filter(Attachment::image).count();
            accountMessageContent(totals, calledTools, sources, message);
            accountRecentReasoning(totals, message, i > lastRealUser);
            accountToolCalls(totals, calledTools, message);
        }

        // 2. 分别计入 MCP、子代理与普通工具 Schema，以及图片附件的保守估值（每张 1024 token）
        for (ToolDefinition tool : tools == null ? List.<ToolDefinition>of() : tools) {
            String category = tool.name().startsWith("mcp")
                    ? "mcp"
                    : ToolNames.SPAWN_AGENT.equals(tool.name()) ? "agents" : "tools";
            add(totals, category, tool.name() + tool.description()
                    + JSON.writeValueAsString(CanonicalJson.ordered(tool.parameters())));
        }
        if (attachments > 0) {
            totals.put("conversation", totals.getOrDefault("conversation", 0L) + attachments * 1_024L);
        }

        // 3. 按固定展示顺序输出非零分类明细并汇总总量
        List<Part> result = new ArrayList<>();
        LABELS.forEach((key, label) -> {
            if (totals.getOrDefault(key, 0L) > 0) {
                result.add(new Part(key, label, totals.get(key)));
            }
        });
        long total = result.stream().mapToLong(Part::tokens).sum();
        return new ContextComposition(total, true, attachments, List.copyOf(result));
    }

    // 根据消息角色与内容前缀归类计账（系统提示先剥离已知来源分段，再把剩余部分归 system 或 runtime）
    private static void accountMessageContent(Map<String, Long> totals, Map<String, String> calledTools,
            List<Source> sources, Message message) {
        String remaining = message.content();

        // 系统/开发者消息先扣掉外部标注的规则、记忆等片段，剩下算系统提示或运行态
        if ("system".equals(message.role()) || "developer".equals(message.role())) {
            remaining = accountMatchedSources(totals, sources, remaining);
            add(totals, remaining.stripLeading().startsWith("[Runtime") ? "runtime" : "system", remaining);
            return;
        }

        // 普通消息按临时运行态、压缩交接摘要、技能激活与常规对话四类分账
        String category = message.isEphemeralRuntimeContext()
                ? "runtime"
                : remaining.startsWith("[上下文交接摘要")
                        ? "summary"
                        : remaining.startsWith("[已激活技能")
                                || remaining.startsWith("（用户为本任务指定了技能 ")
                                || ToolNames.USE_SKILL.equals(calledTools.get(message.toolCallId()))
                                        ? "skills"
                                        : "conversation";
        add(totals, category, remaining);
    }

    // 从系统提示全文中抠出已登记来源片段单独记账，避免同一段文本被重复算进 system
    private static String accountMatchedSources(Map<String, Long> totals, List<Source> sources, String content) {
        if (sources == null || sources.isEmpty()) return content;
        String remaining = content;
        for (Source source : sources) {
            if (source.text() == null || source.text().isEmpty()) continue;
            int at = remaining.indexOf(source.text());
            if (at < 0) continue;
            add(totals, source.category(), source.text());
            remaining = remaining.substring(0, at) + remaining.substring(at + source.text().length());
        }
        return remaining;
    }

    // 仅把最后一条真实用户消息之后的可见推理计入对话上下文（更早轮次默认不回放）
    private static void accountRecentReasoning(Map<String, Long> totals, Message message, boolean afterLastUser) {
        if (!afterLastUser) return;
        String reasoning = ReasoningEnvelope.displayText(message.reasoningContent());
        if (!reasoning.isBlank()) add(totals, "conversation", reasoning);
    }

    // 登记工具调用 callId->工具名映射（供后续识别技能结果），并把调用入参算进对话开销
    private static void accountToolCalls(Map<String, Long> totals, Map<String, String> calledTools, Message message) {
        for (ToolCall call : message.toolCalls()) {
            calledTools.put(call.callId(), call.name());
            add(totals, "conversation", call.name() + JSON.writeValueAsString(CanonicalJson.ordered(call.args())));
        }
    }

    /**
     * 估算完整可见请求（含消息、工具定义与系统提示词来源分段）
     */
    public static ContextComposition estimateRequest(List<Message> messages, List<ToolDefinition> tools,
            List<Source> sources) {
        return estimate(messages, tools, sources);
    }

    // 定义上下文构成面板的固定展示顺序与中文标签
    private static Map<String, String> labels() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("system", "系统提示");
        map.put("tools", "工具定义");
        map.put("rules", "项目约定与记忆");
        map.put("skills", "技能");
        map.put("mcp", "MCP 工具");
        map.put("agents", "子代理定义");
        map.put("runtime", "任务状态");
        map.put("summary", "压缩摘要");
        map.put("conversation", "对话与工具结果");
        return Collections.unmodifiableMap(map);
    }

    private static void add(Map<String, Long> totals, String category, String text) {
        totals.merge(LABELS.containsKey(category) ? category : "system", (long) TokenEstimate.of(text), Long::sum);
    }
}
