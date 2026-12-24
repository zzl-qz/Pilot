package com.pilot.server.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.server.ide.IdeInlineEditService.InlineEditRequest;
import com.pilot.server.ide.IdeInlineEditService.InlineEditResponse;

import tools.jackson.databind.ObjectMapper;

class IdeInlineEditServiceTest {
    private static final ModelProfile TEST_PROFILE = ModelProfile.resolve(URI.create("https://api.openai.com/v1"),
        "gpt-5-mini", ModelProfile.PROVIDER_OPENAI, ModelProfile.CACHE_NONE, "", null, null, null, null);

    @Test
    void rewritesSelectionInsideToolDisabledRequestScope() {
        AtomicReference<ModelRequestScope.State> observedScope = new AtomicReference<>();
        AtomicReference<List<Message>> observedMessages = new AtomicReference<>();
        AtomicReference<List<ToolDefinition>> observedTools = new AtomicReference<>();

        ModelClient stub = new StubModelClient(TEST_PROFILE, (messages, tools, delta) -> {
            observedScope.set(ModelRequestScope.current());
            observedMessages.set(messages);
            observedTools.set(tools);
            return new ModelResponse("        if (name == null || name.isBlank()) {\n            return \"guest\";\n"
                + "        }\n        return name.strip();", List.of());
        });

        IdeInlineEditService service = new IdeInlineEditService(stub);
        InlineEditRequest req = new InlineEditRequest("src/UserService.java", "java", "补空值边界校验",
            "    String greet(String name) {\n", "        return name.trim();", "\n    }", 12, 12);

        InlineEditResponse res = service.edit("sess-42", req);

        ModelRequestScope.State scope = observedScope.get();
        assertNotNull(scope);
        assertEquals("ide-inline-edit", scope.purpose());
        assertEquals("ide:inline-edit:src/UserService.java", scope.cacheGroup());
        assertTrue(scope.toolsDisabled());
        assertEquals("sess-42", scope.sessionId());
        assertEquals("", scope.runId());
        assertEquals("", scope.reasoningEffort());
        assertTrue(observedTools.get().isEmpty());
        assertEquals(2, observedMessages.get().size());
        assertTrue(observedMessages.get().get(1).content().contains("File: src/UserService.java"));
        assertTrue(observedMessages.get().get(1).content().contains("Target lines: L12-L12"));
        assertTrue(observedMessages.get().get(1).content().contains("补空值边界校验"));

        assertEquals("gpt-5-mini", res.model());
        assertTrue(res.latencyMs() >= 0L);
        assertEquals(4, res.addedLines());
        assertEquals(1, res.removedLines());
        assertTrue(res.unifiedDiff().contains("@@ -12,1 +12,4 @@"));
        assertTrue(res.unifiedDiff().contains("-        return name.trim();"));
        assertTrue(res.unifiedDiff().contains("+        return name.strip();"));
    }

    @Test
    void stripsMarkdownCodeFencesAndPreservesIndentation() {
        ModelClient stub = new StubModelClient(TEST_PROFILE, (messages, tools, delta) -> new ModelResponse(
            "\n```java\nif (count <= 0) {\n    return 0;\n}\n\nreturn count * 2;\n```\n", List.of()));
        IdeInlineEditService service = new IdeInlineEditService(stub);

        InlineEditRequest req = new InlineEditRequest("src/MathUtil.java", "java", "补边界校验",
            "    int twice(int count) {\n", "        return count * 2;", "\n    }", 8, 8);

        InlineEditResponse res = service.edit("", req);

        String expected = "        if (count <= 0) {\n            return 0;\n        }\n\n        return count * 2;";
        assertEquals(expected, res.replacement());
        assertFalse(res.replacement().contains("```"));
        assertEquals(4, res.addedLines());
        assertEquals(0, res.removedLines());
    }

    @Test
    void doesNotDoubleIndentWhenModelPreservesBaseIndentationAndSupportsTabs() {
        String tabSelection = "\t\tconst sum = a + b;\n\t\treturn sum;";
        assertEquals("\t\treturn a + b;",
            IdeInlineEditService.postProcessReplacement("~~~ts\nreturn a + b;\n~~~", tabSelection));
        assertEquals("\t\treturn a + b;",
            IdeInlineEditService.postProcessReplacement("\t\treturn a + b;", tabSelection));

        String crlfSelection = "    int x = 1;\r\n    return x;";
        assertEquals("    return 1;", IdeInlineEditService.postProcessReplacement("return 1;\n", crlfSelection));
        assertEquals("    int x = 2;\r\n    return x;",
            IdeInlineEditService.postProcessReplacement("int x = 2;\nreturn x;", crlfSelection));
    }

    @Test
    void truncatesSurroundingContextWithin3000Chars() {
        String longBefore = "HEAD_MARKER\n" + "a".repeat(3_500) + "\nNEAR_BEFORE";
        String longAfter = "NEAR_AFTER\n" + "b".repeat(3_500) + "\nTAIL_MARKER";

        String trimmedBefore = IdeInlineEditService.truncateBefore(longBefore);
        String trimmedAfter = IdeInlineEditService.truncateAfter(longAfter);

        assertTrue(trimmedBefore.length() <= IdeInlineEditService.MAX_CONTEXT_CHARS);
        assertTrue(trimmedBefore.endsWith("NEAR_BEFORE"));
        assertFalse(trimmedBefore.contains("HEAD_MARKER"));

        assertTrue(trimmedAfter.length() <= IdeInlineEditService.MAX_CONTEXT_CHARS);
        assertTrue(trimmedAfter.startsWith("NEAR_AFTER"));
        assertFalse(trimmedAfter.contains("TAIL_MARKER"));
    }

    @Test
    void calculatesDiffForCursorInsertionAndNoOpReplacement() {
        String insertDiff =
            IdeInlineEditService.buildUnifiedDiff("src/App.ts", "", "const ok = true;\nconst n = 1;", 20);
        assertTrue(insertDiff.contains("@@ -20,0 +20,2 @@"));
        assertTrue(insertDiff.contains("+const ok = true;"));
        assertTrue(insertDiff.contains("+const n = 1;"));

        ModelClient noOpClient = new StubModelClient(TEST_PROFILE,
            (messages, tools, delta) -> new ModelResponse("    return ok;", List.of()));
        IdeInlineEditService service = new IdeInlineEditService(noOpClient);
        InlineEditResponse noOp =
            service.edit("", new InlineEditRequest("src/App.ts", "ts", "保持不变", "", "    return ok;", "", 5, 5));
        assertEquals("", noOp.unifiedDiff());
        assertEquals(0, noOp.addedLines());
        assertEquals(0, noOp.removedLines());
    }

    @Test
    void rejectsBlankInstructionWith400AcrossAllEndpoints() throws Exception {
        ModelClient unused =
            new StubModelClient(TEST_PROFILE, (messages, tools, delta) -> new ModelResponse("unused", List.of()));
        IdeInlineEditService service = new IdeInlineEditService(unused);
        assertThrows(IllegalArgumentException.class, () -> service.edit("s1", null));
        assertThrows(IllegalArgumentException.class,
            () -> service.edit("s1", new InlineEditRequest("a.java", "java", "   ", "", "x", "", 1, 1)));

        ObjectMapper json = new ObjectMapper();
        IdeInlineEditController controller = new IdeInlineEditController(service, json);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String blankBody = json.writeValueAsString(Map.of("path", "a.java", "instruction", "   "));

        for (String endpoint : List.of("/api/ide/inline-edit", "/api/ide/sessions/s1/inline-edit",
            "/api/ide/inline-edit/stream", "/api/ide/sessions/s1/inline-edit/stream")) {
            mvc.perform(post(endpoint).contentType(MediaType.APPLICATION_JSON).content(blankBody))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("请输入自然语言改写指令"));
        }
        controller.shutdown();
    }

    @Test
    void streamsDeltaChunksAndFinalDoneEventInOrder() throws Exception {
        ModelClient streamingStub = new StubModelClient(TEST_PROFILE, (messages, tools, delta) -> {
            List<String> chunks = List.of("```java\n", "return ", "Math.max(0, v);\n", "```");
            StringBuilder all = new StringBuilder();
            for (String chunk : chunks) {
                all.append(chunk);
                if (delta != null) {
                    delta.accept(chunk);
                }
            }
            return new ModelResponse(all.toString(), List.of());
        });

        IdeInlineEditService service = new IdeInlineEditService(streamingStub);
        List<String> receivedDeltas = new ArrayList<>();
        InlineEditRequest req =
            new InlineEditRequest("src/Clamp.java", "java", "更简洁", "", "        return v < 0 ? 0 : v;", "", 14, 14);
        InlineEditResponse direct = service.streamEdit("sess-9", req, receivedDeltas::add);

        assertEquals(List.of("```java\n", "return ", "Math.max(0, v);\n", "```"), receivedDeltas);
        assertEquals("        return Math.max(0, v);", direct.replacement());
        assertEquals(1, direct.addedLines());
        assertEquals(1, direct.removedLines());

        ObjectMapper json = new ObjectMapper();
        IdeInlineEditController controller = new IdeInlineEditController(service, json);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String body = json.writeValueAsString(req);

        MvcResult started =
            mvc.perform(post("/api/ide/sessions/sess-9/inline-edit/stream").contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM).content(body)).andExpect(request().asyncStarted()).andReturn();
        String sseText = mvc.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString(StandardCharsets.UTF_8);

        int firstDelta = sseText.indexOf("event:delta");
        int donePos = sseText.indexOf("event:done");
        assertTrue(firstDelta >= 0, "SSE 应包含 delta 事件：" + sseText);
        assertTrue(donePos > firstDelta, "done 事件应位于 delta 事件之后：" + sseText);
        assertTrue(sseText.contains("Math.max(0, v);"));
        assertTrue(sseText.contains("\"addedLines\":1"));
        assertTrue(sseText.contains("\"removedLines\":1"));
        controller.shutdown();
    }

    @Test
    void emitsSseErrorEventWhenModelFailsMidStream() throws Exception {
        ModelClient failingStub = new StubModelClient(TEST_PROFILE, (messages, tools, delta) -> {
            throw new IllegalStateException("模型端点不可达");
        });
        ObjectMapper json = new ObjectMapper();
        IdeInlineEditController controller = new IdeInlineEditController(new IdeInlineEditService(failingStub), json);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String body =
            json.writeValueAsString(Map.of("path", "src/A.java", "instruction", "更简洁", "selection", "int x=1;"));

        MvcResult started = mvc.perform(post("/api/ide/inline-edit/stream").contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM).content(body)).andExpect(request().asyncStarted()).andReturn();
        String sseText = mvc.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString(StandardCharsets.UTF_8);

        assertTrue(sseText.contains("event:error"));
        assertTrue(sseText.contains("模型端点不可达"));
        controller.shutdown();
    }

    @Test
    void supportsExternalPromptLibraryOverrideAndNullFallback(@TempDir Path promptDir) throws Exception {
        Path ideDir = Files.createDirectories(promptDir.resolve("ide"));
        Files.writeString(ideDir.resolve("inline-edit.md"), "CUSTOM_INLINE_EDIT_PROMPT\n");
        AtomicReference<String> seenSystem = new AtomicReference<>();
        ModelClient stub = new StubModelClient(TEST_PROFILE, (messages, tools, delta) -> {
            seenSystem.set(messages.getFirst().content());
            return new ModelResponse("int y = 2;", List.of());
        });

        IdeInlineEditService custom = new IdeInlineEditService(stub, new PromptLibrary(promptDir));
        InlineEditRequest req = new InlineEditRequest("src/A.java", "java", "改名", "", "int x = 1;", "", 1, 1);
        custom.edit("s1", req);
        assertEquals("CUSTOM_INLINE_EDIT_PROMPT", seenSystem.get());

        IdeInlineEditService fallback = new IdeInlineEditService(stub, null);
        fallback.edit("s1", req);
        assertTrue(seenSystem.get().contains("inline code editing engine"));
    }

    @Test
    void enforcesNonNullConstructorContracts() {
        assertThrows(IllegalArgumentException.class, () -> new IdeInlineEditService(null));
        ModelClient stub =
            new StubModelClient(TEST_PROFILE, (messages, tools, delta) -> new ModelResponse("ok", List.of()));
        IdeInlineEditService service = new IdeInlineEditService(stub);
        assertThrows(IllegalArgumentException.class, () -> new IdeInlineEditController(null, new ObjectMapper()));
        assertThrows(IllegalArgumentException.class, () -> new IdeInlineEditController(service, null));
    }

    @FunctionalInterface
    private interface ChatHandler {
        ModelResponse handle(List<Message> messages, List<ToolDefinition> tools, Consumer<String> delta);
    }

    private record StubModelClient(ModelProfile modelProfile, ChatHandler handler) implements ModelClient {
        @Override
        public ModelProfile profile() {
            return modelProfile;
        }

        @Override
        public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
            return handler.handle(messages, tools, null);
        }

        @Override
        public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta) {
            return handler.handle(messages, tools, textDelta);
        }
    }
}
