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
 * Gemini 请求体拼装工具：把通用对话历史翻译成 Gemini 要求的 user/model 交替结构、
 * 顶层 systemInstruction、清洗后的工具声明以及不同代际模型的思考配置
 */
final class GeminiRequestEncoder {

    private GeminiRequestEncoder() {
    }

    /**
     * 把通用 WireRequest 编码成 Gemini GenerateContent 的顶层 JSON Map
     */
    static Map<String, Object> encodeBody(WireRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        List<Map<String, Object>> contents = new ArrayList<>();
        StringBuilder systemInstruction = new StringBuilder();
        Map<String, String> toolNamesByCallId = new HashMap<>(); // 记录 callId -> 工具名，供后面的 tool 结果反查
        List<Map<String, Object>> pendingToolResponses = new ArrayList<>(); // 暂存连续多条工具结果，后面合并成一条 user 消息
        boolean inLeadingSystem = true; // 是否还在对话最开头的 system 段

        // 1. 按顺序扫一遍消息：开头 system 进顶层指令，连续工具结果先攒着，其余按 user/model 交替追加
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

            // 遇到普通 user/assistant 消息前，先把前面攒下来的工具结果刷成一条 user 轮次
            flushPendingToolResponses(contents, pendingToolResponses);
            if ("assistant".equals(role)) {
                appendAssistantMessage(msg, toolNamesByCallId, contents);
            } else {
                appendUserMessage(msg, contents);
            }
        }
        // 循环结束后如果末尾还有没刷出去的工具结果，补刷一次
        flushPendingToolResponses(contents, pendingToolResponses);

        // 2. 组装顶层 systemInstruction、contents、generationConfig 和 tools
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

    /**
     * 处理 system 消息：只有对话最开头的才进顶层 systemInstruction，中途插入的降级成普通 user 文本，
     * 避免动态提示改写顶层指令把 Gemini 的隐式前缀缓存打穿
     */
    private static void handleSystemMessage(WireMessage msg, boolean inLeadingSystem,
                                            StringBuilder systemInstruction,
                                            List<Map<String, Object>> contents,
                                            List<Map<String, Object>> pendingToolResponses) {
        String content = msg.getContent();
        if (content == null || content.isBlank()) return;

        // 已经离开开头段了，说明是运行中途塞进来的提醒，作为 user 文本追加到尾部
        if (!inLeadingSystem) {
            flushPendingToolResponses(contents, pendingToolResponses);
            appendContent(contents, "user", List.of(Map.of("text", content)));
            return;
        }

        // 多条开头 system 消息用空行拼在一起
        if (!systemInstruction.isEmpty()) systemInstruction.append("\n\n");
        systemInstruction.append(content);
    }

    /**
     * 把一条 tool 执行结果先攒进 pendingToolResponses；Gemini 靠工具名而不是 callId 匹配结果，所以先反查工具名
     */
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

    /**
     * 把一条 assistant 消息编码成 Gemini 的 model 轮次（文本正文 + 工具调用列表）；两者都空时跳过
     */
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

    /**
     * 把助手发起的工具调用逐条转成 functionCall part，并把 callId -> 工具名记下来给后续 tool 响应反查
     */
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

    /**
     * 拼出单条 functionCall part；如果模型之前带回了 thoughtSignature，必须原样回传，否则 Gemini 思考模型会报 400
     */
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

    /**
     * 把一条 user 消息编码成文本和 inlineData 附件列表；正文和附件都空时仍保留空 text，防止 Gemini 拒绝空 parts
     */
    private static void appendUserMessage(WireMessage msg, List<Map<String, Object>> contents) {
        List<Map<String, Object>> parts = new ArrayList<>();
        String text = msg.getContent() == null ? "" : msg.getContent();
        if (!text.isEmpty() || msg.getAttachments().isEmpty()) {
            parts.add(Map.of("text", text));
        }

        // 逐个追加非空的 Base64 附件（如截图图片），没标 MIME 时兜底 application/octet-stream
        for (WireAttachment att : msg.getAttachments()) {
            if (att == null || att.getBase64Data().isBlank()) continue;
            String mime = att.getMediaType().isBlank() ? "application/octet-stream" : att.getMediaType();
            parts.add(Map.of("inlineData", Map.of("mimeType", mime, "data", att.getBase64Data())));
        }
        appendContent(contents, "user", parts);
    }

    /**
     * 把攒好的多条工具执行结果一次性打包成一条 user 轮次写进 contents，然后清空暂存区
     */
    private static void flushPendingToolResponses(List<Map<String, Object>> contents,
                                                  List<Map<String, Object>> pendingToolResponses) {
        if (pendingToolResponses.isEmpty()) return;
        appendContent(contents, "user", List.copyOf(pendingToolResponses));
        pendingToolResponses.clear();
    }

    /**
     * 往 contents 末尾追加一轮对话；如果上一条刚好同角色就合并 parts，保证 Gemini 严格 user/model 交替
     */
    private static void appendContent(List<Map<String, Object>> contents, String role,
                                      List<Map<String, Object>> parts) {
        if (parts.isEmpty()) return;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("role", role);
        entry.put("parts", mergePreviousParts(contents, role, parts));
        contents.add(entry);
    }

    /**
     * 检查 contents 最后一条是不是同一个角色：是就弹出并把它的 parts 跟新 parts 拼一起，否则直接用新 parts
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> mergePreviousParts(List<Map<String, Object>> contents, String role,
                                                                List<Map<String, Object>> parts) {
        if (contents.isEmpty() || !role.equals(contents.getLast().get("role"))) return new ArrayList<>(parts);
        Map<String, Object> previous = contents.removeLast();
        List<Map<String, Object>> merged = new ArrayList<>((List<Map<String, Object>>) previous.get("parts"));
        merged.addAll(parts);
        return merged;
    }

    /**
     * 拼装顶层 tools 工具声明（每个参数 Schema 都先过一遍 Gemini 兼容清洗）；若禁用工具则保留声明并把 mode 设为 NONE
     */
    private static void appendToolsSection(WireRequest request, Map<String, Object> payload) {
        if (request.getTools().isEmpty()) return;

        // 逐个工具生成 functionDeclaration，参数 schema 为空时兜底成空 object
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

        // 禁用工具时不删 tools（保住前缀缓存），而是靠 toolConfig.mode=NONE 禁止模型调用
        if (!Boolean.TRUE.equals(request.getAttributes().get("toolsDisabled"))) return;
        payload.put("toolConfig", Map.of("functionCallingConfig", Map.of("mode", "NONE")));
    }

    /**
     * 组装 generationConfig：只写入正数的 maxOutputTokens 以及按模型代际生成的 thinkingConfig
     */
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

    /**
     * 根据模型版本和请求属性生成 Gemini thinkingConfig；明确关掉或模型不支持时返回空 Map
     */
    private static Map<String, Object> buildThinkingConfig(String model, Map<String, Object> attributes) {
        // 1. 显式关掉思考模式就直接返回空，不发 thinkingConfig
        String mode = readLowerAttr(attributes, "thinkingMode");
        String effort = readLowerAttr(attributes, "reasoningEffort");
        if ("off".equals(mode) || "none".equals(mode) || "off".equals(effort) || "none".equals(effort)) {
            return Map.of();
        }

        // 2. 判断是否需要开启：要么调用方显式开了，要么是 auto/默认且当前模型原生支持思考
        int budget = attributes.get("thinkingBudgetTokens") instanceof Number n ? n.intValue() : 0;
        boolean explicit = "enabled".equals(mode) || "adaptive".equals(mode) || !effort.isEmpty();
        boolean autoModel = (mode.isEmpty() || "auto".equals(mode)) && supportsGeminiThinking(model);
        if (!explicit && !autoModel) return Map.of();

        // 3. Gemini 3+ 优先用离散的 thinkingLevel，Gemini 2.5 用 token 预算 thinkingBudget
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

    /**
     * Gemini 3 及以上优先把 effort 映射成 thinkingLevel；没配 effort 时才回退到显式 token 预算
     */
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

    /**
     * 判断是不是 Gemini 3/4 系列（这类模型改用 thinkingLevel 档位控制思考强度）
     */
    static boolean isGemini3OrLater(String model) {
        String lower = normalizeModelName(model);
        return lower.startsWith("gemini-3") || lower.startsWith("gemini-4");
    }

    /**
     * 判断模型是否原生支持 Gemini 思考输出（2.5/3/4 系列或名字里带 thinking）
     */
    static boolean supportsGeminiThinking(String model) {
        String lower = normalizeModelName(model);
        return lower.startsWith("gemini-2.5")
                || lower.startsWith("gemini-3")
                || lower.startsWith("gemini-4")
                || lower.contains("thinking");
    }

    /**
     * 把通用的思考力度词（minimal/low/medium/high）转成 Gemini 3 接口要求的大写枚举值
     */
    private static String mapGemini3ThinkingLevel(String effort) {
        return switch (effort) {
            case "minimal" -> "MINIMAL";
            case "low" -> "LOW";
            case "medium" -> "MEDIUM";
            case "high", "xhigh", "max" -> "HIGH";
            default -> "";
        };
    }

    /**
     * 把通用的思考力度词折算成 Gemini 2.5 使用的 thinkingBudget token 预算
     */
    private static int mapGemini25ThinkingBudget(String effort) {
        return switch (effort) {
            case "minimal" -> 1024;
            case "low" -> 2048;
            case "medium" -> 8192;
            case "high", "xhigh", "max" -> 24576;
            default -> 0;
        };
    }

    /**
     * 剥掉 models/ 等路径前缀并转成小写，方便按模型系列名做前缀匹配
     */
    private static String normalizeModelName(String model) {
        if (model == null || model.isBlank()) return "";
        String lower = model.strip().toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        return (slash >= 0 && slash + 1 < lower.length()) ? lower.substring(slash + 1) : lower;
    }
}
