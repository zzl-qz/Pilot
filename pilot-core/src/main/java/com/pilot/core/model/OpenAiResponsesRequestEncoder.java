package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.util.Sha256;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把对话整理成 Responses 的输入。上一轮可能先说了一句话，再调用工具，接着又说了几句，这个顺序要保留。
 */
final class OpenAiResponsesRequestEncoder {

    private OpenAiResponsesRequestEncoder() {
    }

    // 先处理历史消息，确定这一轮能用哪些工具，最后才把本次请求的选项加进去
    static Map<String, Object> encode(ObjectMapper mapper, String model, ModelProfile profile,
            ModelProfile activeProfile, Set<NativeCapability> capabilities, ModelParameterState parameters,
            ModelCapacity capacity, String source, boolean deepSeek, String reasoningEffort,
            Set<String> rejectedCiphertexts, List<Message> messages, List<ToolDefinition> definitions, boolean stream) {
        // 删掉放不下的旧消息后，还要检查剩下的工具调用和结果能不能对上
        messages = RequestBudget.enforce(messages, definitions, capacity, source);
        messages = ConversationProtocolSanitizer.sanitize(messages,
                ConversationProtocolSanitizer.ProviderKind.OPENAI_RESPONSES);

        List<Map<String, Object>> input = new ArrayList<>();
        for (Message message : messages) {
            if ("tool".equals(message.role())) {
                input.add(Map.of("type", "function_call_output", "call_id", message.toolCallId(), "output",
                        message.content()));
            } else if ("assistant".equals(message.role())) {
                appendAssistant(mapper, source, deepSeek, rejectedCiphertexts, input, message);
            } else {
                input.add(Map.of("role", message.role(), "content", content(message)));
            }
        }

        // 调用方传进来的工具和模型自带的网页搜索放在同一份列表里
        ModelRequestScope.State scope = ModelRequestScope.current();
        boolean toolsDisabled = scope.toolsDisabled();
        Set<NativeCapability> activeNative = NativeCapability.permitted(capabilities);
        boolean hasDefinitions = definitions != null && !definitions.isEmpty();
        List<Map<String, Object>> requestTools = new ArrayList<>();
        if (hasDefinitions) {
            definitions.stream().filter(definition -> !NativeToolNames.isHidden(definition.name(), activeNative))
                    .forEach(definition -> requestTools.add(Map.of("type", "function", "name", definition.name(),
                            "description", definition.description(), "parameters", definition.parameters())));
        }
        if ((!toolsDisabled || hasDefinitions) && activeNative.contains(NativeCapability.WEB_SEARCH)) {
            requestTools.add(Map.of("type", "web_search"));
        }

        // 根据当前模型和服务实际接受的字段填入思考设置和缓存选项
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("max_output_tokens", capacity.outputTokens());
        if (!deepSeek) {
            body.put("store", false);
        }
        body.put("input", input);
        addReasoningOptions(body, profile, model, reasoningEffort, scope);

        if (!deepSeek && !ModelProfile.CACHE_NONE.equals(activeProfile.cacheMode())
                && !parameters.disabled("prompt_cache_key") && !scope.cacheGroup().isBlank()
                && (activeProfile.cacheKey() || ModelProfile.supportsOpenAiCacheKey(model))) {
            body.put("prompt_cache_key", ModelHttp.promptCacheKey(scope.cacheGroup()));
        }
        if (!toolsDisabled) {
            body.put("tools", requestTools);
        } else if (hasDefinitions) {
            // 这轮只要总结时仍保留工具列表，避免开头变动影响缓存，用 tool_choice=none 禁止发起新调用
            body.put("tools", requestTools);
            body.put("tool_choice", "none");
        } else {
            body.put("tool_choice", "none");
        }
        if (stream) {
            body.put("stream", true);
        }
        parameters.project(body, toolsDisabled, false);
        return body;
    }

    // 由当前模型决定思考强度怎么填、要不要带回加密内容
    private static void addReasoningOptions(Map<String, Object> body, ModelProfile profile, String model,
            String reasoningEffort, ModelRequestScope.State scope) {
        ModelAdapter adapter = ModelAdapter.forRequest(profile, model, "openai-responses", reasoningEffort);
        adapter.applyResponses(body, OpenAiResponsesModelClient.isReasoningModel(model), scope.reasoningEffort(),
                reasoningEffort, OpenAiResponsesModelClient.VALID_EFFORTS);
    }

    // 能还原原来的输出顺序就沿用，还原不了时照常发送助手消息和工具调用
    private static void appendAssistant(ObjectMapper mapper, String source, boolean deepSeek,
            Set<String> rejectedCiphertexts, List<Map<String, Object>> input, Message message) {
        JsonNode output = ReasoningEnvelope.decodeOpenAiOutput(mapper, message, source);
        if (output != null && replay(mapper, deepSeek, rejectedCiphertexts, input, output, message)) {
            return;
        }
        if (!message.hasToolCalls() || !message.content().isBlank()) {
            input.add(Map.of("role", "assistant", "content", content(message)));
        }
        for (ToolCall call : message.toolCalls()) {
            input.add(functionCall(mapper, call, ""));
        }
    }

    /**
     * 复用通过来源和消息摘要校验的输出顺序，正文与参数仅从历史消息中读取
     */
    private static boolean replay(ObjectMapper mapper, boolean deepSeek, Set<String> rejectedCiphertexts,
            List<Map<String, Object>> input, JsonNode items, Message message) {
        List<Map<String, Object>> restored = new ArrayList<>();
        int[] cursors = new int[2]; // [0]=正文偏移, [1]=下个工具调用下标

        // 先在临时列表里按原顺序还原，避免中途发现记录对不上时，半条回复已经发进请求。
        for (JsonNode item : items) {
            if (!replayItem(mapper, deepSeek, rejectedCiphertexts, restored, item, message, cursors)) return false;
        }
        int offset = cursors[0];
        int nextCall = cursors[1];
        if (nextCall == 0 && offset == 0) {
            input.addAll(restored);
            return false;
        }

        // 工具调用必须一一对上。正文还有没用完的部分，可以直接补在最后。
        if (nextCall != message.toolCalls().size()) return false;
        if (offset < message.content().length()) {
            restored.add(Map.of("role", "assistant", "content", message.content().substring(offset)));
        }
        input.addAll(restored);
        return true;
    }

    // 按顺序把上一轮的内容还原出来。只要有一项对不上，就让调用方重新按普通消息处理
    private static boolean replayItem(ObjectMapper mapper, boolean deepSeek, Set<String> rejectedCiphertexts,
            List<Map<String, Object>> restored, JsonNode item, Message message, int[] cursors) {
        // 不把没认出来的字段直接发给服务，以免整条请求都被拒绝
        return switch (ModelHttp.text(item.get("type"))) {
            case "reasoning", "deepseek_reasoning" -> {
                replayReasoning(deepSeek, rejectedCiphertexts, restored, item);
                yield true;
            }
            case "message" -> replayMessageItem(restored, item, message, cursors);
            case "function_call" -> replayFunctionCallItem(mapper, restored, item, message, cursors);
            case "web_search_call" -> {
                restored.add(ModelHttp.toObjectMap(mapper, item));
                yield true;
            }
            default -> false;
        };
    }

    // 按记下的长度从原文切出这一段，并还原它是过程说明还是最终回答
    private static boolean replayMessageItem(List<Map<String, Object>> restored, JsonNode item, Message message,
            int[] cursors) {
        int offset = cursors[0];
        int size = item.path("size").asInt(-1);
        if (size <= 0 || size > message.content().length() - offset) return false;
        String text = message.content().substring(offset, offset + size);
        String phase = ModelHttp.text(item.get("phase"));
        restored.add(phase.isBlank() ? Map.of("role", "assistant", "content", text)
                : Map.of("role", "assistant", "content", text, "phase", phase));
        cursors[0] = offset + size;
        return true;
    }

    // 先核对调用编号，别把另一个工具的参数拼到这次调用上
    private static boolean replayFunctionCallItem(ObjectMapper mapper, List<Map<String, Object>> restored,
            JsonNode item, Message message, int[] cursors) {
        if (cursors[1] >= message.toolCalls().size()) return false;
        ToolCall call = message.toolCalls().get(cursors[1]++);
        if (!call.callId().equals(ModelHttp.text(item.get("call_id")))) return false;
        restored.add(functionCall(mapper, call, ModelHttp.text(item.get("id"))));
        return true;
    }

    // DeepSeek 要的是原来的思考内容，OpenAI 用的是密文，已经被拒绝的那条不能再发
    private static void replayReasoning(boolean deepSeek, Set<String> rejectedCiphertexts,
            List<Map<String, Object>> restored, JsonNode item) {
        if (deepSeek) {
            if ("deepseek_reasoning".equals(ModelHttp.text(item.get("type")))) {
                restored.add(Map.of("type", "reasoning", "content", item.path("content")));
            }
            return;
        }
        Map<String, Object> reasoning = OpenAiResponsesOutputAssembler.extractReasoningItem(item);
        if (reasoning != null && reasoning.get("encrypted_content") instanceof String cipher
                && !rejectedCiphertexts.contains("cipher:" + Sha256.hex(cipher))) {
            restored.add(reasoning);
        }
    }

    // 工具参数按固定的键顺序写入，同一份参数每次转成 JSON 都一样
    private static Map<String, Object> functionCall(ObjectMapper mapper, ToolCall call, String itemId) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "function_call");
        if (!itemId.isBlank()) {
            item.put("id", itemId);
        }
        item.put("call_id", call.callId());
        item.put("name", call.name());
        item.put("arguments", mapper.writeValueAsString(
                CanonicalJson.ordered(call.args() == null ? Map.of() : call.args())));
        return item;
    }

    // 纯文本直接写字符串，有图时把文字和图片分成几项一起发
    private static Object content(Message message) {
        List<ModelHttp.ContentPart> parts = ModelHttp.contentParts(message);
        if (parts.isEmpty()) {
            return message.content();
        }
        return parts.stream().map(part -> switch (part) {
            case ModelHttp.TextPart text -> Map.<String, Object>of("type", "input_text", "text", text.text());
            case ModelHttp.ImagePart image ->
                Map.<String, Object>of("type", "input_image", "image_url", image.dataUrl());
        }).toList();
    }
}
