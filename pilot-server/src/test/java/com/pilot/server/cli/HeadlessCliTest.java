package com.pilot.server.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class HeadlessCliTest {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    Path workspace;

    @Test
    void matchesExecPromptAndHelpArguments() {
        assertTrue(HeadlessCli.matches(new String[] {"exec", "summarize"}));
        assertTrue(HeadlessCli.matches(new String[] {"-p", "hello"}));
        assertTrue(HeadlessCli.matches(new String[] {"--prompt=hello"}));
        assertTrue(HeadlessCli.matches(new String[] {"--help"}));
        assertFalse(HeadlessCli.matches(new String[] {}));
        assertFalse(HeadlessCli.matches(new String[] {"--server.port=8080"}));
    }

    @Test
    void helpAndInvalidArgsReturnExpectedExitCodes() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int helpCode = HeadlessCli.run(new String[] {"exec", "--help"}, InputStream.nullInputStream(),
            new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
            Map.of(), opts -> {
                throw new AssertionError("help should not construct ModelClient");
            });
        assertEquals(HeadlessCli.EXIT_OK, helpCode);
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Pilot Headless CLI"));

        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        int missingPrompt = HeadlessCli.run(new String[] {"exec", "--workspace=" + workspace},
            InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(err2, true, StandardCharsets.UTF_8), Map.of(), opts -> {
                throw new AssertionError("missing prompt should fail before ModelClient");
            });
        assertEquals(HeadlessCli.EXIT_INVALID_ARGS, missingPrompt);
        assertTrue(err2.toString(StandardCharsets.UTF_8).contains("缺少任务提示词"));
    }

    @Test
    void runsToolCallAndEmitsStructuredJsonWithSchemaValidation() throws Exception {
        Files.writeString(workspace.resolve("README.md"), "pilot-headless-demo\n");
        AtomicInteger turn = new AtomicInteger();
        ModelClient fakeClient = new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return chat(messages, tools, ignored -> {
                });
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> onDelta) {
                if (turn.getAndIncrement() == 0) {
                    return new ModelResponse("",
                        List.of(new ToolCall("tc-1", "read_file", Map.of("path", "README.md"))));
                }
                String json = "{\"title\":\"pilot-headless-demo\",\"ok\":true}";
                onDelta.accept(json);
                return new ModelResponse(json, List.of());
            }
        };

        String schema = "{\"type\":\"object\",\"required\":[\"title\",\"ok\"],"
            + "\"properties\":{\"title\":{\"type\":\"string\"},\"ok\":{\"type\":\"boolean\"}}}";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = HeadlessCli.run(
            new String[] {"exec", "--workspace=" + workspace, "--output-format=json", "--json-schema=" + schema,
                "--no-completion-checks", "--stdin"},
            new ByteArrayInputStream("读取 README 并返回 JSON".getBytes(StandardCharsets.UTF_8)),
            new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
            Map.of(), opts -> fakeClient);

        assertEquals(HeadlessCli.EXIT_OK, code, err.toString(StandardCharsets.UTF_8));
        JsonNode result = MAPPER.readTree(out.toString(StandardCharsets.UTF_8));
        assertTrue(result.get("ok").asBoolean());
        assertEquals(0, result.get("exitCode").asInt());
        assertEquals("pilot-headless-demo", result.get("structuredOutput").get("title").asText());
        assertTrue(result.get("structuredOutput").get("ok").asBoolean());
    }

    @Test
    void streamJsonEmitsNdjsonEventsAndRejectsInvalidSchema() throws Exception {
        ModelClient badJsonClient = (messages, tools) -> new ModelResponse("{\"only\":1}", List.of());
        String schema = "{\"type\":\"object\",\"required\":[\"only\",\"missing\"]}";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = HeadlessCli.run(
            new String[] {"-p", "test", "--workspace=" + workspace, "--output-format=stream-json",
                "--json-schema=" + schema, "--no-completion-checks"},
            InputStream.nullInputStream(), new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8), Map.of(), opts -> badJsonClient);

        assertEquals(HeadlessCli.EXIT_ERROR, code);
        List<String> lines = out.toString(StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank()).toList();
        assertTrue(lines.size() >= 2, out.toString(StandardCharsets.UTF_8));
        assertEquals("run.started", MAPPER.readTree(lines.getFirst()).get("type").asText());
        JsonNode last = MAPPER.readTree(lines.getLast());
        assertEquals("run.result", last.get("type").asText());
        assertFalse(last.get("ok").asBoolean());
        assertEquals("SCHEMA_INVALID", last.get("failureCode").asText());
        assertTrue(last.get("error").asText().contains("missing"));
    }

    @Test
    void maxStepsFailureMapsToBlockedExitCode3() {
        ModelClient loopingClient = new ModelClient() {
            private int count;

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                count++;
                return new ModelResponse("", List.of(new ToolCall("c-" + count, "list_dir", Map.of("path", "."))));
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = HeadlessCli.run(
            new String[] {"exec", "loop", "--workspace=" + workspace, "--max-steps=1", "--output-format=json",
                "--no-completion-checks"},
            InputStream.nullInputStream(), new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8), Map.of(), opts -> loopingClient);

        assertEquals(HeadlessCli.EXIT_BLOCKED, code, out.toString(StandardCharsets.UTF_8));
    }
}
