package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;

import tools.jackson.databind.ObjectMapper;

class TextToolCallProtocolTest {
    private static final List<ToolDefinition> TOOLS =
        List.of(new ToolDefinition("read_file", "读取文件", Map.of("type", "object")),
            new ToolDefinition("list_dir", "列出目录", Map.of("type", "object")));

    @Test
    void declinesPartialBatchesDuplicateKeysAndFilteredCompletions() {
        String valid = "<tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":\"a\"}}</tool_call>";
        for (var reason : List.of(ModelResponse.FinishReason.ERROR, ModelResponse.FinishReason.UNKNOWN,
            ModelResponse.FinishReason.CONTENT_FILTER, ModelResponse.FinishReason.LENGTH)) {
            var raw = new ModelResponse(valid, List.of(), ModelUsage.unknown(), reason);
            assertTrue(TextToolCallProtocol.parseResponse(raw, TOOLS).toolCalls().isEmpty());
        }
        for (String broken : List.of("<tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":",
            "<tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":}}</tool_call>",
            "<tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":\"a\",\"path\":\"b\"}}</tool_call>")) {
            var raw = new ModelResponse(valid + "\n" + broken, List.of());
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL,
                assertThrows(ModelClientException.class, () -> TextToolCallProtocol.parseResponse(raw, TOOLS)).kind());
        }
    }

    @Test
    void toolJsonRepairCannotExecuteTheFirstObjectInsideBrokenOrConcatenatedArguments() {
        var json = new ObjectMapper();
        for (String raw : List.of("[{\"path\":\"a\"}", "{\"path\":\"a\"}{\"path\":\"b\"}", "{\"path\":\"a\"}{\"path\":",
            "{\"path\":\"a\",\"path\":\"b\"}")) {
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL,
                assertThrows(ModelClientException.class, () -> ModelHttp.parseToolArgs(json, raw), raw).kind());
        }
    }

    @Test
    void parsesSingleAndMultipleToolCallsAndStripsTags() {
        ModelResponse raw = new ModelResponse(
            "我先查看文件并列出目录：\n<tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":\"README.md\"}}</tool_call>\n"
                + "<TOOL_CALL>{\"name\":\"list_dir\",\"args\":{\"path\":\"src\",}}</TOOL_CALL>\n请稍等。",
            List.of());

        ModelResponse parsed = TextToolCallProtocol.parseResponse(raw, TOOLS);

        assertEquals(ModelResponse.FinishReason.TOOL_CALLS, parsed.finishReason());
        assertEquals(2, parsed.toolCalls().size());
        assertTrue(parsed.toolCalls().get(0).callId().startsWith("text_call_"));
        assertEquals("read_file", parsed.toolCalls().get(0).name());
        assertEquals("README.md", parsed.toolCalls().get(0).args().get("path"));
        assertTrue(parsed.toolCalls().get(1).callId().startsWith("text_call_"));
        assertFalse(parsed.toolCalls().get(0).callId().equals(parsed.toolCalls().get(1).callId()),
            "同轮及跨轮生成的 text_call ID 不得冲突");
        assertEquals("list_dir", parsed.toolCalls().get(1).name());
        assertEquals("src", parsed.toolCalls().get(1).args().get("path"));
        assertFalse(parsed.content().contains("<tool_call>"));
        assertTrue(parsed.content().contains("我先查看文件并列出目录"));
        assertTrue(parsed.content().contains("请稍等。"));
    }

    @Test
    void ignoresToolCallsInsideMarkdownFencesAndUnknownTools() {
        String content =
            """
                示例用法如下，请勿直接执行：
                行内示例：`<tool_call>{"name":"read_file","arguments":{"path":"inline.txt"}}</tool_call>` 和 ``<tool_call>{"name":"list_dir","arguments":{"path":"inline2"}}</tool_call>``。
                ```xml
                <tool_call>{"name":"read_file","arguments":{"path":"fake.txt"}}</tool_call>
                ```
                ~~~json
                <tool_call>{"name":"list_dir","arguments":{"path":"fake"}}</tool_call>
                ~~~
                """;
        assertFalse(TextToolCallProtocol.containsToolCallTag(content));
        ModelResponse fencedOnly = TextToolCallProtocol.parseResponse(new ModelResponse(content, List.of()), TOOLS);
        assertEquals(0, fencedOnly.toolCalls().size());
        assertEquals(ModelResponse.FinishReason.STOP, fencedOnly.finishReason());

        ModelResponse unknownOnly = TextToolCallProtocol.parseResponse(
            new ModelResponse("<tool_call>{\"name\":\"unknown_tool\",\"arguments\":{}}</tool_call>", List.of()), TOOLS);
        assertEquals(0, unknownOnly.toolCalls().size());
        assertEquals(ModelResponse.FinishReason.STOP, unknownOnly.finishReason());
    }

    @Test
    void adaptsAssistantToolCallsAndToolMessagesToTextProtocol() {
        List<Message> history = List.of(Message.system("系统提示"), Message.user("检查 README"),
            Message.assistant("读取中", List.of(new ToolCall("c1", "read_file", Map.of("path", "README.md")))),
            Message.tool("c1", "Pilot README body"));

        List<Message> adapted = TextToolCallProtocol.adaptRequest(history, TOOLS);

        assertEquals(5, adapted.size());
        assertEquals("assistant", adapted.get(2).role());
        assertTrue(adapted.get(2).toolCalls().isEmpty());
        assertTrue(adapted.get(2).content().contains("<tool_call>"));
        assertTrue(adapted.get(2).content().contains("read_file"));
        assertEquals("user", adapted.get(3).role());
        assertTrue(adapted.get(3).content().contains("<tool_result call_id=\"c1\">"));
        assertTrue(adapted.get(3).content().contains("Pilot README body"));
        assertEquals("user", adapted.get(4).role());
        assertTrue(adapted.get(4).content().contains("[文本工具调用协议]"));
        assertTrue(adapted.get(4).content().contains("read_file"));
    }

    @Test
    void supportsExternalPromptOverrideForTextToolProtocol(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("model"));
        Files.writeString(dir.resolve("model/text-tool-protocol.md"),
            "---\nrequires: []\n---\n[自定义文本工具协议]\n{{tools}}");

        String previous = System.getProperty("pilot.prompts.dir");
        System.setProperty("pilot.prompts.dir", dir.toString());
        try {
            List<Message> adapted = TextToolCallProtocol.adaptRequest(List.of(Message.user("hi")), TOOLS);
            assertEquals(2, adapted.size());
            assertTrue(adapted.get(1).content().contains("[自定义文本工具协议]"), adapted.get(1).content());
            assertFalse(adapted.get(1).content().contains("requires"), adapted.get(1).content());
            assertTrue(adapted.get(1).content().contains("- read_file"), adapted.get(1).content());
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.prompts.dir");
            } else {
                System.setProperty("pilot.prompts.dir", previous);
            }
        }
    }
}
