package com.pilot.core.model;

import com.pilot.core.message.ToolCall;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * OpenAI Responses API 流式 SSE 解码器：按序去重事件帧、合并输出项快照与工具参数分片并实时推送增量
 */
class OpenAiResponsesStreamDecoder {

    private final ObjectMapper mapper;
    private final String source;
    private final boolean deepSeek;
    private final Consumer<String> textDelta;
    private final Consumer<String> reasoningDelta;

    private final StringBuilder text = new StringBuilder();
    private final StringBuilder summary = new StringBuilder();
    private final StringBuilder refusal = new StringBuilder();
    private final InlineThoughtSplitter thoughts = new InlineThoughtSplitter();
    private final List<StreamItem> items = new ArrayList<>();
    private final Map<Integer, StreamItem> byIndex = new HashMap<>();
    private final Map<String, StreamItem> byId = new HashMap<>();
    private final Map<Long, String> sequences = new HashMap<>();
    private final LinkedHashMap<String, String> citations = new LinkedHashMap<>();
    private JsonNode completedResponse;
    private boolean anyEvent;

    // 初始化 Responses 流式解码器，绑定来源指纹和正文/推理增量回调
    OpenAiResponsesStreamDecoder(ObjectMapper mapper, String source, boolean deepSeek, Consumer<String> textDelta,
            Consumer<String> reasoningDelta) {
        this.mapper = mapper;
        this.source = source;
        this.deepSeek = deepSeek;
        this.textDelta = textDelta;
        this.reasoningDelta = reasoningDelta;
    }

    boolean started() {
        return anyEvent;
    }

    // 分发单帧 Responses SSE 事件：按序去重，并路由到输出项归并、工具分片、文本增量或终态收尾
    void dispatch(String eventName, String data) {
        String payload = data == null ? "" : data.strip();
        if (payload.isEmpty() || "[DONE]".equals(payload)) {
            return;
        }
        anyEvent = true;

        JsonNode root;
        try {
            root = mapper.readTree(payload);
        } catch (RuntimeException e) {
            throw new ModelClientException(ModelFailureKind.NETWORK, "流式 Responses 事件 JSON 损坏");
        }

        // 事件名可能在 JSON 里，也可能单独写在 SSE 的 event 行
        String type = ModelHttp.text(root.get("type"));
        if (type.isBlank()) {
            type = eventName == null ? "" : eventName;
        }
        if ((type.isBlank() || "response".equals(type)) && root.path("output").isArray()) {
            // 部分中转仅把完整响应包在单个 data 帧里
            type = "response." + ModelHttp.text(root.get("status"));
            root = mapper.createObjectNode().set("response", root);
        }

        // 先跳过原样重发的消息。结束后又来了不同内容，就不能确定哪一份工具参数才算数
        if (duplicate(root, type, payload)) {
            return;
        }
        if (completedResponse != null) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "完成事件后出现冲突的响应，未执行工具");
        }

        switch (type) {
            case "response.output_item.added", "response.output_item.done" ->
                mergeItem(root.path("item"), root.path("output_index").asInt(-1), type.endsWith(".done"));
            case "response.function_call_arguments.delta", "response.function_call_arguments.done" -> {
                StreamItem item = lookup(ModelHttp.text(root.get("item_id")), root.path("output_index").asInt(-1),
                        "function_call");

                // 结束通知可能带回整份参数，不能把它当新片段再拼一次
                if (type.endsWith(".done")) {
                    item.call.acceptFinalArguments(root.get("arguments"));
                } else {
                    ModelHttp.appendToolArguments(item.call.arguments, ModelHttp.text(root.get("delta")));
                }
            }
            case "response.completed", "response.incomplete" -> terminal(type, root.path("response"));
            case "response.cancelled", "response.canceled" ->
                throw new ModelClientException(ModelFailureKind.INTERRUPTED, "模型响应已取消，未执行工具");
            case "response.failed" ->
                throw OpenAiResponsesOutputAssembler.classifyResponsesFailure(root.path("response").get("error"), "");
            case "error" -> throw OpenAiResponsesOutputAssembler.classifyResponsesFailure(
                    root.hasNonNull("error") ? root.get("error") : root, "");
            default -> acceptText(type, root);
        }
    }

    // 识别重传帧：先按 sequence_number 哈希去重，再兼容重复到达的相同终态完成事件
    private boolean duplicate(JsonNode root, String type, String payload) {
        long sequence = root.path("sequence_number").asLong(-1);
        if (sequence >= 0 && isDuplicateSequence(sequence, type, payload)) return true;
        return completedResponse != null
                && type.equals("response." + ModelHttp.text(completedResponse.get("status")))
                && completedResponse.equals(root.get("response"));
    }

    // 校验同序号事件哈希：完全相同视为网络重传跳过，同号不同内容直接报错防乱流
    private boolean isDuplicateSequence(long sequence, String type, String payload) {
        String digest = Sha256.hex(type + "\n" + payload);
        String previous = sequences.putIfAbsent(sequence, digest);
        if (previous == null) return false;
        if (!previous.equals(digest)) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "同一序号收到多个不同的流式事件");
        }
        return true;
    }

    // 校验并登记 response.completed / response.incomplete 终态响应快照
    private void terminal(String type, JsonNode response) {
        if (response.hasNonNull("error") || "failed".equals(ModelHttp.text(response.get("status")))) {
            throw OpenAiResponsesOutputAssembler.classifyResponsesFailure(response.get("error"), "");
        }
        if (!type.equals("response." + ModelHttp.text(response.get("status")))) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "响应终态与完成事件不一致，未执行工具");
        }
        completedResponse = response;
    }

    // 分发正文、推理摘要、网页引用注解与安全拒答的流式增量事件
    private void acceptText(String type, JsonNode root) {
        switch (type) {
            case "response.output_text.delta", "response.output_text.done" ->
                textPart(root, type.endsWith(".delta"), false);
            case "response.reasoning_summary_text.delta", "response.reasoning_summary_text.done",
                 "response.reasoning_text.delta", "response.reasoning_text.done" -> {
                if (deepSeek == type.startsWith("response.reasoning_text.")) {
                    textPart(root, type.endsWith(".delta"), true);
                }
            }
            case "response.output_text.annotation.added" -> {
                JsonNode annotation = root.path("annotation");
                if ("url_citation".equals(ModelHttp.text(annotation.get("type")))) {
                    NativeModelCitations.add(ModelHttp.text(annotation.get("url")),
                            ModelHttp.text(annotation.get("title")), citations);
                }
            }
            case "response.refusal.delta" -> refusal.append(ModelHttp.text(root.get("delta")));
            default -> {
                // 控制事件无需累积
            }
        }
    }

    /**
     * done 事件是该段完整快照，部分网关仅发送前几个 delta，补差输出且不重复展示
     */
    private void textPart(JsonNode root, boolean delta, boolean reasoning) {
        String piece = ModelHttp.text(root.get(delta ? "delta" : "text"));
        if (piece.isEmpty()) {
            return;
        }
        // 1. 定位到具体输出项与分段缓冲，用来和 done 完整快照做前缀补差
        StringBuilder visible = reasoning ? summary : text;
        StringBuilder part = visible;
        int index = root.path("output_index").asInt(-1);
        String id = ModelHttp.text(root.get("item_id"));
        if (index >= 0 || !id.isBlank()) {
            StreamItem item = lookup(id, index, reasoning ? "reasoning" : "message");
            int position = root.path(reasoning && !deepSeek ? "summary_index" : "content_index").asInt(0);
            part = item.parts.computeIfAbsent(position, ignored -> new StringBuilder());
        }
        // 2. 算出本次净增量后分别送往推理回调或内联思考拆分器
        piece = resolveTextIncrement(piece, delta, reasoning, visible, part);
        if (reasoning) {
            String normalized = InlineThoughtSplitter.normalizeReasoningMarkdown(piece);
            summary.append(normalized);
            ModelHttp.emit(reasoningDelta, normalized);
            return;
        }
        thoughts.accept(piece, chunk -> {
            text.append(chunk);
            ModelHttp.emit(textDelta, chunk);
        }, chunk -> {
            summary.append(chunk);
            ModelHttp.emit(reasoningDelta, chunk);
        });
    }

    // 计算净增量：delta 直接追加，done 则与已收片段比对补出缺失尾巴，多段推理间自动插换行
    private String resolveTextIncrement(String piece, boolean delta, boolean reasoning, StringBuilder visible,
            StringBuilder part) {
        String increment = delta ? piece : diffCompletedPart(piece, part);
        if (part == visible) return increment;
        boolean separator = reasoning && !visible.isEmpty() && part.isEmpty();
        part.append(increment);
        return separator ? "\n" + increment : increment;
    }

    // 校验 done 全文必须以已收 delta 为前缀，并返回未收到的剩余尾巴
    private static String diffCompletedPart(String piece, StringBuilder part) {
        if (!piece.startsWith(part.toString())) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "流式文本分片与完成事件不一致");
        }
        return piece.substring(part.length());
    }

    /**
     * 中转可能只提供 item_id 或 output_index；两者均存在时必须指向同一输出项
     */
    private StreamItem lookup(String id, int index, String type) {
        // 先按 item_id 找原来的内容，缺了再看位置。两者都找不到才新开一项
        StreamItem item = byId.get(id);
        StreamItem indexed = byIndex.get(index);
        if (item == null) {
            item = indexed;
        }
        if (item == null) {
            item = new StreamItem(type);
            items.add(item);
        }
        // 2. 强校验 id / index / type 不能互相打架，通过后补全双索引映射
        if (!type.equals(item.type) || (indexed != null && indexed != item)
                || (index >= 0 && item.outputIndex >= 0 && index != item.outputIndex)
                || (!id.isBlank() && !item.itemId.isBlank() && !id.equals(item.itemId))) {
            throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "流式输出项的标识、位置或类型冲突");
        }
        if (index >= 0) {
            item.outputIndex = index;
            byIndex.put(index, item);
        }
        if (!id.isBlank()) {
            item.itemId = id;
            byId.put(id, item);
        }
        return item;
    }

    // 开始和结束通知说的是同一项，要合在一起，不能把工具调用记两遍
    private StreamItem mergeItem(JsonNode item, int index, boolean done) {
        String type = ModelHttp.text(item.get("type"));
        String id = ModelHttp.text(item.get("id"));
        StreamItem current = lookup(id, index, type);
        if ("function_call".equals(type)) {
            current.mergeCall(item, done);
        } else if (done) {
            current.mergeOutput(item);
        } else if ("message".equals(type)) {
            current.phase = ModelHttp.text(item.get("phase"));
        }
        return current;
    }

    // SSE 流结束收口：合并终态快照、冲出思考缓冲、统一装配 ModelResponse 并补发遗漏尾字
    ModelResponse finish() {
        // 1. 必须先收到终态事件，随后合入 completedResponse.output 快照并冲出内联思考缓冲
        Checks.isTrue(completedResponse != null,
                () -> new ModelClientException(ModelFailureKind.INCOMPLETE, "模型流提前结束且未收到完成事件，未提交本次输出或执行工具"));
        ModelResponse.FinishReason reason = OpenAiResponsesOutputAssembler.finishReasonOf(completedResponse);
        mergeCompletedSnapshot();

        thoughts.finish(chunk -> {
            text.append(chunk);
            ModelHttp.emit(textDelta, chunk);
        }, chunk -> {
            summary.append(chunk);
            ModelHttp.emit(reasoningDelta, chunk);
        });

        // 2. 按 outputIndex 排序送入统一装配器，最后把快照比流式多出的尾巴补吐给前端回调
        items.sort(Comparator.comparingInt(item -> item.outputIndex < 0 ? Integer.MAX_VALUE : item.outputIndex));
        OpenAiResponsesOutputAssembler output = new OpenAiResponsesOutputAssembler(mapper, source, deepSeek, reason);
        output.addCitations(citations);
        for (StreamItem item : items) {
            item.apply(output, completedResponse.has("output"));
        }
        output.prependFallbackSummaryIfMissing(summary.toString());
        output.fillFallbackTextAndRefusal(text, refusal);

        ModelResponse response = output.result(completedResponse);
        if (response.content().startsWith(text.toString())) {
            ModelHttp.emit(textDelta, response.content().substring(text.length()));
        }
        String display = ReasoningEnvelope.displayText(response.reasoningContent());
        if (display.startsWith(summary.toString())) {
            ModelHttp.emit(reasoningDelta, display.substring(summary.length()));
        }
        return response;
    }

    // 把完成事件里附带的 output 快照合并到已有流项并打上 inSnapshot 标记
    private void mergeCompletedSnapshot() {
        if (!completedResponse.has("output")) return;
        if (!completedResponse.path("output").isArray()) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "完成响应的输出项列表无效，未执行工具");
        }
        int index = 0;
        for (JsonNode item : OpenAiResponsesOutputAssembler.distinctOutput(completedResponse.path("output"))) {
            mergeItem(item, index++, true).inSnapshot = true;
        }
    }

    private class StreamCall {
        private String callId = "";
        private String name = "";
        private final StringBuilder arguments = new StringBuilder();
        private String completeArguments = "";
        private boolean completed;

        // 接收函数调用最终完整 arguments，并检查多次 done 事件之间参数不能自相矛盾
        private void acceptFinalArguments(JsonNode argumentsNode) {
            if (argumentsNode == null || argumentsNode.isNull()) {
                return;
            }
            String value = ModelHttp.text(argumentsNode);
            // 兼容旧中转明确返回的空白参数字符串，缺失字段时仍要求存在参数分片
            completed = true;
            if (value.isBlank()) {
                return;
            }
            if (!completeArguments.isEmpty() && !completeArguments.equals(value)
                    && !ModelHttp.parseToolArgs(mapper, completeArguments).equals(ModelHttp.parseToolArgs(mapper, value))) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用的多个完成事件参数不一致");
            }
            completeArguments = value;
        }

        // 校验并解析最终 ToolCall：核对 delta 分片与 completeArguments 一致，防半截参数误执行
        private ToolCall resolved() {
            if (callId.isBlank() || name.isBlank()) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                        "流式 function_call 缺少 call_id 或 name");
            }
            String delta = arguments.toString();
            if (!completed && delta.isBlank()) {
                throw new ModelClientException(ModelFailureKind.INCOMPLETE, "仅收到工具调用起始事件，未收到参数或完成项");
            }
            if (completeArguments.isEmpty()) {
                return new ToolCall(callId, name, ModelHttp.parseToolArgs(mapper, delta, name));
            }
            // 有完成快照时以快照为准，并验证它与之前收到的分片语义一致
            Map<String, Object> result = ModelHttp.parseToolArgs(mapper, completeArguments, name);
            if (!completeArguments.startsWith(delta) && !result.equals(ModelHttp.parseToolArgs(mapper, delta, name))) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用分片与完成事件参数不一致");
            }
            return new ToolCall(callId, name, result);
        }
    }

    private class StreamItem {
        private final String type;
        private final StreamCall call;
        private String itemId = "";
        private int outputIndex = -1;
        private String phase = "";
        private final Map<Integer, StringBuilder> parts = new TreeMap<>();
        private JsonNode completed;
        private boolean incompleteCall;
        private boolean inSnapshot;

        private StreamItem(String type) {
            this.type = type;
            this.call = "function_call".equals(type) ? new StreamCall() : null;
        }

        // 合并 function_call 的 added/done 快照，强校验 call_id 与 name 不允许前后突变
        private void mergeCall(JsonNode item, boolean done) {
            if (done) {
                String status = ModelHttp.text(item.get("status"));
                incompleteCall |= !status.isBlank() && !"completed".equals(status);
            }
            // 校验 call_id 与 name 冲突，再按 done 与否分别走终态赋值或增量追加
            String callId = ModelHttp.text(item.get("call_id"));
            String name = ModelHttp.text(item.get("name"));
            if ((!callId.isBlank() && !call.callId.isBlank() && !callId.equals(call.callId))
                    || (!name.isBlank() && !call.name.isBlank() && !name.equals(call.name))) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用标识或名称与先前分片冲突");
            }
            if (!callId.isBlank()) {
                call.callId = callId;
            }
            if (!name.isBlank()) {
                call.name = name;
            }
            if (done) {
                call.acceptFinalArguments(item.get("arguments"));
                return;
            }
            String value = ModelHttp.text(item.get("arguments"));
            if (!value.isBlank() && !value.contentEquals(call.arguments)) {
                ModelHttp.appendToolArguments(call.arguments, value);
            }
        }

        // 合并多次到达的 reasoning 完成快照：校验密文不冲突，并从旧快照回填新快照漏掉的字段
        private void mergeOutput(JsonNode item) {
            if (!"reasoning".equals(type) || completed == null || !(item instanceof ObjectNode snapshot)) {
                completed = item;
                return;
            }
            // 同一个 reasoning 项若前后密文对不上直接判流损坏，否则补齐缺失的 summary/encrypted_content/content
            if (item.hasNonNull("encrypted_content") && completed.hasNonNull("encrypted_content")
                    && !item.get("encrypted_content").equals(completed.get("encrypted_content"))) {
                throw new ModelClientException(ModelFailureKind.INCOMPLETE, "同一输出项的推理密文不一致");
            }
            ObjectNode merged = snapshot.deepCopy();
            for (String field : List.of("summary", "encrypted_content", "content")) {
                if (shouldBackfillField(item, field)) merged.set(field, completed.get(field));
            }
            completed = merged;
        }

        private boolean shouldBackfillField(JsonNode item, String field) {
            if (!completed.hasNonNull(field)) return false;
            return !item.hasNonNull(field) || (item.path(field).isArray() && item.path(field).isEmpty());
        }

        // 把单个流式项交付给统一装配器：若快照缺失内容则用流式累积的 parts 现场补齐
        private void apply(OpenAiResponsesOutputAssembler output, boolean hasSnapshot) {
            if (call != null) {
                applyCall(output, hasSnapshot);
                return;
            }
            // 部分网关的 completed 快照不带正文/摘要数组，此时用流式攒下的 parts 合成完整项喂给装配器
            boolean reasoning = "reasoning".equals(type);
            String field = reasoning && !deepSeek ? "summary" : "content";
            if (!parts.isEmpty() && (completed == null || completed.path(field).isEmpty())) {
                ObjectNode item = completed instanceof ObjectNode object
                        ? object.deepCopy() : mapper.createObjectNode();
                item.put("type", type);
                if (!phase.isBlank()) item.put("phase", phase);
                String partType = reasoning ? (deepSeek ? "reasoning_text" : "summary_text") : "output_text";
                item.set(field, mapper.valueToTree(
                        parts.values().stream().map(value -> Map.of("type", partType, "text", value.toString())).toList()));
                output.accept(item);
            } else if (completed != null) {
                output.accept(completed);
            }
        }

        // 校验工具项已完成且在终态快照中出现（防已撤回的幽灵工具调用），再登记进装配器
        private void applyCall(OpenAiResponsesOutputAssembler output, boolean hasSnapshot) {
            if (output.finishReason() != ModelResponse.FinishReason.STOP) return;
            if (incompleteCall) {
                throw new ModelClientException(ModelFailureKind.INCOMPLETE, "工具项尚未完成，未执行本次调用");
            }
            ToolCall resolved = call.resolved();
            if (hasSnapshot && !inSnapshot) {
                throw new ModelClientException(ModelFailureKind.INCOMPLETE, "工具调用未出现在完成响应中，未执行工具");
            }
            output.call(resolved, itemId);
        }
    }
}
