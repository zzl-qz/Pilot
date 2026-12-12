package com.pilot.core.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 通用模型文本工具协议降级：仅对 {@link ModelProfile#PROVIDER_GENERIC} 生效，
 * 且仅在当前运行内发生「端点明确拒绝原生 tools」或「连续两次返回非法工具调用 JSON」时切换；
 * 官方供应商（OpenAI / Anthropic / Gemini / DeepSeek）与正常正文/代码示例绝不触发或解析此协议。
 */
public final class TextToolCallProtocol {
    private static final ObjectMapper JSON = Jsons.mapper();
    private static final Pattern TOOL_CALL_BLOCK = Pattern.compile("(?is)<tool_call\\b[^>]*>([\\s\\S]*?)</tool_call>");

    private TextToolCallProtocol() {
    }

    /**
     * 将包含工具调用与工具结果的消息历史转换为纯文本对话，并在尾部附带一次性文本工具协议说明。
     */
    public static List<Message> adaptRequest(List<Message> messages, List<ToolDefinition> tools) {
        List<Message> base = messages == null ? List.of() : messages;
        if (tools == null || tools.isEmpty()) {
            return List.copyOf(base);
        }
        ArrayList<Message> adapted = new ArrayList<>(base.size() + 1);
        for (Message msg : base) {
            if ("assistant".equals(msg.role()) && !msg.toolCalls().isEmpty()) {
                adapted.add(rewriteAssistantWithTextCalls(msg));
            } else if ("tool".equals(msg.role())) {
                String callId = msg.toolCallId() == null ? "" : msg.toolCallId().replace("\"", "");
                adapted.add(
                    Message.user("<tool_result call_id=\"" + callId + "\">\n" + msg.content() + "\n</tool_result>"));
            } else {
                adapted.add(msg);
            }
        }
        adapted.add(Message.ephemeralRuntime(buildInstruction(tools)));
        return List.copyOf(adapted);
    }

    /** 检查正文在 Markdown 围栏代码块和行内反引号代码之外是否存在成对的 {@code <tool_call>...</tool_call>}。 */
    public static boolean containsToolCallTag(String content) {
        if (content == null || content.isEmpty()) {
            return false;
        }
        for (int[] span : parseableSpans(content)) {
            Matcher matcher = TOOL_CALL_BLOCK.matcher(content);
            matcher.region(span[0], span[1]);
            if (matcher.find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析响应正文中 Markdown 围栏与行内反引号代码之外的 {@code <tool_call>...</tool_call>} 块，
     * 返回剥离有效调用块并置 {@link ModelResponse.FinishReason#TOOL_CALLS} 的新响应；无合法调用时原样返回。
     */
    public static ModelResponse parseResponse(ModelResponse response, List<ToolDefinition> allowedTools) {
        if (response == null || response.finishReason() == ModelResponse.FinishReason.LENGTH) {
            return response;
        }
        String content = response.content();
        if (content == null || content.isBlank() || allowedTools == null || allowedTools.isEmpty()) {
            return response;
        }
        Set<String> allowed = allowedTools.stream().map(ToolDefinition::name).collect(Collectors.toSet());
        List<ToolCall> calls = new ArrayList<>();
        List<int[]> stripRanges = new ArrayList<>();
        int seq = 0;
        for (int[] span : parseableSpans(content)) {
            Matcher matcher = TOOL_CALL_BLOCK.matcher(content);
            matcher.region(span[0], span[1]);
            while (matcher.find()) {
                ToolCall parsed = parseSingleCall(matcher.group(1), allowed, seq + 1);
                if (parsed == null) {
                    continue;
                }
                seq++;
                calls.add(parsed);
                stripRanges.add(new int[] {matcher.start(), matcher.end()});
            }
        }
        if (calls.isEmpty()) {
            return response;
        }
        String cleaned = stripRanges(content, stripRanges);
        return new ModelResponse(cleaned, List.copyOf(calls), response.usage(), ModelResponse.FinishReason.TOOL_CALLS,
            response.reasoningContent());
    }

    private static Message rewriteAssistantWithTextCalls(Message msg) {
        StringBuilder body = new StringBuilder();
        if (msg.content() != null && !msg.content().isBlank()) {
            body.append(msg.content().strip()).append("\n\n");
        }
        for (int i = 0; i < msg.toolCalls().size(); i++) {
            ToolCall call = msg.toolCalls().get(i);
            if (i > 0) {
                body.append('\n');
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("name", call.name());
            payload.put("arguments", call.args() == null ? Map.of() : call.args());
            body.append("<tool_call>").append(JSON.writeValueAsString(CanonicalJson.ordered(payload)))
                .append("</tool_call>");
        }
        return new Message(msg.role(), body.toString(), List.of(), msg.toolCallId(), msg.attachments(),
            msg.imagePositions(), msg.reasoningContent());
    }

    private static String buildInstruction(List<ToolDefinition> tools) {
        StringBuilder sb = new StringBuilder();
        sb.append("[文本工具调用协议]\n");
        sb.append("当前模型端点未启用原生函数调用。需要调用工具时，请直接在回复正文输出如下格式（不要包裹在 Markdown 代码块内）：\n");
        sb.append("<tool_call>{\"name\":\"工具名\",\"arguments\":{...}}</tool_call>\n");
        sb.append("如需同时调用多个工具，可按顺序输出多个 <tool_call>...</tool_call> 块；无需调用工具时直接回复用户。\n\n可用工具清单：\n");
        for (ToolDefinition tool : tools) {
            sb.append("- ").append(tool.name());
            if (tool.description() != null && !tool.description().isBlank()) {
                sb.append(": ").append(tool.description().replace('\n', ' ').strip());
            }
            if (tool.parameters() != null && !tool.parameters().isEmpty()) {
                sb.append(" | schema: ").append(JSON.writeValueAsString(CanonicalJson.ordered(tool.parameters())));
            }
            sb.append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private static ToolCall parseSingleCall(String rawBody, Set<String> allowed, int nextSeq) {
        JsonNode root = tryReadObject(rawBody);
        if (root == null) {
            return null;
        }
        String name = firstText(root, "name", "tool", "function");
        if (name.isBlank() || !allowed.contains(name)) {
            return null;
        }
        JsonNode argsNode = root.get("arguments");
        if (argsNode == null) {
            argsNode = root.get("args");
        }
        if (argsNode == null) {
            argsNode = root.get("parameters");
        }
        Map<String, Object> args;
        try {
            args = argsNode == null || argsNode.isNull() ? Map.of() : ModelHttp.parseToolArgs(JSON, argsNode);
        } catch (RuntimeException ignored) {
            return null;
        }
        return new ToolCall("text_call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12), name, args);
    }

    private static JsonNode tryReadObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String stripped = raw.strip();
        try {
            JsonNode direct = JSON.readTree(stripped);
            if (direct != null && direct.isObject()) {
                return direct;
            }
        } catch (RuntimeException ignored) {
            // 下方使用宽容修复器兜底
        }
        String repaired = ModelHttp.repairToolJson(stripped);
        if (repaired == null) {
            return null;
        }
        try {
            JsonNode parsed = JSON.readTree(repaired);
            return parsed != null && parsed.isObject() ? parsed : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String firstText(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode child = node.get(key);
            if (child != null && child.isString()) {
                String value = child.asString().strip();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return "";
    }

    /**
     * 按行追踪 Markdown 围栏代码块（``` / ~~~）与行内反引号代码片段，返回可解析文本工具标签的闭开区间列表。
     */
    private static List<int[]> parseableSpans(String text) {
        List<int[]> nonFenced = nonFencedSpans(text);
        if (nonFenced.isEmpty()) {
            return List.of();
        }
        ArrayList<int[]> spans = new ArrayList<>(nonFenced.size());
        for (int[] block : nonFenced) {
            appendNonInlineCodeSpans(text, block[0], block[1], spans);
        }
        return spans;
    }

    private static void appendNonInlineCodeSpans(String text, int start, int end, List<int[]> out) {
        int cursor = start;
        int i = start;
        while (i < end) {
            if (text.charAt(i) != '`') {
                i++;
                continue;
            }
            int openLen = backtickRunLength(text, i, end);
            int closePos = findClosingBackticks(text, i + openLen, end, openLen);
            if (closePos < 0) {
                i += openLen;
                continue;
            }
            if (i > cursor) {
                out.add(new int[] {cursor, i});
            }
            i = closePos + openLen;
            cursor = i;
        }
        if (cursor < end) {
            out.add(new int[] {cursor, end});
        }
    }

    private static int backtickRunLength(String text, int pos, int end) {
        int run = 0;
        while (pos + run < end && text.charAt(pos + run) == '`') {
            run++;
        }
        return run;
    }

    private static int findClosingBackticks(String text, int from, int end, int targetLen) {
        int i = from;
        while (i < end) {
            if (text.charAt(i) != '`') {
                i++;
                continue;
            }
            int run = backtickRunLength(text, i, end);
            if (run == targetLen) {
                return i;
            }
            i += run;
        }
        return -1;
    }

    /**
     * 按行追踪 Markdown 围栏代码块（``` / ~~~），返回所有位于围栏外的闭开区间 {@code [start, end)} 并合并相邻行。
     */
    private static List<int[]> nonFencedSpans(String text) {
        ArrayList<int[]> spans = new ArrayList<>();
        int len = text.length();
        int idx = 0;
        boolean inFence = false;
        char fenceChar = 0;
        int fenceLen = 0;
        int spanStart = -1;
        while (idx < len) {
            int lineEnd = text.indexOf('\n', idx);
            int nextIdx = lineEnd >= 0 ? lineEnd + 1 : len;
            int trimmedEnd = lineEnd >= 0 && lineEnd > idx && text.charAt(lineEnd - 1) == '\r' ? lineEnd - 1
                : (lineEnd >= 0 ? lineEnd : len);
            int fenceRun = leadingFenceRun(text, idx, trimmedEnd);
            if (!inFence) {
                if (fenceRun >= 3) {
                    if (spanStart >= 0) {
                        spans.add(new int[] {spanStart, idx});
                        spanStart = -1;
                    }
                    inFence = true;
                    fenceChar = text.charAt(skipIndent(text, idx, trimmedEnd));
                    fenceLen = fenceRun;
                } else if (spanStart < 0) {
                    spanStart = idx;
                }
            } else if (isClosingFence(text, idx, trimmedEnd, fenceChar, fenceLen)) {
                inFence = false;
            }
            idx = nextIdx;
        }
        if (!inFence && spanStart >= 0 && spanStart < len) {
            spans.add(new int[] {spanStart, len});
        }
        return spans;
    }

    private static int skipIndent(String text, int start, int end) {
        int i = start;
        int spaces = 0;
        while (i < end && spaces < 3 && text.charAt(i) == ' ') {
            i++;
            spaces++;
        }
        return i;
    }

    private static int leadingFenceRun(String text, int start, int end) {
        int i = skipIndent(text, start, end);
        if (i >= end) {
            return 0;
        }
        char ch = text.charAt(i);
        if (ch != '`' && ch != '~') {
            return 0;
        }
        int run = 0;
        while (i + run < end && text.charAt(i + run) == ch) {
            run++;
        }
        return run;
    }

    private static boolean isClosingFence(String text, int start, int end, char fenceChar, int openLen) {
        int i = skipIndent(text, start, end);
        if (i >= end || text.charAt(i) != fenceChar) {
            return false;
        }
        int run = 0;
        while (i + run < end && text.charAt(i + run) == fenceChar) {
            run++;
        }
        if (run < openLen) {
            return false;
        }
        for (int k = i + run; k < end; k++) {
            if (!Character.isWhitespace(text.charAt(k))) {
                return false;
            }
        }
        return true;
    }

    private static String stripRanges(String content, List<int[]> ranges) {
        StringBuilder out = new StringBuilder(content.length());
        int cursor = 0;
        for (int[] range : ranges) {
            if (range[0] > cursor) {
                out.append(content, cursor, range[0]);
            }
            cursor = Math.max(cursor, range[1]);
        }
        if (cursor < content.length()) {
            out.append(content, cursor, content.length());
        }
        return out.toString().strip();
    }
}
