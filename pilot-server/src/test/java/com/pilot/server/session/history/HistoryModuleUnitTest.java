package com.pilot.server.session.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.EventStreamLimits;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.server.attachment.AttachmentReferences;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.session.events.SseStreamTransport;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.workspace.ChangeService;
import com.pilot.server.workspace.HistoryFileChange;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class HistoryModuleUnitTest {

    @TempDir
    Path tempDir;

    @Test
    @SuppressWarnings("unchecked")
    void constructorsRejectNullDependencies() {
        SessionService sessions = mock(SessionService.class);
        RunStarter runs = mock(RunStarter.class);
        RunSnapshotService snapshots = mock(RunSnapshotService.class);
        ConversationRepository conversations = mock(ConversationRepository.class);
        PlanRepository plans = mock(PlanRepository.class);
        AgentProperties properties = mock(AgentProperties.class);
        TaskControlService tasks = mock(TaskControlService.class);
        AttachmentReferences attachments = mock(AttachmentReferences.class);
        HistoryEditCoordinator history = mock(HistoryEditCoordinator.class);
        ObjectMapper mapper = JsonMapper.builder().build();
        SseStreamTransport transport = mock(SseStreamTransport.class);
        EventStreamLimits limits = mock(EventStreamLimits.class);
        ObjectProvider<RunSnapshotService> snapshotProvider = mock(ObjectProvider.class);
        ObjectProvider<SqliteStore> storeProvider = mock(ObjectProvider.class);

        assertThrows(IllegalArgumentException.class, () -> new HistoryAccessFilter(null));
        assertThrows(IllegalArgumentException.class, () -> new HistoryEditCoordinator(null, mapper, storeProvider));
        assertThrows(IllegalArgumentException.class,
            () -> new HistoryEditCoordinator(new PilotDataDir(tempDir.toString()), null, storeProvider));
        assertThrows(IllegalArgumentException.class, () -> new HistoryEditCoordinator(
            new PilotDataDir(tempDir.toString()), mapper, (ObjectProvider<SqliteStore>)null));
        assertThrows(IllegalArgumentException.class, () -> new CheckpointController(null, runs, snapshots,
            conversations, plans, properties, tasks, attachments, history));
        assertThrows(IllegalArgumentException.class, () -> new CheckpointController(sessions, runs, snapshots,
            conversations, plans, properties, tasks, attachments, null));
        assertThrows(IllegalArgumentException.class,
            () -> new SessionHistoryController(null, mapper, transport, limits, snapshotProvider));
        assertThrows(IllegalArgumentException.class,
            () -> new SessionHistoryController(sessions, mapper, transport, limits, null));
        assertThrows(IllegalArgumentException.class, () -> new SessionCompareController(null, properties));
        assertThrows(IllegalArgumentException.class, () -> new SessionCompareController(sessions, null));
    }

    @Test
    void historyAccessFilterBypassesRestoreAndBlocksReadsDuringWrite() throws Exception {
        var data = new PilotDataDir(tempDir.toString());
        var coordinator = new HistoryEditCoordinator(data, JsonMapper.builder().build(), (SqliteStore)null, point -> {
        });
        var filter = new HistoryAccessFilter(coordinator);

        MockHttpServletRequest healthReq = new MockHttpServletRequest("GET", "/api/health");
        MockHttpServletResponse healthRes = new MockHttpServletResponse();
        MockFilterChain healthChain = new MockFilterChain();
        filter.doFilter(healthReq, healthRes, healthChain);
        assertEquals(200, healthRes.getStatus());
        assertNotNull(healthChain.getRequest());

        Path target = tempDir.resolve("workspace/file.txt");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "v1");
        CountDownLatch inWrite = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        AtomicBoolean writeFailed = new AtomicBoolean(false);

        Thread writer = new Thread(() -> {
            try {
                coordinator.execute("history-filter-test-0001", "ses_lock:code",
                    List.of(new HistoryFileChange(target.getParent(), target, "v1".getBytes(StandardCharsets.UTF_8),
                        "v2".getBytes(StandardCharsets.UTF_8))),
                    "ok", mark -> {
                        inWrite.countDown();
                        try {
                            releaseWrite.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        coordinator.commitCodeOnly(mark);
                    });
            } catch (RuntimeException e) {
                writeFailed.set(true);
            }
        });
        writer.start();
        assertTrue(inWrite.await(5, TimeUnit.SECONDS));

        try {
            MockHttpServletRequest readReq = new MockHttpServletRequest("GET", "/api/sessions/ses_lock/history");
            MockHttpServletResponse readRes = new MockHttpServletResponse();
            filter.doFilter(readReq, readRes, new MockFilterChain());
            assertEquals(503, readRes.getStatus());
            assertEquals("2", readRes.getHeader("Retry-After"));

            MockHttpServletRequest restoreReq =
                new MockHttpServletRequest("POST", "/api/sessions/ses_lock/checkpoints/restore");
            MockHttpServletResponse restoreRes = new MockHttpServletResponse();
            MockFilterChain restoreChain = new MockFilterChain();
            filter.doFilter(restoreReq, restoreRes, restoreChain);
            assertEquals(200, restoreRes.getStatus());
            assertNotNull(restoreChain.getRequest());
        } finally {
            releaseWrite.countDown();
            writer.join(5000);
        }
        assertFalse(writeFailed.get());
        assertEquals("v2", Files.readString(target));
        assertEquals(Optional.of("ok"),
            coordinator.completed("history-filter-test-0001", "ses_lock:code", String.class));
    }

    @Test
    void historyEditCoordinatorGuardsInvalidIdentifiersAndLockUpgrade() {
        var data = new PilotDataDir(tempDir.toString());
        var coordinator = new HistoryEditCoordinator(data, JsonMapper.builder().build(), (SqliteStore)null, point -> {
        });

        assertThrows(IllegalArgumentException.class, () -> HistoryEditCoordinator.operationId("short"));
        assertThrows(IllegalArgumentException.class, () -> HistoryEditCoordinator.operationId("bad id with spaces!!!"));
        assertTrue(HistoryEditCoordinator.operationId(null).length() >= 16);

        assertThrows(IllegalArgumentException.class, () -> coordinator.execute("history-bad-key-00001", "no-colon-key",
            List.of(), "ok", coordinator::commitCodeOnly));

        try (var ignored = coordinator.tryRead("ses_self")) {
            assertThrows(IllegalStateException.class, () -> coordinator.execute("history-upgrade-00001",
                "ses_self:code", List.of(), "ok", coordinator::commitCodeOnly));
        }
    }

    @Test
    void checkpointControllerHandlesPreviewRestoreUndoForkAndSummarize() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-cp"));
        Path codeFile = Files.writeString(workspace.resolve("a.txt"), "after");
        Path taskDir = Files.createDirectories(tempDir.resolve("tasks"));
        Path taskFile = Files.writeString(taskDir.resolve("task.json"), "{\"step\":2}");

        SessionService sessions = new SessionService(Clock.systemUTC(), new InMemorySessionRepository());
        Session session = sessions.createSession("检查点主线", workspace.toString());
        long seq1 = sessions.publish(session.id(), "run-1", new RunStarted("第一问")).sequence();
        sessions.publish(session.id(), "run-1", new RunCompleted("第一答", List.of("a.txt"), List.of()));
        long seq2 = sessions.publish(session.id(), "run-2", new RunStarted("第二问")).sequence();
        long lastSeq = sessions.publish(session.id(), "run-2", new RunCompleted("第二答", List.of("a.txt"), List.of()))
            .sequence();

        RunStarter runs = mock(RunStarter.class);
        when(runs.claimRun(session.id())).thenReturn(Optional.of("slot-1"));
        when(runs.activeRun(anyString())).thenReturn(Optional.empty());
        when(runs.queued(session.id())).thenReturn(List.of());
        when(runs.lockWorkspace(eq("slot-1"), any(Path.class))).thenReturn(true);
        when(runs.summarizeFrom(eq(session.id()), anyInt(), any()))
            .thenReturn(new RunStarter.CompactionResult(true, 2, 1000, 300, "已折叠"));

        RunSnapshotService snapshots = mock(RunSnapshotService.class);
        List<Message> cp1Messages = List.of();
        List<Message> cp2Messages = List.of(Message.user("第一问"), Message.assistant("第一答", List.of()));
        when(snapshots.conversation("run-1")).thenReturn(new RunSnapshotService.ConversationCheckpoint(cp1Messages,
            List.of()));
        when(snapshots.conversation("run-2")).thenReturn(new RunSnapshotService.ConversationCheckpoint(cp2Messages,
            List.of(new PlanItem("步骤1", PlanItem.COMPLETED))));
        when(snapshots.preview(anyList()))
            .thenReturn(new RunSnapshotService.RestorePreview(List.of("a.txt"), List.of(), List.of()));
        when(snapshots.historyChanges(anyList(), anyBoolean())).thenReturn(List.of(new HistoryFileChange(workspace,
            codeFile, "after".getBytes(StandardCharsets.UTF_8), "before".getBytes(StandardCharsets.UTF_8))));
        when(snapshots.saveUndoPoint(eq(session.id()), anyList())).thenReturn("undo-tok-1");
        when(snapshots.undoHistoryChanges(eq(session.id()), eq("undo-tok-1"), eq(false))).thenReturn(
            List.of(new HistoryFileChange(workspace, codeFile, "before".getBytes(StandardCharsets.UTF_8),
                "after".getBytes(StandardCharsets.UTF_8))));

        ConversationRepository conversations = mock(ConversationRepository.class);
        when(conversations.load(session.id())).thenReturn(
            List.of(Message.user("第一问"), Message.assistant("第一答", List.of()), Message.user("第二问")));
        PlanRepository plans = mock(PlanRepository.class);
        AgentProperties properties = mock(AgentProperties.class);
        when(properties.workspace()).thenReturn(workspace.toString());
        TaskControlService tasks = mock(TaskControlService.class);
        when(tasks.historyChange(session.id(), "run-2")).thenReturn(new HistoryFileChange(taskDir, taskFile,
            "{\"step\":2}".getBytes(StandardCharsets.UTF_8), "{\"step\":1}".getBytes(StandardCharsets.UTF_8)));
        AttachmentReferences attachments = mock(AttachmentReferences.class);
        Attachment inherited = new Attachment("note.txt", "text/plain", workspace.resolve("note.txt").toString());
        when(attachments.ownedTextReferences(eq(session.id()), eq("第一问"))).thenReturn(List.of(inherited));
        when(attachments.ownedTextReferences(eq(session.id()), eq("第二问"))).thenReturn(List.of());

        var coordinator = new HistoryEditCoordinator(new PilotDataDir(tempDir.resolve("data").toString()),
            JsonMapper.builder().build(), (SqliteStore)null, point -> {
            });
        var controller = new CheckpointController(sessions, runs, snapshots, conversations, plans, properties, tasks,
            attachments, coordinator);

        // 1. 预览
        CheckpointController.Preview preview = controller.preview(session.id(), seq1);
        assertEquals(seq1, preview.sequence());
        assertEquals(lastSeq, preview.revision());
        assertEquals(2, preview.runs());
        assertTrue(preview.conversationAvailable());
        assertTrue(preview.code().ready());

        // 2. 非法请求返回 400
        ResponseStatusException badRestore = assertThrows(ResponseStatusException.class,
            () -> controller.restore(session.id(), new CheckpointController.Request(seq1, "invalid", null)));
        assertEquals(HttpStatus.BAD_REQUEST, badRestore.getStatusCode());

        // 3. 分叉会话继承附件并回滚失败分支
        CheckpointController.ForkResponse forked = controller.fork(session.id(),
            new CheckpointController.Request(seq2, null, lastSeq, null, false));
        assertEquals(session.id(), forked.forkedFromSessionId());
        assertEquals(seq2, forked.forkedAtSequence());
        List<EventEnvelope> forkEvents = sessions.events(forked.sessionId());
        assertEquals(2, forkEvents.size());
        assertEquals(List.of(inherited), ((RunStarted)forkEvents.getFirst().payload()).attachments());

        // 模拟分叉中失败触发完整回滚（含隔离 worktree 清理）
        GitWorktrees worktrees = mock(GitWorktrees.class);
        Path isolatedDir = tempDir.resolve("wt-isolated");
        when(worktrees.isGitRepository(workspace)).thenReturn(true);
        when(worktrees.create(eq(workspace), eq(""), eq(GitWorktrees.CreateOptions.WITH_UNCOMMITTED))).thenReturn(
            new GitWorktrees.Created("wt-1", isolatedDir.toString(), workspace.toString(), "main", "abc123",
                "pilot/wt-1", false));
        doThrow(new IllegalStateException("task restore boom")).when(tasks).restoreTo(anyString(), eq("run-2"));
        controller.setWorktrees(worktrees);
        assertThrows(IllegalStateException.class,
            () -> controller.fork(session.id(), new CheckpointController.Request(seq2, null, lastSeq, null, true)));
        verify(worktrees).remove(isolatedDir, true);

        // 4. 局部摘要折叠
        CheckpointController.SummarizeResponse summarized = controller.summarizeFrom(session.id(),
            new CheckpointController.SummarizeRequest(seq2, lastSeq, "聚焦修复"));
        assertTrue(summarized.compacted());
        assertEquals(2, summarized.coveredMessages());
        verify(runs).summarizeFrom(session.id(), 2, "聚焦修复");

        // 5. 代码+对话联合回退、幂等重放与撤销代码回退
        String opId = "checkpoint-restore-op-001";
        CheckpointController.RestoreResponse restored = controller.restore(session.id(),
            new CheckpointController.Request(seq2, "both", lastSeq, opId));
        assertTrue(restored.applied());
        assertEquals("undo-tok-1", restored.undoToken());
        assertEquals("before", Files.readString(codeFile));
        assertEquals("{\"step\":1}", Files.readString(taskFile));
        assertEquals(2, sessions.eventCount(session.id()));
        verify(runs).discardSteering(session.id());

        CheckpointController.RestoreResponse replayed = controller.restore(session.id(),
            new CheckpointController.Request(seq2, "both", lastSeq, opId));
        assertEquals(restored, replayed);

        CheckpointController.UndoRestoreResponse undone = controller.undoRestore(session.id(),
            new CheckpointController.UndoRestoreRequest("undo-tok-1", false, "checkpoint-undo-op-00001"));
        assertTrue(undone.applied());
        assertEquals(List.of("a.txt"), undone.restored());
        assertEquals("after", Files.readString(codeFile));
        verify(snapshots).clearUndoPoint(session.id());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sessionHistoryControllerSupportsPagingAroundAlignCompactAndMetrics() {
        SessionService sessions = new SessionService(Clock.systemUTC(), new InMemorySessionRepository());
        Session session = sessions.createSession("历史查询", tempDir.toString());
        sessions.publish(session.id(), "r1", new RunStarted("第一轮"));
        sessions.publish(session.id(), "r1", new ToolCompleted("c1", "第一行摘要\n第二行明细", 12L));
        sessions.publish(session.id(), "r1", AssistantBlockEvent.settledTool("b1", 0, 1,
            new AssistantBlockToolCall("c2", "read_file", "{}", "ok", "工具体第一行\n第二行", "5ms", null)));
        sessions.publish(session.id(), "r1", new RunCompleted("结束1", List.of("a.txt"), List.of()));
        sessions.publish(session.id(), "r2", new RunStarted("第二轮"));
        sessions.publish(session.id(), "r2", new RunCompleted("结束2", List.of(), List.of()));

        ObjectMapper mapper = JsonMapper.builder().build();
        SseStreamTransport transport = mock(SseStreamTransport.class);
        when(transport.metrics()).thenReturn(mock(SseStreamTransport.Metrics.class));
        RunSnapshotService snapshots = mock(RunSnapshotService.class);
        when(snapshots.changes("r1")).thenReturn(new ChangeService.RunChangeReport("r1", tempDir.toString(), true,
            List.of(new ChangeService.RunFileChange("a.txt", "M", 1, 0, "@@ diff body @@")), 1, 0, false));
        when(snapshots.changes("r2")).thenThrow(new RuntimeException("corrupt snapshot"));
        ObjectProvider<RunSnapshotService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(snapshots);

        var controller = new SessionHistoryController(sessions, mapper, transport, EventStreamLimits.defaults(),
            provider);

        // 游标冲突校验
        assertThrows(ResponseStatusException.class,
            () -> controller.history(session.id(), 10, 4L, 2L, null, false, false, 0, false));
        assertThrows(ResponseStatusException.class,
            () -> controller.history(session.id(), 10, null, null, 0L, false, false, 0, false));
        assertThrows(ResponseStatusException.class,
            () -> controller.history(session.id(), 10, null, null, Long.MAX_VALUE, false, false, 0, false));

        // 紧凑工具 + 随页改动摘要（自动剥离 diff 正文，单轮损坏不阻断整页）
        SessionHistoryController.HistoryResponse full = controller.history(session.id(), 10, null, null, null, true,
            false, 2, true);
        assertEquals(6, full.events().size());
        assertFalse(full.hasMore());
        assertFalse(full.hasNewer());
        assertNotNull(full.runChanges());
        assertEquals(1, full.runChanges().size());
        assertNull(full.runChanges().get("r1").files().getFirst().diff());
        JsonNode compactTool = (JsonNode)full.events().get(1);
        assertTrue(compactTool.path("detailAvailable").asBoolean());

        // around 窗口与 alignTurns 向轮次起始对齐
        SessionHistoryController.HistoryResponse aroundPage = controller.history(session.id(), 3, null, null, 3L,
            false, true, 0, false);
        assertTrue(aroundPage.events().size() >= 3);
        assertEquals("run.started", ((EventEnvelope)aroundPage.events().getFirst()).type());

        // 单条事件按需拉取与版本不匹配校验
        Map<String, Object> ref = controller.referencedEvent(session.id(), 2L, 0L);
        assertEquals(0L, ref.get("historyRevision"));
        assertThrows(SessionService.HistoryChangedException.class,
            () -> controller.referencedEvent(session.id(), 2L, 99L));
        assertThrows(ResponseStatusException.class, () -> controller.referencedEvent(session.id(), 999L, 0L));

        Map<String, Object> metrics = controller.streamMetrics();
        assertTrue(metrics.containsKey("delivery"));
        assertTrue(metrics.containsKey("transport"));
    }

    @Test
    void sessionCompareControllerBuildsLineageAndWorkspaceDiffs() throws Exception {
        Path leftDir = Files.createDirectories(tempDir.resolve("cmp-left"));
        Path rightDir = Files.createDirectories(tempDir.resolve("cmp-right"));
        Files.writeString(leftDir.resolve("same.txt"), "same\n");
        Files.writeString(rightDir.resolve("same.txt"), "same\n");
        Files.writeString(leftDir.resolve("app.txt"), "v1\n");
        Files.writeString(rightDir.resolve("app.txt"), "v2\n");
        Files.writeString(rightDir.resolve("added.txt"), "hi\n");

        SessionService sessions = new SessionService(Clock.systemUTC(), new InMemorySessionRepository());
        Session parent = sessions.createSession("父会话", leftDir.toString());
        Session child = sessions.createSession("子分支", rightDir.toString());
        sessions.updateForkOrigin(child.id(), parent.id(), 3L, parent.title());
        Session missingWs = sessions.createSession("缺失目录", tempDir.resolve("not-exists").toString());

        AgentProperties properties = mock(AgentProperties.class);
        when(properties.workspace()).thenReturn(leftDir.toString());
        var controller = new SessionCompareController(sessions, properties);

        SessionCompareController.LineageResponse lineage = controller.lineage(parent.id());
        assertEquals(1, lineage.children().size());
        assertEquals(child.id(), lineage.children().getFirst().id());

        SessionCompareController.CompareResponse same = controller.compare(parent.id(), parent.id());
        assertTrue(same.sameWorkspace());
        assertFalse(same.diffAvailable());

        SessionCompareController.CompareResponse missing = controller.compare(parent.id(), missingWs.id());
        assertFalse(missing.diffAvailable());

        SessionCompareController.CompareResponse diff = controller.compare(parent.id(), child.id());
        assertFalse(diff.sameWorkspace());
        assertTrue(diff.sharedForkOrigin());
        assertTrue(diff.diffAvailable());
        assertEquals(2, diff.files().size());
        assertEquals("added.txt", diff.files().get(0).path());
        assertEquals("A", diff.files().get(0).status());
        assertEquals("app.txt", diff.files().get(1).path());
        assertEquals("M", diff.files().get(1).status());
    }

    @Test
    void workspaceDirectoryDiffHandlesHeadersTruncationAndBinaryFiles() throws Exception {
        String normalized = WorkspaceDirectoryDiff.normalizeGitDiffHeaders(
            "warning: CRLF will be replaced by LF\r\ndiff --git a/C:/abs/a.txt b/C:/abs/a.txt\r\n"
                + "--- /abs/left/a.txt\r\n+++ /abs/right/a.txt\r\n@@ -1 +1 @@\r\n-old\r\n+new\r\n",
            "src/a.txt");
        assertFalse(normalized.contains("warning:"));
        assertTrue(
            normalized.startsWith("diff --git a/src/a.txt b/src/a.txt\n--- a/src/a.txt\n+++ b/src/a.txt\n@@"));

        assertEquals("", WorkspaceDirectoryDiff.trimPatch(null, 10));
        assertEquals("… 差异过长已截断 …", WorkspaceDirectoryDiff.trimPatch("abc", 0));
        assertEquals("line1\n… 差异过长已截断 …", WorkspaceDirectoryDiff.trimPatch("line1\nline2\nline3", 8));

        Path left = Files.createDirectories(tempDir.resolve("left"));
        Path right = Files.createDirectories(tempDir.resolve("right"));
        Files.write(left.resolve("bin.dat"), new byte[] {0, 1, 2, 3});
        Files.write(right.resolve("bin.dat"), new byte[] {0, 1, 2, 4});
        List<SessionCompareController.FileDiff> diffs = new ArrayList<>();
        boolean truncated = WorkspaceDirectoryDiff.compute(left, right, diffs);
        assertFalse(truncated);
        assertEquals(1, diffs.size());
        assertEquals("bin.dat", diffs.getFirst().path());
        assertEquals("M", diffs.getFirst().status());
        assertEquals("", diffs.getFirst().patch());
    }

    @Test
    void checkpointSupportStaticHelpersNormalizeWorkspacesAndPartitionPaths() {
        Path root = tempDir.resolve("ws");
        assertTrue(CheckpointSupport.sameWorkspace(root.toString(), root.resolve("sub/..").toString()));
        assertTrue(CheckpointSupport.sameWorkspace(null, null));
        assertFalse(CheckpointSupport.sameWorkspace(root.toString(), null));

        List<HistoryFileChange> changes = List.of(
            new HistoryFileChange(root, root.resolve("a.txt"), null, "new".getBytes(StandardCharsets.UTF_8)),
            new HistoryFileChange(root, root.resolve("b.txt"), "old".getBytes(StandardCharsets.UTF_8), null));
        assertEquals(List.of("a.txt"), CheckpointSupport.relativePaths(changes, true));
        assertEquals(List.of("b.txt"), CheckpointSupport.relativePaths(changes, false));
    }
}
