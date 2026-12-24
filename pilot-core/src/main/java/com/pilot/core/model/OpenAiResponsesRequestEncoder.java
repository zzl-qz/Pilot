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
 * OpenAI Responses API 请求体编码器：负责上下文裁剪、历史输出回放、加密推理项过滤与工具声明组装
 */
final class OpenAiResponsesRequestEncoder {

    private OpenAiResponsesRequestEncoder() {
    }

    static Map<String, Object> encode(ObjectMapper mapper, String model, ModelProfile profile,
            ModelProfile activeProfile, Set<NativeCapability> capabilities, ModelParameterState parameters,
            ModelCapacity capacity, String source, boolean deepSeek, String reasoningEffort,
            Set<String> rejectedCiphertexts, List<Message> messages, List<ToolDefinition> definitions, boolean stream) {
        // 先执行上下文预算裁剪和 Responses 协议轮次净化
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

        // 组装自定义工具与受允许的原生工具（如 web_search）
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

        // 构造请求体并应用推理选项、缓存键及参数投影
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
            // 带历史工具调用的压缩或收尾保留 tools 维持缓存前缀，仅用 tool_choice="none" 禁调工具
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

    private static void addReasoningOptions(Map<String, Object> body, ModelProfile profile, String model,
            String reasoningEffort, ModelRequestScope.State scope) {
        ModelAdapter adapter = ModelAdapter.forRequest(profile, model, "openai-responses", reasoningEffort);
        adapter.applyResponses(body, OpenAiResponsesModelClient.isReasoningModel(model), scope.reasoningEffort(),
                reasoningEffort, OpenAiResponsesModelClient.VALID_EFFORTS);
    }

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
        for (JsonNode item : items) {
            if (!replayItem(mapper, deepSeek, rejectedCiphertexts, restored, item, message, cursors)) return false;
        }
        int offset = cursors[0];
        int nextCall = cursors[1];
        if (nextCall == 0 && offset == 0) {
            input.addAll(restored);
            return false;
        }
        if (nextCall != message.toolCalls().size()) return false;
        if (offset < message.content().length()) {
            restored.add(Map.of("role", "assistant", "content", message.content().substring(offset)));
        }
        input.addAll(restored);
        return true;
    }

    private static boolean replayItem(ObjectMapper mapper, boolean deepSeek, Set<String> rejectedCiphertexts,
            List<Map<String, Object>> restored, JsonNode item, Message message, int[] cursors) {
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

    private static boolean replayFunctionCallItem(ObjectMapper mapper, List<Map<String, Object>> restored,
            JsonNode item, Message message, int[] cursors) {
        if (cursors[1] >= message.toolCalls().size()) return false;
        ToolCall call = message.toolCalls().get(cursors[1]++);
        if (!call.callId().equals(ModelHttp.text(item.get("call_id")))) return false;
        restored.add(functionCall(mapper, call, ModelHttp.text(item.get("id"))));
        return true;
    }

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
