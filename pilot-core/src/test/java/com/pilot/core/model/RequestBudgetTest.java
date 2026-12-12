package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.kit.wire.Jsons;

class RequestBudgetTest {
    private static final String DEEPSEEK = "https://api.deepseek.com";
    private static final String GLM = "https://api.z.ai/api/paas/v4";
    private static final List<ToolDefinition> TOOLS = List.of(new ToolDefinition("inspect", "查看", Map.of()));

    @Test
    void countsPreviousThinkingOnlyWhereHistoryIsReplayedAndNeverTwiceForTheLatestTurn() {
        var flash = ModelCapacity.forEndpoint(DEEPSEEK, "deepseek-flash", 16_000L, 2_000);
        var glm = ModelCapacity.forEndpoint(GLM, "glm-5.4", 16_000L, 2_000);
        String earlier = "旧".repeat(6500);
        var history = List.of(Message.user("先查"), Message.assistant("完成", List.of(), earlier), Message.user("继续"));
        assertFalse(RequestBudget.assessRequest(history, TOOLS, 200_000, flash).fits());
        assertThrows(RequestBudget.BudgetExceeded.class, () -> RequestBudget.enforce(history, TOOLS, flash));
        assertTrue(RequestBudget.assess(history, List.of(), flash).fits());
        assertFalse(RequestBudget.assess(history, TOOLS, glm).fits());
        assertTrue(RequestBudget.assess(history, TOOLS, ModelCapacity.of(16_000L, 2_000)).fits());
        var current = List.of(Message.user("开始"), Message.assistant("完成", List.of(), "中".repeat(4000)));
        assertTrue(RequestBudget.assess(current, TOOLS, flash).fits());
    }

    @Test
    void includesEncryptedReasoningAndSignaturesButExcludesForeignSourcesAndDuplicatedOutput() {
        var capacity = ModelCapacity.of(16_000L, 2_000);
        String source = "a".repeat(64);
        String opaque = "x".repeat(32_000);
        var mapper = Jsons.mapper();
        var encrypted = ReasoningEnvelope.encodeOpenAiOutput(mapper,
            List.of(Map.of("type", "reasoning", "encrypted_content", opaque)), "done", List.of(), source);
        var signed = ReasoningEnvelope.bind(ReasoningEnvelope.encodeAnthropicBlocks(mapper,
            List.of(Map.of("type", "thinking", "thinking", "检查", "signature", opaque))), source);
        for (String replay : List.of(encrypted, signed)) {
            var request = List.of(Message.user("开始"), Message.assistant("done", List.of(), replay));
            assertThrows(RequestBudget.BudgetExceeded.class,
                () -> RequestBudget.enforce(request, TOOLS, capacity, source));
            assertEquals(request, RequestBudget.enforce(request, TOOLS, capacity, "b".repeat(64)));
        }
        String prior = "答".repeat(4000);
        var response = ReasoningEnvelope.encodeOpenAiOutput(mapper,
            List.of(Map.of("type", "message", "content", prior)), prior, List.of(), source);
        assertTrue(
            RequestBudget.assess(List.of(Message.assistant(prior, List.of(), response)), TOOLS, capacity).fits());
    }

    @Test
    void omitsStaleReplayAfterCompactionChangesTheTextOrToolArguments() {
        var capacity = ModelCapacity.of(16_000L, 2_000);
        String source = "a".repeat(64);
        var mapper = Jsons.mapper();
        var original = List.of(new ToolCall("c", "inspect", Map.of("path", "old.txt")));
        String encrypted = ReasoningEnvelope.encodeOpenAiOutput(mapper,
            List.of(Map.of("type", "reasoning", "encrypted_content", "x".repeat(32_000)),
                Map.of("type", "function_call", "call_id", "c")),
            "original", original, source);
        var intact =
            List.of(Message.user("检查"), Message.assistant("original", original, encrypted), Message.tool("c", "ok"));
        assertThrows(RequestBudget.BudgetExceeded.class, () -> RequestBudget.enforce(intact, TOOLS, capacity, source));
        var updated = List.of(new ToolCall("c", "inspect", Map.of("path", "new.txt")));
        for (Message edited : List.of(Message.assistant("short", original, encrypted),
            Message.assistant("original", updated, encrypted))) {
            var messages = List.of(Message.user("检查"), edited, Message.tool("c", "ok"));
            assertNull(ReasoningEnvelope.decodeOpenAiOutput(mapper, edited, source));
            assertTrue(RequestBudget.assess(messages, TOOLS, capacity).fits());
            assertEquals(messages, RequestBudget.enforce(messages, TOOLS, capacity, source));
        }
    }

    @Test
    void longCallIdsCountInBothTheCallAndTheResult() {
        var capacity = new ModelCapacity(3000, 1000, 500, 100, 1024);
        String id = "t".repeat(1600);
        var request =
            List.of(Message.assistant("", List.of(new ToolCall(id, "inspect", Map.of()))), Message.tool(id, "ok"));
        assertThrows(RequestBudget.BudgetExceeded.class, () -> RequestBudget.enforce(request, TOOLS, capacity));
    }

    @Test
    void textOnlyModelsRejectCurrentImagesAndExplainOmittedHistoryWithoutChangingTheConversation() {
        var image = new Attachment("screen.png", "image/png", "unreadable");
        var incoming = Message.user("解释", List.of(image), List.of(1));
        var history = List.of(incoming, Message.assistant("好", List.of()), Message.user("继续"));
        for (var capacity : List.of(ModelCapacity.forEndpoint(DEEPSEEK, "deepseek-v4-pro", null, null),
            ModelCapacity.forEndpoint(GLM, "glm-5.3", null, null),
            ModelCapacity.forEndpoint(GLM, "glm-4.7", null, null))) {
            var failure = assertThrows(ModelClientException.class,
                () -> RequestBudget.enforce(List.of(incoming, Message.ephemeralRuntime("提醒")), TOOLS, capacity));
            assertEquals(ModelFailureKind.PERMANENT, failure.kind());
            assertTrue(failure.getMessage().contains("图片"));
            var projected = RequestBudget.enforce(history, TOOLS, capacity);
            assertFalse(projected.getFirst().hasAttachments());
            assertTrue(projected.getFirst().content().contains("图片"));
            assertTrue(projected.getFirst().imagePositions().isEmpty());
            assertEquals(0, RequestBudget.assess(history, TOOLS, capacity).attachments());
            assertEquals(List.of(image), history.getFirst().attachments());
        }
        for (var capacity : List.of(ModelCapacity.forEndpoint(DEEPSEEK, "deepseek-flash", null, null),
            ModelCapacity.forEndpoint(GLM, "glm-5.4", null, null),
            ModelCapacity.forEndpoint("https://relay.invalid", "glm-5.3", null, null))) {
            assertEquals(incoming, RequestBudget.enforce(List.of(incoming), TOOLS, capacity).getFirst());
        }
    }

    @Test
    void flashChecksTheNumberOfImagesIndependentlyOfTheTokenLimit() {
        var capacity = ModelCapacity.forEndpoint(DEEPSEEK, "deepseek-flash", null, null);
        var image = new Attachment("screen.png", "image/png", "no-file-access-needed");
        var limit = List.of(Message.user("查看", Collections.nCopies(600, image)));
        var over = List.of(Message.user("查看", Collections.nCopies(601, image)));
        assertEquals(limit, RequestBudget.enforce(limit, List.of(), capacity));
        var error = assertThrows(ModelClientException.class, () -> RequestBudget.enforce(over, List.of(), capacity));
        assertTrue(error.getMessage().contains("600"));
    }

    @Test
    void includesToolDefinitionsAndStructuredCalls() {
        List<Message> messages = List.of(Message.user("hello"),
            Message.assistant("", List.of(new ToolCall("c1", "read_file", Map.of("path", "路径".repeat(500))))));
        ToolDefinition tool = new ToolDefinition("read_file", "描述".repeat(500), Map.of("type", "object"));

        assertFalse(RequestBudget.assess(messages, List.of(tool), 1_000).fits());
    }

    @Test
    void allowsSmallRequestBelowSafetyInputWatermark() {
        assertTrue(RequestBudget.assess(List.of(Message.user("hello")), List.of(), 1_000).fits());
    }

    @Test
    void includesReasoningMetadataInContextEstimates() {
        String reasoning = "内部思考".repeat(100);
        Message withoutReasoning = Message.assistant("", List.of());
        Message withReasoning = Message.assistant("", List.of(), reasoning);

        assertEquals(TokenEstimate.of(reasoning),
            ContextComposition.estimate(List.of(withReasoning), List.of(), List.of()).totalTokens()
                - ContextComposition.estimate(List.of(withoutReasoning), List.of(), List.of()).totalTokens());
        assertEquals(TokenEstimate.of(reasoning), TokenEstimate.of(List.of(withReasoning)));
    }

    @Test
    void safetyMarginIsAppliedOnceAgainstTheActiveModel() {
        ModelCapacity.activate(ModelCapacity.of(32_000L, 4_000));
        try {
            RequestBudget.Assessment assessment =
                RequestBudget.assessRequest(List.of(Message.user("你好")), List.of(), 2_000_000);
            assertEquals(20_000L, assessment.inputLimit());
        } finally {
            ModelCapacity.activate(null);
        }
    }

    @Test
    void tokenEstimateIncludesToolCallsAndImageAttachments() {
        Message callMsg = Message.assistant("",
            List.of(new ToolCall("c1", "edit_file", Map.of("path", "src/Main.java", "content", "测试内容".repeat(50)))));
        assertTrue(TokenEstimate.of(List.of(callMsg)) > 100);
        Message imageMsg = Message.user("看图", List.of(new Attachment("screen.png", "image/png", "/tmp/screen.png")));
        assertTrue(TokenEstimate.of(List.of(imageMsg)) >= ModelCapacity.active().imageTokens());
    }
}
