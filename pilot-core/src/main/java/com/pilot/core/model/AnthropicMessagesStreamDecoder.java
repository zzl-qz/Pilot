package com.pilot.core.model;

import com.pilot.core.message.ToolCall;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 把陆续到达的内容按编号拼回原来的顺序，文字可以边收边显示，工具参数要收全再解析。
 */
class AnthropicMessagesStreamDecoder {

    private final ObjectMapper mapper;
    private final ModelAdapter adapter;
    private final String source;
    private final Consumer<String> textDelta;
    private final Consumer<String> reasoningDelta;

    private final StringBuilder text = new StringBuilder();
    private final Map<Integer, StreamBlock> blocks = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> citations = new LinkedHashMap<>();
    private final LinkedHashMap<String, Object> mergedUsage = new LinkedHashMap<>();
    private String stopReason = "";

    AnthropicMessagesStreamDecoder(ObjectMapper mapper, ModelAdapter adapter, String source,
            Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        this.mapper = mapper;
        this.adapter = adapter;
        this.source = source;
        this.textDelta = textDelta;
        this.reasoningDelta = reasoningDelta;
    }

    // 一条消息里可能有好几段文字、思考和工具调用，先按事件类型分开处理
    void dispatch(String eventName, String data) {
        String payload = data == null ? "" : data.strip();
        if (payload.isEmpty() || "[DONE]".equals(payload)) {
            return;
        }
        JsonNode root;
        try {
            root = mapper.readTree(payload);
        } catch (RuntimeException e) {
            throw new ModelClientException(ModelFailureKind.NETWORK, "流式事件 JSON 损坏：" + ModelHttp.snippet(payload), e);
        }

        String type = ModelHttp.text(root.get("type"));
        if (type.isBlank()) {
            type = eventName == null ? "" : eventName;
        }
        switch (type) {
            case "message_start" -> onMessageStart(root);
            case "content_block_start" -> onBlockStart(root);
            case "content_block_delta" -> onBlockDelta(root);
            case "message_delta" -> onMessageDelta(root);
            case "error" -> throw AnthropicMessagesResponseParser.classifyAnthropicError(root);
            default -> {
                // 心跳和结束标记都不含新的文字
            }
        }
    }

    // 开头就可能带有用量和停止原因，不能只读最后一条消息
    private void onMessageStart(JsonNode root) {
        JsonNode message = root.path("message");
        String reason = ModelHttp.text(message.get("stop_reason"));
        if (!reason.isBlank()) {
            stopReason = reason;
        }
        mergeUsage(message.get("usage"));
    }

    // 开始一段新内容时就可能带着第一行文字，不一定要等下一条增量
    private void onBlockStart(JsonNode root) {
        // 用服务给的编号记住这段，后续片段可能穿插着到达
        int index = root.path("index").asInt(blocks.size());
        JsonNode block = root.path("content_block");
        String type = ModelHttp.text(block.get("type"));
        StreamBlock entry = new StreamBlock(type, ModelHttp.text(block.get("id")), ModelHttp.text(block.get("name")),
                block.get("input"));
        blocks.put(index, entry);

        // 开头自带的内容也要直接通知前端，否则会少掉第一段
        if ("text".equals(type)) {
            String piece = ModelHttp.text(block.get("text"));
            entry.blockText.append(piece);
            text.append(piece);
            ModelHttp.emit(textDelta, piece);
            AnthropicMessagesResponseParser.collectCitations(block.get("citations"), citations);
        } else if ("thinking".equals(type)) {
            String piece = ModelHttp.text(block.get("thinking"));
            entry.thinking.append(piece);
            ModelHttp.emit(reasoningDelta, piece);
            String sig = ModelHttp.text(block.get("signature"));
            if (!sig.isBlank()) {
                entry.signature.append(sig);
            }
        } else if ("redacted_thinking".equals(type)) {
            entry.redactedData = ModelHttp.text(block.get("data"));
        } else if (type.startsWith("web_search") || type.startsWith("web_fetch")) {
            int before = text.length();
            AnthropicMessagesResponseParser.handleServerToolBlock(block, text, citations);
            if (text.length() > before) {
                ModelHttp.emit(textDelta, text.substring(before));
            }
        }
    }

    // 每个片段都要接到自己的内容块里，不能把工具参数拼进正文
    private void onBlockDelta(JsonNode root) {
        int index = root.path("index").asInt(-1);
        StreamBlock block = blocks.get(index);
        JsonNode delta = root.path("delta");
        String deltaType = ModelHttp.text(delta.get("type"));

        // 收到的文字边显示边保存，结束时再按原顺序还原
        if ("text_delta".equals(deltaType) || (deltaType.isBlank() && delta.hasNonNull("text"))) {
            String piece = ModelHttp.text(delta.get("text"));
            if (block != null) {
                block.blockText.append(piece);
            }
            text.append(piece);
            ModelHttp.emit(textDelta, piece);
        } else if ("thinking_delta".equals(deltaType)) {
            String piece = ModelHttp.text(delta.get("thinking"));
            if (block != null) {
                block.thinking.append(piece);
            }
            ModelHttp.emit(reasoningDelta, piece);

        // 工具参数可能只来了一半，先找到对应的调用再往后拼
        } else if ("signature_delta".equals(deltaType)) {
            if (block != null) {
                block.signature.append(ModelHttp.text(delta.get("signature")));
            }
        } else if ("input_json_delta".equals(deltaType)) {
            if (block == null) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具参数分片缺少对应内容块");
            }
            ModelHttp.appendToolArguments(block.inputJson, ModelHttp.text(delta.get("partial_json")));
        } else if ("citations_delta".equals(deltaType)) {
            AnthropicMessagesResponseParser.collectCitations(delta.get("citation"), citations);
        }
    }

    // 最后收到的停止原因和输出用量，要和开头的输入用量放在一起
    private void onMessageDelta(JsonNode root) {
        String reason = ModelHttp.text(root.path("delta").get("stop_reason"));
        if (!reason.isBlank()) {
            stopReason = reason;
        }
        JsonNode usage = root.hasNonNull("usage") ? root.get("usage") : root.path("delta").get("usage");
        mergeUsage(usage);
    }

    // 输入量通常在开头，输出量却在后面。用后一次统计整体覆盖会丢掉输入量
    private void mergeUsage(JsonNode node) {
        if (node == null || !node.isObject()) {
            return;
        }
        node.properties().forEach(entry -> {
            JsonNode val = entry.getValue();
            if (val != null && val.isNumber() && val.asDouble() >= 0) {
                mergedUsage.put(entry.getKey(), val.numberValue());
            }
        });
    }

    // 确认模型已经说完再读工具参数，给下一轮留好原来的内容和签名
    ModelResponse finish() {
        // 只有收到了结束原因，才能区分正常结束和中途断线
        ModelResponse.FinishReason reason = AnthropicMessagesResponseParser.finishReason(stopReason);
        List<ToolCall> calls = parseStreamToolCalls(reason);
        int beforeCitations = text.length();
        NativeModelCitations.append(text, citations, url -> url.replace("(", "%28").replace(")", "%29"));
        if (text.length() > beforeCitations) {
            ModelHttp.emit(textDelta, text.substring(beforeCitations));
        }

        // 下一轮要把思考、文字和工具调用按服务给的顺序传回，不能按类型重新排序
        ModelUsage usage = mergedUsage.isEmpty() ? null : ModelUsageParser.parse(mapper.valueToTree(mergedUsage));
        List<Map<String, Object>> thinkingBlocks = new ArrayList<>();
        for (StreamBlock block : blocks.values()) {
            collectReplayBlock(block, thinkingBlocks);
        }

        String reasoning = ReasoningEnvelope.encodeAnthropicOutput(mapper, thinkingBlocks, text.toString(), calls,
                source);
        return new ModelResponse(text.toString(), calls, usage, reason, reasoning).requireOutput();
    }

    // 把同一编号下攒到的片段还原成一整块
    private void collectReplayBlock(StreamBlock block, List<Map<String, Object>> thinkingBlocks) {
        if ("thinking".equals(block.type)) {
            appendThinkingReplayBlock(block, thinkingBlocks);
            return;
        }
        if ("text".equals(block.type)) {
            thinkingBlocks.add(AnthropicMessagesRequestEncoder.textBlock(block.blockText.toString()));
            return;
        }
        if ("tool_use".equals(block.type)) {
            thinkingBlocks.add(Map.of("type", "tool_use", "id", block.id));
            return;
        }

        // 加密思考块必须有非空密文才回放
        if (!"redacted_thinking".equals(block.type) || block.redactedData.isBlank()) return;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "redacted_thinking");
        item.put("data", block.redactedData);
        thinkingBlocks.add(item);
    }

    // 思考内容和对应的签名要一起带回。要求签名的服务会拒收没有签名的内容
    private void appendThinkingReplayBlock(StreamBlock block, List<Map<String, Object>> thinkingBlocks) {
        String sig = block.signature.toString();
        if (sig.isBlank() && !adapter.providerThinking()) return;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "thinking");
        item.put("thinking", block.thinking.toString());
        if (!sig.isBlank()) item.put("signature", sig);
        thinkingBlocks.add(item);
    }

    // 被长度上限截断时工具参数可能不完整，不能拿半份参数执行
    private List<ToolCall> parseStreamToolCalls(ModelResponse.FinishReason reason) {
        if (reason != ModelResponse.FinishReason.STOP && reason != ModelResponse.FinishReason.TOOL_CALLS) {
            return List.of();
        }

        // 判断每个调用能不能执行时，除了参数还要看工具名和编号是否齐全
        List<ToolCall> calls = new ArrayList<>();
        for (StreamBlock block : blocks.values()) {
            if (!"tool_use".equals(block.type)) {
                continue;
            }
            Checks.isTrue(!block.id.isBlank() && !block.name.isBlank(),
                    () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "模型返回的 tool_use 缺少 id 或 name"));
            ModelHttp.addNativeToolCall(calls, new ToolCall(block.id, block.name, parseBlockInput(block)));
        }
        return calls;
    }

    // 如果没收到后续参数片段，就用开始消息里自带的那份参数
    private Map<String, Object> parseBlockInput(StreamBlock block) {
        String raw = block.inputJson.toString();
        if (raw.isBlank()) {
            return ModelHttp.parseToolArgs(mapper, block.initialInput, block.name);
        }
        return ModelHttp.parseToolArgs(mapper, raw, block.name);
    }

    private static class StreamBlock {
        private final String type;
        private final String id;
        private final String name;
        private final JsonNode initialInput;
        private final StringBuilder inputJson = new StringBuilder();
        private final StringBuilder blockText = new StringBuilder();
        private final StringBuilder thinking = new StringBuilder();
        private final StringBuilder signature = new StringBuilder();
        private String redactedData = "";

        private StreamBlock(String type, String id, String name, JsonNode initialInput) {
            this.type = type;
            this.id = id;
            this.name = name;
            this.initialInput = initialInput;
        }
    }
}
