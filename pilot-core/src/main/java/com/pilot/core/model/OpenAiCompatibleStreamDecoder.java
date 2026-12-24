package com.pilot.core.model;

import com.pilot.core.http.BoundedHttp;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.kit.provider.SseReader;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 逐行读取聊天接口的回答。一次工具调用的参数可能分很多次发来，一条消息也可能跨好几行。
 */
class OpenAiCompatibleStreamDecoder {

    private final ObjectMapper objectMapper; // JSON 解析器
    private final ModelAdapter adapter; // 当前请求模型适配器
    private final String source; // 推理信封来源标识
    private final Consumer<String> textDelta; // 正文增量回调
    private final Consumer<String> reasoningDelta; // 推理增量回调

    private final StringBuilder content = new StringBuilder();
    private final StringBuilder reasoning = new StringBuilder();
    private final InlineThoughtSplitter thoughts = new InlineThoughtSplitter();
    private final LinkedHashMap<Integer, StreamToolPart> toolParts = new LinkedHashMap<>();
    private int nextToolIndex;
    private ModelUsage reportedUsage;
    private ModelResponse.FinishReason finishReason = ModelResponse.FinishReason.UNKNOWN;

    OpenAiCompatibleStreamDecoder(ObjectMapper objectMapper, ModelAdapter adapter, String source,
            Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        this.objectMapper = objectMapper;
        this.adapter = adapter;
        this.source = source;
        this.textDelta = textDelta;
        this.reasoningDelta = reasoningDelta;
    }

    /**
     * 按流读取回答，也兼容代理一次性返回整份 JSON 的情况。
     */
    ModelResponse readStream(BoundedHttp.Exchange response, List<Message> messages) throws IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            ModelResponse nonSse = readLines(reader, response, messages);
            if (nonSse != null) return nonSse;
        }
        return finish(messages);
    }

    // 代理可能回了一个错误页面。先检查开头，再决定按流还是按普通 JSON 读取
    private ModelResponse readLines(BufferedReader reader, BoundedHttp.Exchange response, List<Message> messages)
            throws IOException {
        StringBuilder sseData = new StringBuilder();
        boolean sawEvent = false;
        String line;

        // 空行表示这条消息结束，冒号开头只是心跳，读到 [DONE] 才表示回答结束
        while ((line = SseReader.readLine(reader, BoundedHttp.SSE_LINE_CHARS)) != null) {
            ModelResponse nonSse = tryHandleNonSseFirstLine(sawEvent, line, reader, response, messages);
            if (nonSse != null) return nonSse;
            if (line.isBlank()) {
                flushPendingFrame(sseData);
                continue;
            }
            if (line.startsWith(":")) {
                response.recordHeartbeat();
                continue;
            }
            if (!line.startsWith("data:")) continue;
            sawEvent = true;
            String data = line.substring(5).strip();
            if (data.isEmpty()) continue;
            response.recordProgress();
            if ("[DONE]".equals(data)) {
                flushPendingFrame(sseData);
                break;
            }
            consumeDataLine(sseData, data);
        }
        flushPendingFrame(sseData);
        return null;
    }

    // 首行还没见到任何 data: 事件时，检测是不是网关退回了 HTML 错误页或整包 JSON 响应
    private ModelResponse tryHandleNonSseFirstLine(boolean sawEvent, String line, BufferedReader reader,
            BoundedHttp.Exchange response, List<Message> messages) throws IOException {
        if (sawEvent) return null;
        String trimmed = line.stripLeading();
        Checks.isTrue(!ModelHttp.looksLikeHtml(trimmed),
                () -> new ModelClientException(ModelFailureKind.TRANSIENT,
                        "流式模型端点返回了 HTML 页面而非 SSE 数据：" + ModelHttp.snippet(trimmed)));
        if (!trimmed.startsWith("{")) return null;
        response.enableByteProgress();
        String rest = SseReader.readLimitedRemaining(reader, BoundedHttp.SSE_LINE_CHARS,
                BoundedHttp.JSON_BYTES - trimmed.length() - 1);
        String rawJson = rest.isEmpty() ? trimmed : trimmed + "\n" + rest;
        return OpenAiCompatibleResponseParser.handleNonSseJsonResponse(objectMapper, adapter, source,
                rawJson, messages, textDelta, reasoningDelta);
    }

    // 单行能读懂就直接用，读不完整再等下一行
    private void consumeDataLine(StringBuilder sseData, String data) {
        // 前面没留半条消息时，先试试这一行本身是不是完整的 JSON
        if (sseData.isEmpty()) {
            JsonNode singleLine = tryParseJson(data);
            if (singleLine != null) {
                applyFrame(singleLine, data);
            } else {
                sseData.append(data);
            }
            return;
        }

        // 各行拼起来也要限制长度，不能因为等不到结尾就一直占用内存
        Checks.isTrue(sseData.length() + data.length() + 1 <= BoundedHttp.SSE_LINE_CHARS,
                () -> new ModelClientException(ModelFailureKind.PERMANENT, "流式 SSE 多行事件超过大小限制"));
        sseData.append('\n').append(data);
        JsonNode combined = tryParseJson(sseData.toString());
        if (combined != null) {
            applyFrame(combined, sseData.toString());
            sseData.setLength(0);
        }
    }

    // 遇到空行或连接结束，就不能再指望下一行来补齐这次的内容
    private void flushPendingFrame(StringBuilder sseData) {
        if (sseData.isEmpty()) {
            return;
        }
        parseAndApplySseFrame(sseData.toString());
        sseData.setLength(0);
    }

    // 这里解析失败可能只是还没收完，先不报错
    private JsonNode tryParseJson(String payload) {
        try {
            JsonNode node = objectMapper.readTree(payload);
            return node != null && node.isObject() ? node : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    // 已经到了这条消息的末尾，还读不出来就说明内容不完整
    private void parseAndApplySseFrame(String payload) {
        JsonNode root;
        try {
            root = objectMapper.readTree(payload);
        } catch (RuntimeException e) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "流式模型返回了不完整的 JSON 帧", e);
        }
        applyFrame(root, payload);
    }

    // 有些消息只带用量或错误信息，不能因为没找到正文就直接丢掉
    private void applyFrame(JsonNode root, String rawData) {
        // 先检查服务发回的错误，再记下这一段带来的用量
        JsonNode error = root.get("error");
        Checks.isTrue(error == null || error.isNull(),
                () -> OpenAiCompatibleResponseParser.streamError(error, rawData));

        ModelUsage chunkUsage = OpenAiCompatibleResponseParser.reportedUsage(root.get("usage"));
        if (chunkUsage != null) {
            reportedUsage = chunkUsage;
        }

        // 只读第一份候选回答，同时记下它为什么停止
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            return;
        }
        String finish = ModelHttp.text(choices.get(0).get("finish_reason"));
        if (!finish.isBlank()) {
            finishReason = ModelResponse.FinishReason.fromWire(finish);
        }

        JsonNode delta = choices.get(0).path("delta");
        String thought = InlineThoughtSplitter.normalizeReasoningMarkdown(
                OpenAiCompatibleResponseParser.reasoningText(delta));
        if (!thought.isEmpty()) {
            reasoning.append(thought);
            ModelHttp.emit(reasoningDelta, thought);
        }

        // 正文里有时还夹着思考，工具参数则要按工具编号各自拼接
        acceptContentDelta(delta.get("content"));

        JsonNode calls = delta.path("tool_calls");
        if (!calls.isArray()) return;
        for (JsonNode call : calls) {
            accumulateToolCall(call);
        }
    }

    // <think> 标签也可能被拆在两段里，所以要把文字连续送给同一个拆分器
    private void acceptContentDelta(JsonNode textNode) {
        if (textNode == null || textNode.isNull()) return;
        thoughts.accept(OpenAiCompatibleResponseParser.answerText(textNode), piece -> {
            content.append(piece);
            ModelHttp.emit(textDelta, piece);
        }, piece -> {
            reasoning.append(piece);
            ModelHttp.emit(reasoningDelta, piece);
        });
    }

    // 工具名、编号和参数可能分开到达，拼接时要找对同一次调用
    private void accumulateToolCall(JsonNode call) {
        String idPiece = ModelHttp.text(call.get("id"));
        JsonNode function = call.path("function");
        String namePiece = ModelHttp.text(function.get("name"));
        int index = resolveToolCallIndex(call, idPiece, namePiece);
        nextToolIndex = Math.max(nextToolIndex, index + 1);
        StreamToolPart part = toolParts.computeIfAbsent(index, ignored -> new StreamToolPart());
        part.mergeId(idPiece);
        part.mergeName(namePiece);
        JsonNode argsNode = function.get("arguments");
        if (argsNode != null && !argsNode.isNull()) {
            ModelHttp.appendToolArguments(part.arguments, ModelHttp.text(argsNode));
        }
    }

    // 优先用服务给的序号，缺了就按调用编号找，实在没有才接在最近那次调用上
    private int resolveToolCallIndex(JsonNode call, String idPiece, String namePiece) {
        int explicit = toolCallIndex(call, -1);
        if (explicit >= 0) return explicit;
        if (toolParts.isEmpty()) return nextToolIndex;
        int lastIndex = Math.max(0, nextToolIndex - 1);
        StreamToolPart last = toolParts.get(lastIndex);
        if (!idPiece.isEmpty()) return findToolCallIndexById(idPiece, lastIndex, last);
        if (namePiece.isEmpty()) return lastIndex;
        if (last != null && (last.name.isEmpty() || last.name.equals(namePiece))) return lastIndex;
        return nextToolIndex;
    }

    // 同一个调用编号后续传来的参数，要接在之前那一段后面
    private int findToolCallIndexById(String idPiece, int lastIndex, StreamToolPart last) {
        if (last != null && !last.id.isEmpty() && last.id.equals(idPiece)) return lastIndex;
        for (Map.Entry<Integer, StreamToolPart> entry : toolParts.entrySet()) {
            if (idPiece.equals(entry.getValue().id)) return entry.getKey();
        }
        return nextToolIndex;
    }

    // 先确认模型已经结束，再发完剩余的文字、读工具参数，避免执行到一半就断掉的调用
    private ModelResponse finish(List<Message> messages) {
        // 1. 没收到有效 finish_reason 一律当断流不完整，严禁提交半截结果或误跑工具
        Checks.isTrue(finishReason != ModelResponse.FinishReason.UNKNOWN,
                () -> new ModelClientException(ModelFailureKind.INCOMPLETE,
                        "模型流在有效 finish_reason 到达前结束，未提交本次输出或执行工具"));
        thoughts.finish(piece -> {
            content.append(piece);
            ModelHttp.emit(textDelta, piece);
        }, piece -> {
            reasoning.append(piece);
            ModelHttp.emit(reasoningDelta, piece);
        });

        // 2. 仅正常结束或 tool_calls 结束时才解析工具参数并去重，长度截断时放弃半截工具
        List<ToolCall> calls;
        if (!OpenAiCompatibleResponseParser.usable(finishReason)) {
            calls = List.of();
        } else {
            List<ToolCall> built = new ArrayList<>(toolParts.size());
            for (StreamToolPart part : toolParts.values()) {
                String name = Checks.isNotBlank(part.name,
                        () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                                "流式 tool_call 缺少 function.name"));
                built.add(new ToolCall(part.id.strip(), name,
                        ModelHttp.parseToolArgs(objectMapper, part.arguments.toString(), name)));
            }
            calls = OpenAiCompatibleResponseParser.uniqueCalls(built);
        }

        // 3. 缺失服务端 usage 时走本地粗估，并绑定推理归属后输出最终响应
        ModelUsage finalUsage = reportedUsage != null ? reportedUsage
                : OpenAiCompatibleResponseParser.estimatedUsage(objectMapper, messages, content.toString(), calls);
        return new ModelResponse(content.toString(), calls, finalUsage, finishReason,
                OpenAiCompatibleResponseParser.bindReasoning(adapter, source,
                        InlineThoughtSplitter.normalizeReasoningMarkdown(reasoning.toString()))).requireOutput();
    }

    // 宽松解析工具分片的 index（兼容整型和字符串数字两种写法）
    private static int toolCallIndex(JsonNode call, int fallback) {
        JsonNode node = call.get("index");
        if (node == null || node.isNull()) return fallback;
        if (node.isIntegralNumber()) return node.intValue();
        if (!node.isString()) return fallback;
        try {
            return Integer.parseInt(node.asString().strip());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static class StreamToolPart {
        private String id = "";
        private String name = "";
        private final StringBuilder arguments = new StringBuilder();

        // 同一个位置前后给了两个不同的调用编号，参数可能已经串在一起了，不能继续执行
        private void mergeId(String piece) {
            if (piece == null || piece.isEmpty()) {
                return;
            }
            Checks.isTrue(id.isEmpty() || id.equals(piece),
                    () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "流式工具调用的 index 与 ID 冲突，已取消执行"));
            id = piece;
        }

        private void mergeName(String piece) {
            name = mergeIdentifier(name, piece);
        }

        // 合并可能逐段吐出或整段重发的工具名称（支持全量覆盖和增量拼接两种网关风格）
        private static String mergeIdentifier(String current, String piece) {
            if (piece == null || piece.isEmpty() || current.equals(piece)) {
                return current;
            }
            if (current.isEmpty() || piece.startsWith(current)) {
                return piece;
            }
            return current + piece;
        }
    }
}
