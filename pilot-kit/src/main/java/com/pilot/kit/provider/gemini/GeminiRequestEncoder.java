package com.pilot.kit.provider.gemini;

import com.pilot.kit.provider.model.WireAttachment;
import com.pilot.kit.provider.model.WireMessage;
import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireTool;
import com.pilot.kit.provider.model.WireToolCall;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Gemini GenerateContent 请求体编码器（消息交替合并、工具声明与思考配置映射）
 */
final class GeminiRequestEncoder {

    private GeminiRequestEncoder() {
    }

    /**
     * 将协议无关的 WireRequest 编码为 Gemini 请求体 Map
     */
    static Map<String, Object> encodeBody(WireRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        List<Map<String, Object>> contents = new ArrayList<>();
        StringBuilder systemInstruction = new StringBuilder();
        Map<String, String> toolNamesByCallId = new HashMap<>();
        List<Map<String, Object>> pendingToolResponses = new ArrayList<>();
        boolean inLeadingSystem = true;

        // 顺序编码消息，保持 Gemini user/model 交替结构与头部 systemInstruction 不变
        for (WireMessage msg : request.getMessages()) {
            String role = msg.getRole() == null ? "user" : msg.getRole();

            if ("system".equals(role)) {
                handleSystemMessage(msg, inLeadingSystem, systemInstruction, contents, pendingToolResponses);
                continue;
            }
            inLeadingSystem = false;

            if ("tool".equals(role)) {
                collectToolResponse(msg, toolNamesByCallId, pendingToolResponses);
                continue;
            }

            flushPendingToolResponses(contents, pendingToolResponses);
            if ("assistant".equals(role)) {
                appendAssistantMessage(msg, toolNamesByCallId, contents);
            } else {
                appendUserMessage(msg, contents);
            }
        }
        flushPendingToolResponses(contents, pendingToolResponses);

        // 组装顶层 systemInstruction、contents、generationConfig 与 tools
        if (!systemInstruction.isEmpty()) {
            payload.put("systemInstruction",
                    Map.of("parts", List.of(Map.of("text", systemInstruction.toString()))));
        }
        payload.put("contents", contents);

        Map<String, Object> generationConfig = buildGenerationConfig(request);
        if (!generationConfig.isEmpty()) payload.put("generationConfig", generationConfig);

        appendToolsSection(request, payload);
        return payload;
    }

    private static void handleSystemMessage(WireMessage msg, boolean inLeadingSystem,
                                            StringBuilder systemInstruction,
                                            List<Map<String, Object>> contents,
                                            List<Map<String, Object>> pendingToolResponses) {
        String content = msg.getContent();
        if (content == null || content.isBlank()) return;
        // 仅头部 system 进顶层 systemInstruction；运行中途遗留的 system 降级为尾部 user part，
        // 避免动态内容改写顶层指令导致 Gemini 隐式前缀缓存失效
        if (!inLeadingSystem) {
            flushPendingToolResponses(contents, pendingToolResponses);
            appendContent(contents, "user", List.of(Map.of("text", content)));
            return;
        }
        if (!systemInstruction.isEmpty()) systemInstruction.append("\n\n");
        systemInstruction.append(content);
    }

    private static void collectToolResponse(WireMessage msg, Map<String, String> toolNamesByCallId,
                                            List<Map<String, Object>> pendingToolResponses) {
        String callId = msg.getToolCallId();
        String fallbackName = (callId == null || callId.isBlank()) ? "tool" : callId;
        String toolName = toolNamesByCallId.getOrDefault(callId, fallbackName);

        Map<String, Object> fnResp = new LinkedHashMap<>();
        fnResp.put("name", toolName);
        fnResp.put("response", Map.of("output", msg.getContent() == null ? "" : msg.getContent()));
        pendingToolResponses.add(Map.of("functionResponse", fnResp));
    }

    private static void appendAssistantMessage(WireMessage msg, Map<String, String> toolNamesByCallId,
                                               List<Map<String, Object>> contents) {
        List<Map<String, Object>> parts = new ArrayList<>();
        if (msg.getContent() != null && !msg.getContent().isEmpty()) {
            parts.add(Map.of("text", msg.getContent()));
        }
        appendAssistantToolCalls(msg.getToolCalls(), toolNamesByCallId, parts);
        if (parts.isEmpty()) return;
        appendContent(contents, "model", parts);
    }

    private static void appendAssistantToolCalls(List<WireToolCall> toolCalls,
                                                 Map<String, String> toolNamesByCallId,
                                                 List<Map<String, Object>> parts) {
        if (toolCalls == null || toolCalls.isEmpty()) return;
        for (WireToolCall tc : toolCalls) {
            if (tc.getCallId() != null && !tc.getCallId().isBlank()) {
                toolNamesByCallId.put(tc.getCallId(), tc.getName());
            }
            parts.add(buildFunctionCallPart(tc));
        }
    }

    private static Map<String, Object> buildFunctionCallPart(WireToolCall tc) {
        Map<String, Object> callObj = new LinkedHashMap<>();
        callObj.put("name", tc.getName());
        callObj.put("args", tc.getArgs() == null ? Map.of() : tc.getArgs());

        Map<String, Object> part = new LinkedHashMap<>();
        part.put("functionCall", callObj);
        if (tc.getThoughtSignature() != null && !tc.getThoughtSignature().isBlank()) {
            part.put("thoughtSignature", tc.getThoughtSignature());
        }
        return part;
    }

    private static void appendUserMessage(WireMessage msg, List<Map<String, Object>> contents) {
        List<Map<String, Object>> parts = new ArrayList<>();
        String text = msg.getContent() == null ? "" : msg.getContent();
        if (!text.isEmpty() || msg.getAttachments().isEmpty()) {
            parts.add(Map.of("text", text));
        }

        for (WireAttachment att : msg.getAttachments()) {
            if (att == null || att.getBase64Data().isBlank()) continue;
            String mime = att.getMediaType().isBlank() ? "application/octet-stream" : att.getMediaType();
            parts.add(Map.of("inlineData", Map.of("mimeType", mime, "data", att.getBase64Data())));
        }
        appendContent(contents, "user", parts);
    }

    private static void flushPendingToolResponses(List<Map<String, Object>> contents,
                                                  List<Map<String, Object>> pendingToolResponses) {
        if (pendingToolResponses.isEmpty()) return;
        appendContent(contents, "user", List.copyOf(pendingToolResponses));
        pendingToolResponses.clear();
    }

    /**
     * 合并连续同角色内容块，保持 Gemini user/model 交替协议且不破坏已有前缀字节
     */
    private static void appendContent(List<Map<String, Object>> contents, String role,
                                      List<Map<String, Object>> parts) {
        if (parts.isEmpty()) return;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("role", role);
        entry.put("parts", mergePreviousParts(contents, role, parts));
        contents.add(entry);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> mergePreviousParts(List<Map<String, Object>> contents, String role,
                                                                List<Map<String, Object>> parts) {
        if (contents.isEmpty() || !role.equals(contents.getLast().get("role"))) return new ArrayList<>(parts);
        Map<String, Object> previous = contents.removeLast();
        List<Map<String, Object>> merged = new ArrayList<>((List<Map<String, Object>>) previous.get("parts"));
        merged.addAll(parts);
        return merged;
    }

    private static void appendToolsSection(WireRequest request, Map<String, Object> payload) {
        if (request.getTools().isEmpty()) return;
        List<Map<String, Object>> decls = new ArrayList<>(request.getTools().size());
        for (WireTool tool : request.getTools()) {
            Map<String, Object> rawSchema = tool.getParameters() == null
                    ? Map.of("type", "object", "properties", Map.of())
                    : tool.getParameters();
            decls.add(Map.of(
                    "name", tool.getName(),
                    "description", tool.getDescription() == null ? "" : tool.getDescription(),
                    "parameters", GeminiSchemaSanitizer.sanitize(rawSchema)));
        }
        payload.put("tools", List.of(Map.of("functionDeclarations", decls)));

        if (!Boolean.TRUE.equals(request.getAttributes().get("toolsDisabled"))) return;
        payload.put("toolConfig", Map.of("functionCallingConfig", Map.of("mode", "NONE")));
    }

    private static Map<String, Object> buildGenerationConfig(WireRequest request) {
        Map<String, Object> config = new LinkedHashMap<>();
        Object maxOut = request.getAttributes().get("maxOutputTokens");
        if (maxOut instanceof Number number && number.intValue() > 0) {
            config.put("maxOutputTokens", number.intValue());
        }

        Map<String, Object> thinking = buildThinkingConfig(request.getModel(), request.getAttributes());
        if (!thinking.isEmpty()) config.put("thinkingConfig", thinking);
        return config;
    }

    private static Map<String, Object> buildThinkingConfig(String model, Map<String, Object> attributes) {
        String mode = readLowerAttr(attributes, "thinkingMode");
        String effort = readLowerAttr(attributes, "reasoningEffort");
        if ("off".equals(mode) || "none".equals(mode) || "off".equals(effort) || "none".equals(effort)) {
            return Map.of();
        }

        int budget = attributes.get("thinkingBudgetTokens") instanceof Number n ? n.intValue() : 0;
        boolean explicit = "enabled".equals(mode) || "adaptive".equals(mode) || !effort.isEmpty();
        boolean autoModel = (mode.isEmpty() || "auto".equals(mode)) && supportsGeminiThinking(model);
        if (!explicit && !autoModel) return Map.of();

        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("includeThoughts", true);

        if (isGemini3OrLater(model)) {
            applyGemini3Thinking(cfg, effort, budget);
            return cfg;
        }

        int resolvedBudget = budget > 0 ? budget : mapGemini25ThinkingBudget(effort);
        if (resolvedBudget > 0) cfg.put("thinkingBudget", resolvedBudget);
        return cfg;
    }

    private static void applyGemini3Thinking(Map<String, Object> cfg, String effort, int budget) {
        String level = mapGemini3ThinkingLevel(effort);
        if (!level.isEmpty()) {
            cfg.put("thinkingLevel", level);
            return;
        }
        if (budget > 0) cfg.put("thinkingBudget", budget);
    }

    private static String readLowerAttr(Map<String, Object> attributes, String key) {
        Object val = attributes.get(key);
        return val == null ? "" : String.valueOf(val).strip().toLowerCase(Locale.ROOT);
    }

    static boolean isGemini3OrLater(String model) {
        String lower = normalizeModelName(model);
        return lower.startsWith("gemini-3") || lower.startsWith("gemini-4");
    }

    static boolean supportsGeminiThinking(String model) {
        String lower = normalizeModelName(model);
        return lower.startsWith("gemini-2.5")
                || lower.startsWith("gemini-3")
                || lower.startsWith("gemini-4")
                || lower.contains("thinking");
    }

    private static String mapGemini3ThinkingLevel(String effort) {
        return switch (effort) {
            case "minimal" -> "MINIMAL";
            case "low" -> "LOW";
            case "medium" -> "MEDIUM";
            case "high", "xhigh", "max" -> "HIGH";
            default -> "";
        };
    }

    private static int mapGemini25ThinkingBudget(String effort) {
        return switch (effort) {
            case "minimal" -> 1024;
            case "low" -> 2048;
            case "medium" -> 8192;
            case "high", "xhigh", "max" -> 24576;
            default -> 0;
        };
    }

    private static String normalizeModelName(String model) {
        if (model == null || model.isBlank()) return "";
        String lower = model.strip().toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        return (slash >= 0 && slash + 1 < lower.length()) ? lower.substring(slash + 1) : lower;
    }
}
