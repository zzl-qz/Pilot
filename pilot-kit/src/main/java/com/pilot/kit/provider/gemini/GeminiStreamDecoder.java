package com.pilot.kit.provider.gemini;

import com.pilot.kit.provider.SseReader;
import com.pilot.kit.provider.WireAdapter;
import com.pilot.kit.provider.WireDeltaSink;
import com.pilot.kit.provider.model.WireResponse;
import com.pilot.kit.provider.model.WireToolCall;
import com.pilot.kit.provider.model.WireUsage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Gemini 响应流解码器：同时承接 SSE 逐帧回调和整包 JSON 解析，边攒正文/思考文本/工具调用边推增量给上层
 */
class GeminiStreamDecoder implements WireAdapter.StreamDecoder {

    private final ObjectMapper mapper; // JSON 解析器
    private final WireDeltaSink sink; // 流式增量回调接收器
    private final StringBuilder text = new StringBuilder(); // 累计拼出的正文回复
    private final StringBuilder reasoning = new StringBuilder(); // 累计拼出的思考文本
    private final List<WireToolCall> toolCalls = new ArrayList<>(); // 模型本轮发起的工具调用列表

    private String finishReason = ""; // 最近一次收到的结束原因（统一转小写）
    private boolean seenFinishReason; // 流里到底有没有出现过 finishReason，用来区分正常结束和半路断流
    private WireUsage usage = WireUsage.EMPTY; // 最新一块响应里带回的累计 Token 用量

    GeminiStreamDecoder(ObjectMapper mapper, WireDeltaSink sink) {
        this.mapper = mapper;
        this.sink = sink == null ? WireDeltaSink.NOOP : sink;
    }

    /**
     * 处理单条 SSE 帧：跳过空帧和 [DONE] 结束哨兵，把 JSON 正文喂给 consumeNode
     */
    @Override
    public void onFrame(SseReader.Frame frame) {
        String data = frame.getData() == null ? "" : frame.getData().strip();
        if (data.isEmpty() || "[DONE]".equals(data)) return;
        consumeNode(mapper.readTree(data));
    }

    /**
     * 消费单条 Gemini JSON 响应对象（流式每帧和非流式整包都走这里），更新用量、结束原因和内容分片
     */
    void consumeNode(JsonNode root) {
        if (root == null || !root.isObject()) return;

        // 1. 先刷新用量统计（流式模式下靠后的帧会携带最新的累计值）
        parseUsageMetadata(root.get("usageMetadata"));

        // 2. 遍历 candidates 里的每个 part，按文本/思考/工具调用分别归类
        for (JsonNode candidate : root.path("candidates")) {
            recordFinishReason(candidate);
            for (JsonNode part : candidate.path("content").path("parts")) {
                consumePart(part);
            }
        }
    }

    /**
     * 记录候选结果上的 finishReason 并统一转成小写，方便上层做跨厂商判断
     */
    private void recordFinishReason(JsonNode candidate) {
        String finish = candidate.path("finishReason").asString("");
        if (finish.isBlank()) return;
        finishReason = finish.toLowerCase(Locale.ROOT);
        seenFinishReason = true;
    }

    /**
     * 解析 Gemini 的 usageMetadata；单独标记 cacheObserved，区分“确实命中 0”和“上游压根没报这个字段”
     */
    private void parseUsageMetadata(JsonNode meta) {
        if (meta == null || !meta.isObject()) return;
        JsonNode cached = meta.path("cachedContentTokenCount");
        boolean cacheObserved = cached.isIntegralNumber() && cached.asLong() >= 0;
        this.usage = new WireUsage(
                meta.path("promptTokenCount").asLong(0),
                meta.path("candidatesTokenCount").asLong(0),
                cacheObserved ? cached.asLong() : 0L,
                meta.path("thoughtsTokenCount").asLong(0),
                true,
                cacheObserved);
    }

    /**
     * 处理单个内容分片：带 text 的按 thought 标记分流到思考或正文，带 functionCall 的收进工具调用列表
     */
    private void consumePart(JsonNode part) {
        if (part.has("text")) {
            appendTextPart(part.path("thought").asBoolean(false), part.path("text").asString(""));
            return;
        }
        if (!part.has("functionCall")) return;
        toolCalls.add(parseFunctionCall(part));
    }

    /**
     * 追加文本片段并立即推给流式回调；thought=true 表示这是模型的思考过程而不是正式回答
     */
    private void appendTextPart(boolean thought, String piece) {
        if (thought) {
            reasoning.append(piece);
            sink.emitReasoning(piece);
            return;
        }
        text.append(piece);
        sink.emitText(piece);
    }

    /**
     * 解析单条 functionCall：Gemini 有时不给调用 id 就自己补一个 gem_ 前缀短 id，同时保留 thoughtSignature 供下轮回传
     */
    private WireToolCall parseFunctionCall(JsonNode part) {
        JsonNode fnCall = part.get("functionCall");
        Map<String, Object> args = mapper.convertValue(fnCall.path("args"),
                mapper.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));

        // 上游没返回 id 时本地生成一个短随机 id，确保后续工具结果能一一对应
        String callId = fnCall.path("id").asString("");
        if (callId.isBlank()) callId = "gem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        String thoughtSignature = part.path("thoughtSignature").asString("");
        return new WireToolCall(callId, fnCall.path("name").asString(""),
                args == null ? Map.of() : args, thoughtSignature);
    }

    /**
     * 流结束后汇总成完整的 WireResponse：只要调了工具就统一标 tool_calls，全程没见到结束原因就标 incomplete
     */
    @Override
    public WireResponse finish() {
        String finalReason = !toolCalls.isEmpty()
                ? "tool_calls"
                : (seenFinishReason ? finishReason : "incomplete");
        return new WireResponse(text.toString(), toolCalls, reasoning.toString(), finalReason, usage);
    }
}
