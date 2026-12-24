package com.pilot.server.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventType;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.kit.util.Checks;
import com.pilot.server.cli.HeadlessCli.Options;
import com.pilot.server.cli.HeadlessCli.OutputFormat;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Headless 批处理输出格式化、NDJSON 事件推送与 JSON Schema 校验工具。
 */
final class HeadlessOutputFormatter {

    private static final String RUN_RESULT_EVENT = "run.result"; // 流式输出终态事件名
    private static final Pattern JSON_FENCE = Pattern.compile("(?s)```(?:json)?\\s*(\\{.*\\}|\\[.*\\])\\s*```"); // Markdown JSON 代码块匹配

    private HeadlessOutputFormatter() {
    }

    /** 加载内联 JSON 字符串或 @文件 形式的 Schema 定义。 */
    static JsonNode loadSchema(String raw, ObjectMapper mapper) throws IOException {
        String content = raw.strip();
        if (content.startsWith("@")) {
            Path file = Path.of(content.substring(1).strip());
            content = Files.readString(file, StandardCharsets.UTF_8);
        }
        JsonNode node = mapper.readTree(content);
        Checks.isTrue(node != null && node.isObject(), "JSON Schema 必须是 JSON 对象");
        return node;
    }

    /** 提取模型回复中的 JSON 内容并按 Schema 递归校验字段类型与必填约束。 */
    static JsonNode extractAndValidateJson(String text, JsonNode schema, ObjectMapper mapper) {
        String candidate = text == null ? "" : text.strip();
        // 有些模型把 JSON 包在 Markdown 代码块里，先拿出里面的正文。
        Matcher fence = JSON_FENCE.matcher(candidate);
        if (fence.find()) {
            candidate = fence.group(1).strip();
        }
        JsonNode parsed;
        try {
            parsed = mapper.readTree(candidate);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("模型最终输出不是合法 JSON：" + e.getMessage());
        }
        Checks.isNotNull(parsed, "模型最终输出为空，无法满足 JSON Schema");
        // 从根节点开始记录路径，出错时能指出具体字段和数组下标。
        validateNode(parsed, schema, "$");
        return parsed;
    }

    /** 只有逐行输出模式才发开始事件，普通 JSON 要等到最后一次性写出。 */
    static void emitRunStarted(PrintStream out, ObjectMapper mapper, Options options) {
        if (options.outputFormat() != OutputFormat.STREAM_JSON) {
            return;
        }
        writeJsonLine(out, mapper,
            Map.of("type", EventType.RUN_STARTED.wireName(), "timestamp", Instant.now().toString(), "workspace",
                options.workspace().toString(), "model", options.model() == null ? "" : options.model(),
                "permissionMode", options.permissionMode().name()));
    }

    /** 记录最新 token 用量，并在 stream-json 模式下按行推送关键运行事件。 */
    static void handleEvent(SessionEvent event, Options options, ObjectMapper mapper, PrintStream out,
        AtomicReference<RunUsageUpdated> latestUsage) {
        // 最后的汇总也需要用量，不能等判断完是否流式输出再记。
        if (event instanceof RunUsageUpdated usage) {
            latestUsage.set(usage);
        }
        if (options.outputFormat() != OutputFormat.STREAM_JSON) {
            return;
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("type", event.type().wireName());
        line.put("timestamp", Instant.now().toString());
        // 只输出已经确定的正文，半截预览和撤回的内容不写进结果流。
        if (event instanceof AssistantBlockEvent block && block.settled() && !block.isAborted()
            && block.kind() == AssistantBlockKind.TEXT) {
            line.put("blockId", block.blockId());
            line.put("text", block.text() == null ? "" : block.text());
            if (block.phase() != null) {
                line.put("phase", block.phase().wireName());
            }
        } else if (event instanceof ToolStarted started) {
            line.put("callId", started.callId());
            line.put("name", started.name());
            line.put("args", started.summary());
        } else if (event instanceof ToolCompleted completed) {
            line.put("callId", completed.callId());
            line.put("summary", completed.resultSummary());
            line.put("latencyMs", completed.latencyMs());
        } else if (event instanceof RunUsageUpdated usage) {
            line.put("inputTokens", usage.inputTokens());
            line.put("outputTokens", usage.outputTokens());
            line.put("totalTokens", usage.inputTokens() + usage.outputTokens());
        } else {
            return;
        }
        writeJsonLine(out, mapper, line);
    }

    /** 三种输出方式都按最终退出码判断成功与否。 */
    static void emitResult(Options options, AgentLoop.Result result, int exitCode, String failureCode,
        String errorMessage, JsonNode structuredOutput, RunUsageUpdated usage, long durationMs, ObjectMapper mapper,
        PrintStream out, PrintStream err) {
        boolean ok = exitCode == HeadlessCli.EXIT_OK;
        String finalText = result.finalText() == null ? "" : result.finalText();
        switch (options.outputFormat()) {
            case TEXT -> emitTextResult(ok, finalText, failureCode, errorMessage, out, err);
            case JSON -> {
                Map<String, Object> payload = buildResultPayload(options, result, ok, exitCode, failureCode,
                    errorMessage, structuredOutput, usage, durationMs);
                writeJsonLine(out, mapper, payload);
            }
            case STREAM_JSON -> {
                Map<String, Object> payload = buildResultPayload(options, result, ok, exitCode, failureCode,
                    errorMessage, structuredOutput, usage, durationMs);
                // 流里前面还有工具调用等事件，给最后这一行加上结束标记。
                payload.put("type", RUN_RESULT_EVENT);
                writeJsonLine(out, mapper, payload);
            }
        }
    }

    /** 没完成也可能有部分答案，正文和错误提示分开写。 */
    private static void emitTextResult(boolean ok, String finalText, String failureCode, String errorMessage,
        PrintStream out, PrintStream err) {
        if (ok) {
            out.println(finalText);
            return;
        }
        if (!finalText.isBlank()) out.println(finalText);
        err.println("执行未成功（" + failureCode + "）：" + errorMessage);
    }

    /** 执行中途抛错时拿不到正常结果，仍要按用户指定的格式交代原因。 */
    static void emitFailure(Options options, ObjectMapper mapper, PrintStream out, PrintStream err, String code,
        String message, long durationMs) {
        if (options.outputFormat() == OutputFormat.TEXT) {
            err.println("执行异常（" + code + "）：" + message);
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        // 逐行读取的脚本也要能识别最后一条，不能一直等成功事件。
        if (options.outputFormat() == OutputFormat.STREAM_JSON) {
            payload.put("type", RUN_RESULT_EVENT);
        }
        payload.put("ok", false);
        payload.put("exitCode", HeadlessCli.EXIT_ERROR);
        payload.put("failureCode", code);
        payload.put("error", message);
        payload.put("durationMs", durationMs);
        writeJsonLine(out, mapper, payload);
    }

    /** 一次性输出和逐行输出共用这组结果字段。 */
    private static Map<String, Object> buildResultPayload(Options options, AgentLoop.Result result, boolean ok,
        int exitCode, String failureCode, String errorMessage, JsonNode structuredOutput, RunUsageUpdated usage,
        long durationMs) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", ok);
        payload.put("exitCode", exitCode);
        payload.put("outcome", result.outcome().name());
        if (failureCode != null) {
            payload.put("failureCode", failureCode);
        }
        if (errorMessage != null && !errorMessage.isBlank() && !ok) {
            payload.put("error", errorMessage);
        }
        // 保留原文，另外提供校验通过的对象，调用方不用从文本里再提取一遍。
        payload.put("finalText", result.finalText() == null ? "" : result.finalText());
        if (structuredOutput != null) {
            payload.put("structuredOutput", structuredOutput);
        }
        payload.put("changedFiles", result.changedFiles());
        payload.put("checks", result.checks());
        payload.put("workspace", options.workspace().toString());
        payload.put("model", options.model() == null ? "" : options.model());
        payload.put("permissionMode", options.permissionMode().name());
        payload.put("durationMs", durationMs);
        // 模型没报用量就不写，免得被当成一次零消耗的请求。
        if (usage != null) {
            payload.put("usage", Map.of("inputTokens", usage.inputTokens(), "outputTokens", usage.outputTokens(),
                "totalTokens", usage.inputTokens() + usage.outputTokens()));
        }
        return payload;
    }

    /** 每深入一层都带着当前路径，校验嵌套的对象和数组。 */
    private static void validateNode(JsonNode value, JsonNode schema, String path) {
        if (schema == null || !schema.isObject()) return;
        validateNodeType(value, schema, path);
        validateObjectNode(value, schema, path);
        validateArrayItems(value, schema, path);
    }

    /** 这里只处理用一个字符串声明的基本类型。 */
    private static void validateNodeType(JsonNode value, JsonNode schema, String path) {
        JsonNode typeNode = schema.get("type");
        if (typeNode == null || !typeNode.isTextual()) return;
        String expected = typeNode.asText();
        boolean ok = switch (expected) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isTextual();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            case "boolean" -> value.isBoolean();
            case "null" -> value.isNull();
            // 没实现的类型不在这里判错，不能把这段检查当成完整的 Schema 校验。
            default -> true;
        };
        Checks.isTrue(ok,
            () -> new IllegalArgumentException(path + " 期望类型 " + expected + "，实际为 " + value.getNodeType()));
    }

    private static void validateObjectNode(JsonNode value, JsonNode schema, String path) {
        if (!value.isObject()) return;
        validateRequiredFields(value, schema.get("required"), path);
        validateObjectProperties(value, schema.get("properties"), path);
    }

    /** 这里只查键在不在，值为 null 是否允许留给类型检查。 */
    private static void validateRequiredFields(JsonNode value, JsonNode required, String path) {
        if (required == null || !required.isArray()) return;
        for (JsonNode req : required) {
            String key = req.asText("");
            Checks.isTrue(key.isEmpty() || value.has(key), () -> new IllegalArgumentException(path + " 缺少必填字段：" + key));
        }
    }

    /** 可选字段缺失不报错，实际出现时才继续往里查。 */
    private static void validateObjectProperties(JsonNode value, JsonNode props, String path) {
        if (props == null || !props.isObject()) return;
        for (String key : props.propertyNames()) {
            if (!value.has(key)) continue;
            validateNode(value.get(key), props.get(key), path + "." + key);
        }
    }

    /** 同一个元素约束逐项检查，报错路径保留出错项的下标。 */
    private static void validateArrayItems(JsonNode value, JsonNode schema, String path) {
        if (!value.isArray() || !schema.has("items")) return;
        JsonNode itemSchema = schema.get("items");
        for (int i = 0; i < value.size(); i++) {
            validateNode(value.get(i), itemSchema, path + "[" + i + "]");
        }
    }

    private static void writeJsonLine(PrintStream out, ObjectMapper mapper, Object value) {
        out.println(mapper.writeValueAsString(value));
        out.flush();
    }
}
