package com.pilot.kit.provider.gemini;

import com.pilot.kit.provider.model.WireMessage;
import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireTool;
import com.pilot.kit.provider.model.WireToolCall;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeminiGenerateContentAdapterTest {

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final GeminiGenerateContentAdapter adapter = new GeminiGenerateContentAdapter(
            mapper, URI.create("https://generativelanguage.googleapis.com/v1beta"), "k");

    @Test
    void keepsSystemInstructionImmutableAndMergesConsecutiveUserTurns() {
        List<WireTool> tools = List.of(new WireTool("read_file", "读取文件",
                Map.of("type", "object", "properties", Map.of("path", Map.of("type", "string")))));
        WireRequest turn1 = new WireRequest("gemini-2.5-pro",
                List.of(new WireMessage("system", "主系统指令", List.of(), null, "", List.of()),
                        new WireMessage("user", "请检查配置", List.of(), null, "", List.of()),
                        new WireMessage("user",
                                "<system-reminder>\n[Runtime ephemeral context]\n阶段提示 A\n</system-reminder>",
                                List.of(), null, "", List.of())),
                tools, Duration.ofSeconds(10), Duration.ofSeconds(10), Map.of("maxOutputTokens", 4096));

        WireRequest turn2 = new WireRequest("gemini-2.5-pro",
                List.of(new WireMessage("system", "主系统指令", List.of(), null, "", List.of()),
                        new WireMessage("user", "请检查配置", List.of(), null, "", List.of()),
                        new WireMessage("assistant", "",
                                List.of(new WireToolCall("c1", "read_file", Map.of("path", "app.yml"), "")),
                                null, "", List.of()),
                        new WireMessage("tool", "port: 8080", List.of(), "c1", "", List.of()),
                        new WireMessage("system", "遗留中间 system 不得污染顶层", List.of(), null, "", List.of()),
                        new WireMessage("user",
                                "<system-reminder>\n[Runtime ephemeral context]\n阶段提示 B\n</system-reminder>",
                                List.of(), null, "", List.of())),
                tools, Duration.ofSeconds(10), Duration.ofSeconds(10), Map.of("maxOutputTokens", 4096));

        JsonNode body1 = mapper.readTree(adapter.encodeRequestJson(turn1));
        JsonNode body2 = mapper.readTree(adapter.encodeRequestJson(turn2));

        assertEquals("主系统指令", body1.path("systemInstruction").path("parts").get(0).path("text").asString());
        assertArrayEquals(body1.path("systemInstruction").toString().getBytes(StandardCharsets.UTF_8),
                body2.path("systemInstruction").toString().getBytes(StandardCharsets.UTF_8),
                "运行中途任何临时上下文或遗留 system 均不得改写顶层 systemInstruction");

        assertAlternates(body1.path("contents"));
        assertAlternates(body2.path("contents"));
        assertArrayEquals(
                body1.path("contents").get(0).path("parts").get(0).toString().getBytes(StandardCharsets.UTF_8),
                body2.path("contents").get(0).path("parts").get(0).toString().getBytes(StandardCharsets.UTF_8));
        JsonNode lastTurn2 = body2.path("contents").get(body2.path("contents").size() - 1);
        assertEquals("user", lastTurn2.path("role").asString());
        assertTrue(lastTurn2.path("parts").get(0).has("functionResponse"));
        assertEquals(3, lastTurn2.path("parts").size());
    }

    @Test
    void serializesDeterministicallyRegardlessOfMapInsertionOrderAndSupportsToolsDisabled() {
        Map<String, Object> schemaA = new LinkedHashMap<>();
        schemaA.put("type", "object");
        Map<String, Object> propsA = new LinkedHashMap<>();
        propsA.put("zeta", Map.of("type", "string"));
        propsA.put("alpha", Map.of("type", "integer"));
        schemaA.put("properties", propsA);

        Map<String, Object> schemaB = new HashMap<>();
        Map<String, Object> propsB = new LinkedHashMap<>();
        propsB.put("alpha", Map.of("type", "integer"));
        propsB.put("zeta", Map.of("type", "string"));
        schemaB.put("properties", propsB);
        schemaB.put("type", "object");

        WireRequest reqA = new WireRequest("gemini-2.5-pro",
                List.of(new WireMessage("system", "sys", List.of(), null, "", List.of()),
                        new WireMessage("user", "hi", List.of(), null, "", List.of())),
                List.of(new WireTool("tool_a", "desc", schemaA)), Duration.ofSeconds(10),
                Duration.ofSeconds(10), Map.of("maxOutputTokens", 1024, "toolsDisabled", true));
        WireRequest reqB = new WireRequest("gemini-2.5-pro",
                List.of(new WireMessage("system", "sys", List.of(), null, "", List.of()),
                        new WireMessage("user", "hi", List.of(), null, "", List.of())),
                List.of(new WireTool("tool_a", "desc", schemaB)), Duration.ofSeconds(10),
                Duration.ofSeconds(10), Map.of("toolsDisabled", true, "maxOutputTokens", 1024));

        String jsonA = adapter.encodeRequestJson(reqA);
        String jsonB = adapter.encodeRequestJson(reqB);
        assertArrayEquals(jsonA.getBytes(StandardCharsets.UTF_8), jsonB.getBytes(StandardCharsets.UTF_8),
                "不同键插入顺序必须产出逐字节一致的 JSON");
        JsonNode parsed = mapper.readTree(jsonA);
        assertEquals("NONE", parsed.path("toolConfig").path("functionCallingConfig").path("mode").asString());
        assertEquals(1, parsed.path("tools").size(), "toolsDisabled=true 时必须保留 tools 定义维持前缀缓存");
    }

    @Test
    void mapsGemini3ThinkingLevelAndGemini25ThinkingBudgetWithoutMixingBoth() {
        WireRequest g3High = new WireRequest("gemini-3-pro",
                List.of(new WireMessage("user", "plan", List.of(), null, "", List.of())), List.of(),
                Duration.ofSeconds(10), Duration.ofSeconds(10), Map.of("reasoningEffort", "xhigh"));
        JsonNode g3Body = mapper.readTree(adapter.encodeRequestJson(g3High));
        JsonNode g3Thinking = g3Body.path("generationConfig").path("thinkingConfig");
        assertTrue(g3Thinking.path("includeThoughts").asBoolean());
        assertEquals("HIGH", g3Thinking.path("thinkingLevel").asString());
        assertTrue(g3Thinking.path("thinkingBudget").isMissingNode(), "Gemini 3 传 thinkingLevel 时不得混传 thinkingBudget");

        WireRequest g25Medium = new WireRequest("gemini-2.5-pro",
                List.of(new WireMessage("user", "plan", List.of(), null, "", List.of())), List.of(),
                Duration.ofSeconds(10), Duration.ofSeconds(10), Map.of("reasoningEffort", "medium"));
        JsonNode g25Thinking =
                mapper.readTree(adapter.encodeRequestJson(g25Medium)).path("generationConfig").path("thinkingConfig");
        assertTrue(g25Thinking.path("includeThoughts").asBoolean());
        assertEquals(8192, g25Thinking.path("thinkingBudget").asInt());
        assertTrue(g25Thinking.path("thinkingLevel").isMissingNode());
    }

    @Test
    void sanitizesComplexJsonSchemaRefCombinatorsConstPatternPropertiesAndFormats() {
        Map<String, Object> complex = new LinkedHashMap<>();
        complex.put("$defs",
                Map.of("Filter",
                        Map.of("type", "object", "properties",
                                Map.of("url", Map.of("type", "string", "format", "uri"), "at",
                                        Map.of("type", "string", "format", "date-time")),
                                "additionalProperties", false),
                        "Loop", Map.of("$ref", "#/$defs/Loop")));
        complex.put("allOf",
                List.of(
                        Map.of("type", "object", "properties", Map.of("filter", Map.of("$ref", "#/$defs/Filter")), "required",
                                List.of("filter")),
                        Map.of("properties",
                                Map.of("mode", Map.of("oneOf", List.of(Map.of("const", "fast"), Map.of("const", "deep"))),
                                        "optionalTag", Map.of("anyOf", List.of(Map.of("type", "string"), Map.of("type", "null"))),
                                        "version", Map.of("const", "v1"), "labels",
                                        Map.of("patternProperties", Map.of("^[a-z]+$", Map.of("type", "string"))), "cyclic",
                                        Map.of("$ref", "#/$defs/Loop")))));

        WireRequest req = new WireRequest("gemini-3-pro",
                List.of(new WireMessage("user", "hi", List.of(), null, "", List.of())),
                List.of(new WireTool("mcp_search", "search", complex)), Duration.ofSeconds(10),
                Duration.ofSeconds(10), Map.of());
        JsonNode params = mapper.readTree(adapter.encodeRequestJson(req)).path("tools").get(0)
                .path("functionDeclarations").get(0).path("parameters");

        assertEquals("object", params.path("type").asString());
        assertTrue(params.path("$defs").isMissingNode());
        assertTrue(params.path("allOf").isMissingNode());
        JsonNode props = params.path("properties");
        assertTrue(props.path("filter").path("properties").path("url").path("format").isMissingNode(),
                "非标准 format=uri 必须剔除");
        assertEquals("date-time", props.path("filter").path("properties").path("at").path("format").asString());
        assertEquals("string", props.path("mode").path("type").asString());
        assertEquals(2, props.path("mode").path("enum").size());
        assertTrue(props.path("optionalTag").path("nullable").asBoolean());
        assertEquals("string", props.path("optionalTag").path("type").asString());
        assertEquals("v1", props.path("version").path("enum").get(0).asString());
        assertTrue(props.path("labels").path("patternProperties").isMissingNode());
        assertEquals("object", props.path("labels").path("type").asString());
        assertEquals("object", props.path("cyclic").path("type").asString(), "循环 $ref 必须安全降级");
    }

    private static void assertAlternates(JsonNode contents) {
        assertTrue(contents.isArray() && !contents.isEmpty());
        String prev = "";
        for (JsonNode item : contents) {
            String role = item.path("role").asString();
            assertTrue("user".equals(role) || "model".equals(role), "非法角色：" + role);
            assertTrue(!role.equals(prev), "Gemini contents 出现连续同角色：" + contents);
            prev = role;
        }
    }
}
