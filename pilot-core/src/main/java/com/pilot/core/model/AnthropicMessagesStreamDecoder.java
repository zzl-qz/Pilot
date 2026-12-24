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
 * Anthropic Messages 流式 SSE 解码器：负责内容块增量归并、签名与思考块还原、用量合并及工具参数解析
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
                // ping、content_block_stop、message_stop 等控制事件无需正文累积
            }
        }
    }

    private void onMessageStart(JsonNode root) {
        JsonNode message = root.path("message");
        String reason = ModelHttp.text(message.get("stop_reason"));
        if (!reason.isBlank()) {
            stopReason = reason;
        }
        mergeUsage(message.get("usage"));
    }

    private void onBlockStart(JsonNode root) {
        int index = root.path("index").asInt(blocks.size());
        JsonNode block = root.path("content_block");
        String type = ModelHttp.text(block.get("type"));
        StreamBlock entry = new StreamBlock(type, ModelHttp.text(block.get("id")), ModelHttp.text(block.get("name")),
                block.get("input"));
        blocks.put(index, entry);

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

    private void onBlockDelta(JsonNode root) {
        int index = root.path("index").asInt(-1);
        StreamBlock block = blocks.get(index);
        JsonNode delta = root.path("delta");
        String deltaType = ModelHttp.text(delta.get("type"));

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

    private void onMessageDelta(JsonNode root) {
        String reason = ModelHttp.text(root.path("delta").get("stop_reason"));
        if (!reason.isBlank()) {
            stopReason = reason;
        }
        JsonNode usage = root.hasNonNull("usage") ? root.get("usage") : root.path("delta").get("usage");
        mergeUsage(usage);
    }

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

    ModelResponse finish() {
        ModelResponse.FinishReason reason = AnthropicMessagesResponseParser.finishReason(stopReason);
        List<ToolCall> calls = parseStreamToolCalls(reason);
        int beforeCitations = text.length();
        NativeModelCitations.append(text, citations, url -> url.replace("(", "%28").replace(")", "%29"));
        if (text.length() > beforeCitations) {
            ModelHttp.emit(textDelta, text.substring(beforeCitations));
        }

        ModelUsage usage = mergedUsage.isEmpty() ? null : ModelUsageParser.parse(mapper.valueToTree(mergedUsage));
        List<Map<String, Object>> thinkingBlocks = new ArrayList<>();
        for (StreamBlock block : blocks.values()) {
            collectReplayBlock(block, thinkingBlocks);
        }

        String reasoning = ReasoningEnvelope.encodeAnthropicOutput(mapper, thinkingBlocks, text.toString(), calls,
                source);
        return new ModelResponse(text.toString(), calls, usage, reason, reasoning).requireOutput();
    }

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
        if (!"redacted_thinking".equals(block.type) || block.redactedData.isBlank()) return;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "redacted_thinking");
        item.put("data", block.redactedData);
        thinkingBlocks.add(item);
    }

    private void appendThinkingReplayBlock(StreamBlock block, List<Map<String, Object>> thinkingBlocks) {
        String sig = block.signature.toString();
        if (sig.isBlank() && !adapter.providerThinking()) return;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "thinking");
        item.put("thinking", block.thinking.toString());
        if (!sig.isBlank()) item.put("signature", sig);
        thinkingBlocks.add(item);
    }

    private List<ToolCall> parseStreamToolCalls(ModelResponse.FinishReason reason) {
        if (reason != ModelResponse.FinishReason.STOP && reason != ModelResponse.FinishReason.TOOL_CALLS) {
            return List.of();
        }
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
