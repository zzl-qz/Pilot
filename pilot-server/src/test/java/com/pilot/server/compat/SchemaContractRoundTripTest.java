package com.pilot.server.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.ContextCompacted;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.EventType;
import com.pilot.core.event.ExecutionUpdated;
import com.pilot.core.event.HypothesisUpdated;
import com.pilot.core.event.ModelPhaseChanged;
import com.pilot.core.event.ModelRequestCompleted;
import com.pilot.core.event.PipelineUpdated;
import com.pilot.core.event.PlanUpdated;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.RunRetrying;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunSteered;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.message.Attachment;
import com.pilot.core.model.ContextComposition;
import com.pilot.core.model.ModelPricing;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestReport;
import com.pilot.server.store.EventCodec;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 端到端协议契约往返校验：使用真实 Jackson 序列化 {@link EventEnvelope} 与 {@link EventCodec}，
 * 对照单源生成的 {@code schema/events.schema.json} 验证全部 {@link EventType} 变体的字段完整性、
 * 必填/可选语义与 JSON 类型，防止正则代码生成与真实运行期序列化发生静默漂移。
 */
class SchemaContractRoundTripTest {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final EventCodec CODEC = new EventCodec(MAPPER);

    @Test
    void legacyHypothesisHasNoImplicitEvidenceSourceAndNewEventsRoundTrip() {
        String legacy = """
            {"hypothesisId":"H1","title":"请求重试","status":"OPEN","falsificationCriteria":"无重试",
             "evidence":"原始观察","round":1}
            """;
        assertEquals(new HypothesisUpdated("H1", "请求重试", "OPEN", "无重试", "原始观察", 1),
            CODEC.decode("hypothesis.updated", legacy));
        var verified = new HypothesisUpdated("H1", "请求重试", "REFUTED", "无重试", "requests=1 retries=0", 2, "probe-1", 3,
            "读取请求日志，未发生重试");
        assertEquals(verified, CODEC.decode("hypothesis.updated", CODEC.encode(verified)));
    }

    @Test
    void allEventTypesMatchGeneratedSchemaAndRoundTripThroughEventCodec() throws Exception {
        JsonNode schema = MAPPER.readTree(Files.readString(locateEventsSchema(), StandardCharsets.UTF_8));
        Set<String> enumTypes = readStringSet(schema.path("properties").path("type").path("enum"));
        Map<String, JsonNode> oneOfByType = indexOneOfByType(schema.path("oneOf"));

        Set<String> javaWireTypes = new LinkedHashSet<>();
        for (EventType type : EventType.values()) {
            javaWireTypes.add(type.wireName());
        }
        assertEquals(javaWireTypes, enumTypes, "events.schema.json properties.type.enum 必须与 EventType.values() 完全一致");
        assertEquals(javaWireTypes, oneOfByType.keySet(), "events.schema.json oneOf 必须覆盖全部 EventType");

        List<SessionEvent> samples = sampleEventsCoveringAllTypes();
        Set<EventType> covered = new LinkedHashSet<>();
        long seq = 1L;
        List<String> allFailures = new ArrayList<>();
        for (SessionEvent sample : samples) {
            covered.add(sample.type());
            String wireName = sample.type().wireName();

            // 1) 验证 EventCodec 落库与回放往返不丢字段、不抛异常
            String encodedPayload = CODEC.encode(sample);
            SessionEvent decoded = CODEC.decode(wireName, encodedPayload);
            assertNotNull(decoded, "EventCodec 缺少对事件类型的解码支持：" + wireName);
            assertEquals(sample.type(), decoded.type());

            // 2) 验证真实 EventEnvelope JSON 满足 schema/events.schema.json（含 $defs 递归类型、required 与未知字段校验）
            EventEnvelope envelope =
                EventEnvelope.of(seq++, Instant.parse("2026-12-10T10:00:00Z"), "ses_contract", "run_contract", sample);
            JsonNode envelopeJson = MAPPER.readTree(MAPPER.writeValueAsString(envelope));
            List<String> errors = new ArrayList<>();
            validateEnvelope(envelopeJson, schema, oneOfByType.get(wireName), errors);
            if (!errors.isEmpty()) {
                allFailures
                    .add("[" + wireName + " / " + sample.getClass().getSimpleName() + "] " + String.join("; ", errors));
            }
        }
        assertEquals(Set.of(EventType.values()), covered, "测试样本必须覆盖全部 EventType");
        if (!allFailures.isEmpty()) {
            fail("发现真实 Jackson 序列化与 schema/events.schema.json 的契约漂移：\n" + String.join("\n", allFailures));
        }
    }

    private static List<SessionEvent> sampleEventsCoveringAllTypes() {
        ModelUsage usage = new ModelUsage(1200, 300, 50, 400, 100, true, true, true);
        ContextComposition composition =
            new ContextComposition(1200, false, 0, List.of(new ContextComposition.Part("system", "系统提示", 800)));
        ModelPricing.Cost cost = new ModelPricing.Cost("USD", new BigDecimal("0.012"), new BigDecimal("0.008"),
            new BigDecimal("0.001"), new BigDecimal("0.001"), new BigDecimal("0.002"), "catalog", "estimated");
        RequestReport report = new RequestReport("req_1", "main", "gpt-5", "openai", 1700000000000L, 420L, 120L, "ok",
            usage, composition, cost, new RequestReport.Prefix("append_only", "fp123", 4, ""), "high", "PLANNING");
        AssistantBlockToolCall toolCall =
            new AssistantBlockToolCall("call_1", "read_file", "{\"path\":\"a.java\"}", "ok", "body", "12ms", null);

        return List.of(new RunStarted("检查代码", List.of(new Attachment("a.png", "image/png", "/tmp/a.png")), List.of(0)),
            new RunUsageUpdated(2, 1200, 300, 400, 900, 120000, true), new ModelRequestCompleted(report),
            new ExecutionUpdated("GOAL", "VERIFYING", 2, "需要验证", "缺少单测"),
            AssistantBlockEvent.settledText("blk_1", 0, 1, "最终答复", AssistantBlockPhase.FINAL),
            AssistantBlockEvent.settledTool("blk_2", 1, 1, toolCall),
            AssistantBlockEvent.aborted("blk_3", 2, AssistantBlockKind.TEXT, 2),
            AssistantBlockPreview.textDelta("blk_4", 0, 1, "半句", AssistantBlockPhase.COMMENTARY),
            AssistantBlockPreview.resetBlock("blk_4", 0, AssistantBlockKind.TEXT, 2),
            new ContextCompacted(6, 20000, 4000, "摘要"),
            new PlanUpdated(List.of(new PlanUpdated.PlanItemPayload("步骤一", "completed", "done")), "更新计划"),
            new RunSteered("补充要求"), new RunContinued(1, 3, "自动续跑"), new RunRetrying(1, 3000L, "429", 3000L, 27000L, 5),
            new SubagentStarted("sub_1", "调研"), new SubagentFinished("sub_1", "完成", true),
            new ToolStarted("call_1", "read_file", "a.java"), new ToolStarted("call_2", "read_file", "b.java", "sub_1"),
            new ApprovalRequired("call_3", "run_command", "rm -rf build"),
            new ApprovalRequired("call_4", "run_command", "mvn test", Map.of("command", "mvn test")),
            new ApprovalResolved("call_3", ApprovalDecision.APPROVED),
            new ApprovalResolved("call_4", ApprovalDecision.DENIED, "用户拒绝"), new ToolCompleted("call_1", "ok", 18L),
            new PipelineUpdated("pipe_1", "release", "RUNNING", 1, 2, "构建", "command", "RUNNING", 1, 120L, "构建中", ""),
            new ModelPhaseChanged("PLANNING", "EXECUTION", "gpt-5-mini", "计划已定"),
            new HypothesisUpdated("H1", "缓存未命中导致超时", "SUPPORTED", "关闭缓存后耗时无变化", "已复现", 1),
            new RunFailed(RunFailureCode.MODEL_ERROR, "网络断开", true), new RunCancelled("用户取消"),
            new RunCompleted("全部完成", List.of("A.java"), List.of("mvn test"), 2, 2, List.of()),
            new RunEnded(RunOutcome.PARTIAL, "TASK_INCOMPLETE", "部分交付", List.of("A.java"), List.of(), 1, 2,
                List.of("补测"), List.of(), List.of("继续执行"), true));
    }

    private static void validateEnvelope(JsonNode envelope, JsonNode rootSchema, JsonNode branch, List<String> errors) {
        validateObject(envelope, rootSchema, rootSchema, "$", errors);
        assertNotNull(branch, "缺少 oneOf 分支");
        JsonNode payloadSchema = branch.path("properties").path("payload");
        validateNode(envelope.path("payload"), payloadSchema, rootSchema, "$.payload", errors);
    }

    private static void validateNode(JsonNode value, JsonNode schema, JsonNode root, String path, List<String> errors) {
        if (schema.has("anyOf")) {
            for (JsonNode option : schema.path("anyOf")) {
                List<String> trial = new ArrayList<>();
                validateNode(value, option, root, path, trial);
                if (trial.isEmpty()) {
                    return;
                }
            }
            errors.add(path + ": 值 " + value + " 不满足 anyOf 约束 " + schema.path("anyOf"));
            return;
        }
        if (schema.has("$ref")) {
            JsonNode resolved = resolveRef(schema.path("$ref").asString(""), root);
            if (resolved == null) {
                errors.add(path + ": 无法解析 $ref=" + schema.path("$ref").asString(""));
                return;
            }
            validateNode(value, resolved, root, path, errors);
            return;
        }
        if (value == null || value.isNull()) {
            // 字段值为 null 时检查 schema 是否显式允许 null（如 type 数组含 "null" 或无严格标量限制）
            JsonNode typeNode = schema.get("type");
            if (typeNode != null && !allowsNull(typeNode)) {
                errors.add(path + ": 值为 null，但 schema 未允许 null（type=" + typeNode + "）");
            }
            return;
        }
        if (schema.has("enum")) {
            Set<String> allowed = readStringSet(schema.path("enum"));
            if (!value.isString() || !allowed.contains(value.asString(""))) {
                errors.add(path + ": 值 " + value + " 不在枚举 " + allowed + " 中");
            }
        }
        JsonNode typeNode = schema.get("type");
        if (typeNode == null) {
            return;
        }
        if (!matchesType(value, typeNode)) {
            errors.add(path + ": 类型不匹配，期望 " + typeNode + "，实际为 " + value.getNodeType() + " (" + value + ")");
            return;
        }
        if (value.isObject()) {
            validateObject(value, schema, root, path, errors);
        } else if (value.isArray() && schema.has("items")) {
            for (int i = 0; i < value.size(); i++) {
                validateNode(value.get(i), schema.path("items"), root, path + "[" + i + "]", errors);
            }
        }
    }

    private static void validateObject(JsonNode obj, JsonNode schema, JsonNode root, String path, List<String> errors) {
        for (JsonNode req : schema.path("required")) {
            String key = req.asString("");
            if (!obj.has(key)) {
                errors.add(path + ": 缺少 schema 要求的必填字段 '" + key + "'");
            }
        }
        JsonNode props = schema.path("properties");
        if (props.isObject()) {
            for (var entry : obj.properties()) {
                String key = entry.getKey();
                if (props.has(key)) {
                    validateNode(entry.getValue(), props.get(key), root, path + "." + key, errors);
                } else if (!"$".equals(path)) {
                    errors.add(path + ": 序列化出了 schema 未声明的字段 '" + key + "'");
                }
            }
        }
    }

    private static JsonNode resolveRef(String ref, JsonNode root) {
        if (!ref.startsWith("#/$defs/")) {
            return null;
        }
        String name = ref.substring("#/$defs/".length());
        JsonNode def = root.path("$defs").get(name);
        return def == null || def.isMissingNode() ? null : def;
    }

    private static boolean allowsNull(JsonNode typeNode) {
        if (typeNode.isString()) {
            return "null".equals(typeNode.asString(""));
        }
        if (typeNode.isArray()) {
            for (JsonNode item : typeNode) {
                if ("null".equals(item.asString(""))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesType(JsonNode value, JsonNode typeNode) {
        if (typeNode.isString()) {
            return matchesSingleType(value, typeNode.asString(""));
        }
        if (typeNode.isArray()) {
            for (JsonNode item : typeNode) {
                if (matchesSingleType(value, item.asString(""))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesSingleType(JsonNode value, String expected) {
        return switch (expected) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isString();
            case "boolean" -> value.isBoolean();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            case "null" -> value.isNull();
            default -> true;
        };
    }

    private static Set<String> readStringSet(JsonNode array) {
        Set<String> out = new LinkedHashSet<>();
        for (JsonNode item : array) {
            out.add(item.asString(""));
        }
        return out;
    }

    private static Map<String, JsonNode> indexOneOfByType(JsonNode oneOf) {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        for (JsonNode branch : oneOf) {
            String wireName = branch.path("properties").path("type").path("const").asString("");
            assertFalse(wireName.isBlank(), "oneOf 分支缺少 type.const");
            map.put(wireName, branch);
        }
        return map;
    }

    private static Path locateEventsSchema() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        for (Path dir = cwd; dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve("schema").resolve("events.schema.json");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到 schema/events.schema.json（起始目录：" + cwd + "）");
    }
}
