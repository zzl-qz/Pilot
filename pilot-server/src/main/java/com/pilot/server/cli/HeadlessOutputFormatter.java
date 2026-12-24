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
        validateNode(parsed, schema, "$");
        return parsed;
    }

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
        if (event instanceof RunUsageUpdated usage) {
            latestUsage.set(usage);
        }
        if (options.outputFormat() != OutputFormat.STREAM_JSON) {
            return;
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("type", event.type().wireName());
        line.put("timestamp", Instant.now().toString());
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
                payload.put("type", RUN_RESULT_EVENT);
                writeJsonLine(out, mapper, payload);
            }
        }
    }

    private static void emitTextResult(boolean ok, String finalText, String failureCode, String errorMessage,
        PrintStream out, PrintStream err) {
        if (ok) {
            out.println(finalText);
            return;
        }
        if (!finalText.isBlank()) out.println(finalText);
        err.println("执行未成功（" + failureCode + "）：" + errorMessage);
    }

    static void emitFailure(Options options, ObjectMapper mapper, PrintStream out, PrintStream err, String code,
        String message, long durationMs) {
        if (options.outputFormat() == OutputFormat.TEXT) {
            err.println("执行异常（" + code + "）：" + message);
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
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
        if (usage != null) {
            payload.put("usage", Map.of("inputTokens", usage.inputTokens(), "outputTokens", usage.outputTokens(),
                "totalTokens", usage.inputTokens() + usage.outputTokens()));
        }
        return payload;
    }

    private static void validateNode(JsonNode value, JsonNode schema, String path) {
        if (schema == null || !schema.isObject()) return;
        validateNodeType(value, schema, path);
        validateObjectNode(value, schema, path);
        validateArrayItems(value, schema, path);
    }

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

    private static void validateRequiredFields(JsonNode value, JsonNode required, String path) {
        if (required == null || !required.isArray()) return;
        for (JsonNode req : required) {
            String key = req.asText("");
            Checks.isTrue(key.isEmpty() || value.has(key), () -> new IllegalArgumentException(path + " 缺少必填字段：" + key));
        }
    }

    private static void validateObjectProperties(JsonNode value, JsonNode props, String path) {
        if (props == null || !props.isObject()) return;
        for (String key : props.propertyNames()) {
            if (!value.has(key)) continue;
            validateNode(value.get(key), props.get(key), path + "." + key);
        }
    }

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
