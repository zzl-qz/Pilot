package com.pilot.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.run.RunStarter;
import com.pilot.server.security.LocalControlTestConfig;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = "pilot.store=memory")
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(LocalControlTestConfig.class)
@com.pilot.server.WindowsJdkLoopbackSensitive
class CheckpointApiTest {
    private static final Path DATA =
        Path.of(System.getProperty("java.io.tmpdir"), "pilot-checkpoints-" + UUID.randomUUID());

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("pilot.data.dir", DATA::toString);
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    SessionService sessions;
    @Autowired
    RunSnapshotService snapshots;
    @Autowired
    ConversationRepository conversations;
    @Autowired
    PlanRepository plans;
    @Autowired
    RunStarter runs;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    AttachmentService attachments;
    @Autowired
    WorkspaceToolFactory tools;
    @TempDir
    Path workspace;

    @Test
    void codeOnlyRestoresMultipleRunsAndKeepsConversation() throws Exception {
        Fixture f = fixture();
        mvc.perform(get("/api/sessions/{id}/checkpoints", f.id).param("sequence", "1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.runs").value(2)).andExpect(jsonPath("$.code.ready").value(true))
            .andExpect(jsonPath("$.conversationAvailable").value(true));
        long count = sessions.eventCount(f.id);
        List<Message> memory = conversations.load(f.id);
        restore(f, 1, "code").andExpect(jsonPath("$.applied").value(true));
        assertEquals("before", Files.readString(f.file));
        assertEquals(count, sessions.eventCount(f.id));
        assertEquals(memory, conversations.load(f.id));
    }

    @Test
    void completedRestoreRequestReturnsOriginalResultWithoutRepeatingEdits() throws Exception {
        Fixture f = fixture();
        String body = "{\"sequence\":1,\"mode\":\"both\",\"operationId\":\"" + UUID.randomUUID() + "\"}";
        String first = mvc
            .perform(post("/api/sessions/{id}/checkpoints/restore", f.id).contentType(MediaType.APPLICATION_JSON)
                .content(body))
            .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(true)).andReturn().getResponse()
            .getContentAsString();
        Files.writeString(f.file, "操作完成后的手工修改");
        String repeated = mvc.perform(
            post("/api/sessions/{id}/checkpoints/restore", f.id).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertEquals(first, repeated);
        assertEquals("操作完成后的手工修改", Files.readString(f.file));
        assertEquals(1, sessions.historyRevision(f.id));
    }

    @Test
    void conversationOnlyUsesExactCheckpointAndKeepsManualCode() throws Exception {
        Fixture f = fixture();
        Files.writeString(f.file, "manual");
        restore(f, f.secondSequence, "conversation").andExpect(jsonPath("$.applied").value(true));
        assertEquals("manual", Files.readString(f.file));
        assertEquals(f.firstMemory, conversations.load(f.id), "重复输入不能导致回到第一条同名消息");
        assertEquals(3, sessions.eventCount(f.id));
        assertEquals(List.of(new PlanItem("原计划", PlanItem.COMPLETED)), plans.load(f.id));
        assertTrue(runs.activeRun(f.id).isEmpty());
    }

    @Test
    void combinedRestoreIsAllOrNothingOnConflictAndRestoresBothWhenSafe() throws Exception {
        Fixture f = fixture();
        Files.writeString(f.file, "manual");
        List<Message> memory = conversations.load(f.id);
        restore(f, 1, "both").andExpect(jsonPath("$.applied").value(false))
            .andExpect(jsonPath("$.code.conflicts[0]").value("a.txt"));
        assertEquals(6, sessions.eventCount(f.id));
        assertEquals(memory, conversations.load(f.id));
        assertEquals("manual", Files.readString(f.file));
        Files.writeString(f.file, "second");
        restore(f, 1, "both").andExpect(jsonPath("$.applied").value(true));
        assertEquals("before", Files.readString(f.file));
        assertEquals(0, sessions.eventCount(f.id));
        assertTrue(conversations.load(f.id).isEmpty());
        assertEquals(SessionStatus.CREATED, sessions.find(f.id).orElseThrow().status());
    }

    @Test
    void forkPreservesOriginalHistoryAndFilesAndCanBranchAgain() throws Exception {
        Fixture f = fixture();
        String result = mvc
            .perform(post("/api/sessions/{id}/checkpoints/fork", f.id).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("sequence", f.secondSequence))))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String fork = mapper.readTree(result).path("sessionId").asString();
        assertNotEquals(f.id, fork);
        assertEquals(f.firstMemory, conversations.load(fork));
        assertEquals(3, sessions.eventCount(fork));
        assertEquals(6, sessions.eventCount(f.id));
        assertEquals("second", Files.readString(f.file));
        assertEquals(workspace.toString(), sessions.find(fork).orElseThrow().workspace());
        mvc.perform(get("/api/sessions/{id}/checkpoints", fork).param("sequence", "1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.conversationAvailable").value(true));
    }

    @Test
    void forkKeepsItsAttachmentAfterDeletingTheOriginalSession() throws Exception {
        String source = sessions.createSession("原会话", workspace.toString()).id();
        Path directory = Files.createDirectories(attachments.sessionDir(source));
        String filename = "00000000-0000-0000-0000-000000000001-image.png";
        Path image = Files.writeString(directory.resolve(filename), "fixture");
        List<Attachment> shared = List.of(new Attachment("image.png", "image/png", image.toString()));
        sessions.publish(source, "run-a", new RunStarted("有附件", shared));
        var second = sessions.publish(source, "run-b", new RunStarted("创建分支前"));
        snapshots.saveConversation("run-b", List.of(Message.user("有附件", shared)), List.of());
        String json = mvc
            .perform(post("/api/sessions/{id}/checkpoints/fork", source).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("sequence", second.sequence()))))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String fork = mapper.readTree(json).path("sessionId").asString();
        String unrelated = sessions.createSession("无关会话", workspace.toString()).id();

        mvc.perform(delete("/api/sessions/{id}", source)).andExpect(status().isNoContent());
        assertTrue(Files.isRegularFile(image));
        mvc.perform(get("/api/sessions/{id}/attachments/{name}", fork, filename)).andExpect(status().isOk());
        mvc.perform(get("/api/sessions/{id}/attachments/{name}", unrelated, filename)).andExpect(status().isNotFound());
    }

    @Test
    void forkReadsInheritedTextAfterSourceDeletionAndRevokesItAfterHistoryRemoval() throws Exception {
        String source = sessions.createSession("文本原会话", workspace.toString()).id();
        String text = "开始\n" + "保留中段\n".repeat(5000) + "结束";
        var prepared = attachments.prepare(source, "", List.of(new AttachmentService.Inbound("notes.txt", "text/plain",
            Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)))));
        Path saved;
        try (var files = Files.list(attachments.sessionDir(source))) {
            saved = files.findFirst().orElseThrow();
        }
        String run = "text-" + UUID.randomUUID();
        sessions.publish(source, run, new RunStarted(prepared.content()));
        var second = sessions.publish(source, run + "-next", new RunStarted("分叉"));
        snapshots.saveConversation(second.runId(), List.of(Message.user(prepared.content())), List.of());
        String json = mvc
            .perform(post("/api/sessions/{id}/checkpoints/fork", source).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("sequence", second.sequence()))))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String fork = mapper.readTree(json).path("sessionId").asString();
        assertTrue(!Files.exists(attachments.sessionDir(fork)));
        var tool = tools.sessionExtras(fork, workspace.toString()).stream()
            .filter(item -> item.name().equals("read_attachment")).findFirst().orElseThrow();
        mvc.perform(delete("/api/sessions/{id}", source)).andExpect(status().isNoContent());
        assertTrue(Files.readString(saved).equals(text));
        assertTrue(
            tool.execute(Map.of("path", saved.toString(), "start_line", 2500, "line_count", 1)).contains("保留中段"));
        String unrelated = sessions.createSession("无关", workspace.toString()).id();
        var other = tools.sessionExtras(unrelated, workspace.toString()).stream()
            .filter(item -> item.name().equals("read_attachment")).findFirst().orElseThrow();
        assertTrue(other.execute(Map.of("path", saved.toString())).startsWith("ERROR"));
        sessions.dropEventsFrom(fork, 1);
        conversations.save(fork, List.of());
        assertTrue(tool.execute(Map.of("path", saved.toString())).startsWith("ERROR"));
    }

    @Test
    void existingToolCanReadTheFirstAttachmentAddedDuringARun() throws Exception {
        String session = sessions.createSession("运行中首次上传", workspace.toString()).id();
        var tool = tools.sessionExtras(session, workspace.toString()).stream()
            .filter(item -> item.name().equals("read_attachment")).findFirst().orElseThrow();
        attachments.prepare(session, "", List.of(new AttachmentService.Inbound("late.txt", "text/plain", "bGF0ZQ==")));
        try (var files = Files.list(attachments.sessionDir(session))) {
            Path file = files.findFirst().orElseThrow();
            assertTrue(tool.execute(Map.of("path", file.toString())).contains("late"));
        }
    }

    @Test
    void rejectsActiveRunsStalePreviewsInvalidTargetsAndUnavailableCheckpoints() throws Exception {
        Fixture f = fixture();
        String slot = runs.claimRun(f.id).orElseThrow();
        try {
            restore(f, 1, "both").andExpect(status().isConflict());
        } finally {
            runs.abandon(slot);
        }
        mvc.perform(post("/api/sessions/{id}/checkpoints/restore", f.id).contentType(MediaType.APPLICATION_JSON)
            .content("{\"sequence\":1,\"mode\":\"both\",\"revision\":2}")).andExpect(status().isConflict());
        restore(f, 2, "both").andExpect(status().isConflict());
        mvc.perform(post("/api/sessions/{id}/checkpoints/restore", f.id).contentType(MediaType.APPLICATION_JSON)
            .content("{\"sequence\":1}")).andExpect(status().isBadRequest());
        EventEnvelope old = sessions.publish(f.id, "old_" + UUID.randomUUID(), new RunStarted("历史消息"));
        restore(f, old.sequence(), "both").andExpect(status().isConflict());
        assertEquals("second", Files.readString(f.file));
        assertTrue(runs.activeRun(f.id).isEmpty());
    }

    @Test
    void codeRestoreIsBlockedWhileAnotherSessionUsesWorkspace() throws Exception {
        Fixture f = fixture();
        String other = sessions.createSession("另一个对话", workspace.toString()).id();
        String slot = runs.claimRun(other).orElseThrow();
        try {
            restore(f, 1, "code").andExpect(status().isConflict());
        } finally {
            runs.abandon(slot);
        }
        assertEquals("second", Files.readString(f.file));
    }

    @Test
    void summarizeEndpointValidatesRunningStateAndSuffix() throws Exception {
        Fixture f = fixture();
        mvc.perform(post("/api/sessions/{id}/checkpoints/summarize", f.id).contentType(MediaType.APPLICATION_JSON)
            .content("{}")).andExpect(status().isBadRequest());

        String slot = runs.claimRun(f.id).orElseThrow();
        try {
            mvc.perform(post("/api/sessions/{id}/checkpoints/summarize", f.id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"sequence\":1}")).andExpect(status().isConflict());
        } finally {
            runs.abandon(slot);
        }

        // fixture() 最后把 conversations 重置成只有 1 条 system，无匹配起始消息应返回 409 冲突提示
        mvc.perform(post("/api/sessions/{id}/checkpoints/summarize", f.id).contentType(MediaType.APPLICATION_JSON)
            .content("{\"sequence\":1}")).andExpect(status().isConflict());
    }

    private ResultActions restore(Fixture f, long sequence, String mode) throws Exception {
        return mvc.perform(post("/api/sessions/{id}/checkpoints/restore", f.id).contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(Map.of("sequence", sequence, "mode", mode))));
    }

    private Fixture fixture() throws Exception {
        String id = sessions.createSession("检查点测试", workspace.toString()).id();
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "before");
        List<Message> first = List.of(Message.user("重复"), Message.assistant("第一轮回复", List.of()));
        run(id, file, List.of(), "first");
        plans.save(id, List.of(new PlanItem("原计划", PlanItem.COMPLETED)));
        long sequence = run(id, file, first, "second");
        conversations.save(id, List.of(Message.system("已压缩的最新记忆")));
        plans.save(id, List.of(new PlanItem("后续计划", PlanItem.PENDING)));
        return new Fixture(id, file, sequence, first);
    }

    private long run(String id, Path file, List<Message> memory, String result) throws Exception {
        String runId = "run_" + UUID.randomUUID();
        long sequence = sessions.publish(id, runId, new RunStarted("重复")).sequence();
        snapshots.saveConversation(runId, memory, plans.load(id));
        snapshots.bind(runId, workspace);
        snapshots.beforeWrite(file);
        Files.writeString(file, result);
        snapshots.finish();
        snapshots.clear();
        sessions.publish(id, runId,
            AssistantBlockEvent.settledText(runId + ":0:0", 0, 1, "回复", AssistantBlockPhase.FINAL));
        sessions.publish(id, runId, new RunCompleted("完成", List.of("a.txt"), List.of()));
        return sequence;
    }

    private record Fixture(String id, Path file, long secondSequence, List<Message> firstMemory) {
    }
}
