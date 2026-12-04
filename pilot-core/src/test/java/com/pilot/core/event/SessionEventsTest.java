package com.pilot.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.block.AssistantBlockPhase;

import tools.jackson.databind.json.JsonMapper;

class SessionEventsTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void runStarted() {
        assertSerialized(new RunStarted("修复构建"), "run.started", """
            {"input":"修复构建","attachments":[],"imagePositions":[]}""");
    }

    @Test
    void assistantBlock() {
        assertSerialized(AssistantBlockEvent.settledText("r1:0:0", 0, 1, "正在读取文件", AssistantBlockPhase.FINAL),
            "assistant.block",
            """
                {"blockId":"r1:0:0","ordinal":0,"kind":"text","revision":1,"text":"正在读取文件","settled":true,"phase":"final"}""");
    }

    @Test
    void toolStarted() {
        assertSerialized(new ToolStarted("call_1", "read_file", "AgentLoop.java"), "tool.started", """
            {"callId":"call_1","name":"read_file","summary":"AgentLoop.java"}""");
    }

    @Test
    void toolStartedKeepsAgentOwnershipOnlyWhenPresent() {
        assertSerialized(new ToolStarted("call_1", "read_file", "A.java", "agent_ab12"), "tool.started", """
            {"callId":"call_1","name":"read_file","summary":"A.java","agentId":"agent_ab12"}""");
        assertEquals(new ToolStarted("call_1", "read_file", "A.java", "agent_x"),
            new ToolStarted("call_1", "read_file", "A.java").forAgent("agent_x"));
    }

    @Test
    void subagentStartedNameIsOptional() {
        assertSerialized(new SubagentStarted("agent_1", "盘点入口类"), "subagent.started", """
            {"agentId":"agent_1","task":"盘点入口类"}""");
        assertSerialized(new SubagentStarted("agent_1", "盘点入口类", "盘点入口"), "subagent.started", """
            {"agentId":"agent_1","task":"盘点入口类","name":"盘点入口"}""");
    }

    @Test
    void approvalRequired() {
        assertSerialized(new ApprovalRequired("call_2", "write_file", "+18 -4"), "approval.required", """
            {"callId":"call_2","name":"write_file","argsSummary":"+18 -4","args":null}""");
        assertSerialized(
            new ApprovalRequired("call_3", "mcp_call", "server=fake", Map.of("server", "fake", "tool", "echo")),
            "approval.required",
            """
                {"callId":"call_3","name":"mcp_call","argsSummary":"server=fake","args":{"server":"fake","tool":"echo"}}""");
    }

    @Test
    void approvalResolved() {
        assertSerialized(new ApprovalResolved("call_2", ApprovalDecision.DENIED), "approval.resolved", """
            {"callId":"call_2","decision":"DENIED"}""");
    }

    @Test
    void toolCompleted() {
        assertSerialized(new ToolCompleted("call_1", "读取 42 行", 128L), "tool.completed", """
            {"callId":"call_1","resultSummary":"读取 42 行","latencyMs":128}""");
    }

    @Test
    void runFailed() {
        assertSerialized(new RunFailed("MODEL_UNAVAILABLE", "模型端点不可用", true), "run.failed", """
            {"code":"MODEL_UNAVAILABLE","message":"模型端点不可用","retryable":true}""");
    }

    @Test
    void runCompleted() {
        assertSerialized(new RunCompleted("完成", List.of("AgentLoop.java"), List.of("mvn test")), "run.completed",
            """
                {"summary":"完成","changedFiles":["AgentLoop.java"],"checks":["mvn test"],"planDone":0,"planTotal":0,"openSteps":[]}""");
    }

    private void assertSerialized(SessionEvent event, String expectedType, String expectedJson) {
        assertEquals(expectedType, event.type().wireName());
        assertEquals(json.readTree(expectedJson), json.readTree(json.writeValueAsString(event)));
    }
}
