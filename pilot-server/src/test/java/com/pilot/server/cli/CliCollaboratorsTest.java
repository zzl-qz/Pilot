package com.pilot.server.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.model.AnthropicMessagesModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.OpenAiCompatibleModelClient;
import com.pilot.core.model.OpenAiResponsesModelClient;
import com.pilot.core.model.WireModelClient;
import com.pilot.core.permission.PermissionMode;
import com.pilot.server.cli.CliReplTerminal.TerminalIo;
import com.pilot.server.cli.HeadlessCli.Options;
import com.pilot.server.cli.HeadlessCli.OutputFormat;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class CliCollaboratorsTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    Path workspace;

    @Test
    void optionParserHandlesSpaceEqFlagsStdinDashAndBoundsValidation() throws Exception {
        Options parsed = CliOptionParser.parseHeadlessOptions(
            new String[] {"exec", "-C", workspace.toString(), "--permission-mode=auto-edit", "--max-steps", "12",
                "--timeout-seconds=45", "--output-format=ndjson", "--model=m-demo", "--endpoint=https://api.example/v1",
                "--api-key=sk-test", "--protocol=openai", "-"},
            new ByteArrayInputStream("  来自标准输入的提示  ".getBytes(StandardCharsets.UTF_8)), Map.of());

        assertEquals("来自标准输入的提示", parsed.prompt());
        assertEquals(workspace.toAbsolutePath().normalize(), parsed.workspace());
        assertEquals(PermissionMode.AUTO_EDIT, parsed.permissionMode());
        assertEquals(12, parsed.maxSteps());
        assertEquals(45, parsed.timeoutSeconds());
        assertEquals(OutputFormat.STREAM_JSON, parsed.outputFormat());
        assertEquals("m-demo", parsed.model());
        assertEquals("https://api.example/v1", parsed.endpoint());
        assertEquals("sk-test", parsed.apiKey());
        assertEquals("openai", parsed.protocol());

        // 短选项不支持等号形式，越界步数与非法模式均应拒绝
        assertThrows(IllegalArgumentException.class, () -> CliOptionParser.parseHeadlessOptions(
            new String[] {"exec", "-p=bad"}, InputStream.nullInputStream(), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> CliOptionParser.parseHeadlessOptions(
            new String[] {"exec", "--max-steps=0", "hi"}, InputStream.nullInputStream(), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> CliOptionParser.parseHeadlessOptions(
            new String[] {"exec", "--timeout-seconds=9999", "hi"}, InputStream.nullInputStream(), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> CliOptionParser.parseHeadlessOptions(
            new String[] {"exec", "--permission-mode=unknown", "hi"}, InputStream.nullInputStream(), Map.of()));
    }

    @Test
    void defaultModelClientSelectsProtocolAndRejectsMissingConfig() {
        ModelClient gemini = CliOptionParser.defaultModelClient(optionsWith("gemini-2.5",
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5:generateContent", "auto"));
        assertInstanceOf(WireModelClient.class, gemini);

        ModelClient anthropic =
            CliOptionParser.defaultModelClient(optionsWith("claude", "https://api.anthropic.com/v1/messages", "auto"));
        assertInstanceOf(AnthropicMessagesModelClient.class, anthropic);

        ModelClient responses =
            CliOptionParser.defaultModelClient(optionsWith("gpt-5", "https://api.openai.com/v1/responses", "auto"));
        assertInstanceOf(OpenAiResponsesModelClient.class, responses);

        ModelClient chat = CliOptionParser
            .defaultModelClient(optionsWith("gpt-4o", "https://api.openai.com/v1/chat/completions", "auto"));
        assertInstanceOf(OpenAiCompatibleModelClient.class, chat);

        assertThrows(IllegalArgumentException.class,
            () -> CliOptionParser.defaultModelClient(optionsWith("m", "", "auto")));
        assertThrows(IllegalArgumentException.class,
            () -> CliOptionParser.defaultModelClient(optionsWith("", "https://api.example/v1", "auto")));
        assertThrows(IllegalArgumentException.class,
            () -> CliOptionParser.defaultModelClient(optionsWith("m", "https://api.example/v1", "bogus")));
    }

    @Test
    void outputFormatterLoadsAtFileSchemaAndValidatesFencedJsonAndArrays() throws Exception {
        Path schemaFile = workspace.resolve("schema.json");
        Files.writeString(schemaFile, """
            {
              "type": "object",
              "required": ["items"],
              "properties": {
                "items": { "type": "array", "items": { "type": "integer" } }
              }
            }
            """, StandardCharsets.UTF_8);

        JsonNode schema = HeadlessOutputFormatter.loadSchema("@" + schemaFile, MAPPER);
        JsonNode valid = HeadlessOutputFormatter.extractAndValidateJson("说明\n```json\n{\"items\":[1,2,3]}\n```",
            schema, MAPPER);
        assertEquals(3, valid.get("items").size());

        IllegalArgumentException typeErr = assertThrows(IllegalArgumentException.class,
            () -> HeadlessOutputFormatter.extractAndValidateJson("{\"items\":[1,\"bad\"]}", schema, MAPPER));
        assertTrue(typeErr.getMessage().contains("$.items[1]"), typeErr.getMessage());
    }

    @Test
    void terminalIoAndStoreGuardsEnforceChineseChecks() {
        PrintStream sink = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        TerminalIo styled = new TerminalIo(null, sink, sink, true);
        assertTrue(styled.isAnsi());
        assertEquals(CliReplTerminal.ANSI_GREEN + "ok" + CliReplTerminal.ANSI_RESET,
            styled.style(CliReplTerminal.ANSI_GREEN, "ok"));

        TerminalIo plain = new TerminalIo(null, sink, sink, false);
        assertFalse(plain.isAnsi());
        assertEquals("ok", plain.style(CliReplTerminal.ANSI_GREEN, "ok"));

        assertThrows(IllegalArgumentException.class, () -> new TerminalIo(null, null, sink, false));
        assertThrows(IllegalArgumentException.class, () -> new InteractiveCliApprovalBroker(null, null));
        assertThrows(IllegalArgumentException.class, () -> new CliSessionStore(null));
        assertThrows(IllegalArgumentException.class, () -> CliSessionStore.forWorkspace(null));
        CliSessionStore store = CliSessionStore.forWorkspace(workspace);
        assertThrows(IllegalArgumentException.class, () -> store.save(null));
    }

    private Options optionsWith(String model, String endpoint, String protocol) {
        return new Options("hi", workspace, model, endpoint, "sk-test", protocol, PermissionMode.READ_ONLY, 10, 30,
            OutputFormat.TEXT, null, false, false);
    }
}
