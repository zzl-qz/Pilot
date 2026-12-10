package com.pilot.server.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.agent.AgentRunPreparation;
import com.pilot.server.agent.DeferredToolRegistry;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.security.LocalControlTestConfig;
import com.pilot.server.store.ToolCallJournalFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 阶段 B 端到端集成测试（真实 Spring Boot + SQLite + Shadow Git + MockMvc）：
 * 1. Shadow Git 崩溃收敛与零污染用户 .git；
 * 2. 回退 Diff 预览、强制还原自动建撤销点与一键撤销回退 API；
 * 3. Crash-Safe 续跑（plan 模式不提权、deferredTools 跨重启恢复、journalGroupId 跨重启幂等重放、ReadGuard 安全预热）；
 * 4. 压缩后 resend / regenerate 通过 ConversationCheckpoint 精确恢复并支持可选代码回退。
 */
@SpringBootTest(properties = {"pilot.store=sqlite", "pilot.model.api-key=", "pilot.desktop.launch=false"})
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(LocalControlTestConfig.class)
@com.pilot.server.WindowsJdkLoopbackSensitive
class RecoveryAndTimeTravelIntegrationTest {

    private static final Path DATA_DIR =
        Path.of(System.getProperty("java.io.tmpdir"), "pilot-stage-b-" + UUID.randomUUID());

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws Exception {
        Files.createDirectories(DATA_DIR);
        registry.add("pilot.data.dir", DATA_DIR::toString);
        registry.add("pilot.agent.workspace", DATA_DIR::toString);
    }

    static final class ScriptedModel implements ModelClient {
        private final AtomicReference<ModelClient> delegate =
            new AtomicReference<>((messages, tools) -> new ModelResponse("完成。", List.of(), null, null));

        void use(ModelClient handler) {
            delegate.set(handler);
        }

        @Override
        public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
            return delegate.get().chat(messages, tools);
        }
    }

    @TestConfiguration
    static class TestModelConfig {
        @Bean
        @Primary
        ScriptedModel scriptedModel() {
            return new ScriptedModel();
        }
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private ScriptedModel model;
    @Autowired
    private SessionService sessions;
    @Autowired
    private ConversationRepository conversations;
    @Autowired
    private RunSnapshotService snapshots;
    @Autowired
    private RunStateTracker runStates;
    @Autowired
    private DeferredToolRegistry deferredTools;
    @Autowired
    private ToolCallJournalFactory journals;
    @Autowired
    private AgentRunPreparation preparation;
    @Autowired
    private RunStarter runStarter;

    @Test
    void shadowGitRecoversMidRunCrashWithoutPollutingUserGit(@TempDir Path repo) throws Exception {
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.email", "test@example.com");
        git(repo, "config", "user.name", "Pilot Test");
        Path tracked = repo.resolve("app.txt");
        Files.writeString(tracked, "v1\n");
        git(repo, "add", "app.txt");
        git(repo, "commit", "-m", "init");
        String headBefore = git(repo, "rev-parse", "HEAD").strip();

        Path storage = repo.getParent().resolve("snap-" + UUID.randomUUID());
        RunSnapshotService live = new RunSnapshotService(mapper, storage);
        live.bind("run_crashed", repo);
        // 模拟中途直接改文件 + 命令新建文件，但进程被 kill -9（未调 finish()）
        // 真实流程里任何改动都先经过 beforeWrite，此处基线（后台捕获）会先落盘
        live.beforeWrite(tracked);
        Files.writeString(tracked, "v2-crashed\n");
        Path created = repo.resolve("cmd_out.txt");
        Files.writeString(created, "generated before crash\n");
        live.clear();

        // 验证用户 .git 零污染（HEAD、分支列表均未改变）
        assertEquals(headBefore, git(repo, "rev-parse", "HEAD").strip());
        assertEquals("main", git(repo, "branch", "--format=%(refname:short)").strip());

        // 模拟重启后的新实例：启动前尚未收敛，preview 不可用；崩溃收敛后完全可预览、可回滚
        RunSnapshotService restarted = new RunSnapshotService(mapper, storage);
        assertFalse(restarted.preview(List.of("run_crashed")).ready());
        assertTrue(restarted.recoverInterruptedRun("run_crashed"));

        RunSnapshotService.SnapshotMeta meta = restarted.meta("run_crashed");
        assertNotNull(meta);
        assertTrue(meta.completed());
        assertTrue(meta.recovered());
        assertNotNull(meta.beforeTree());

        RunSnapshotService.RestorePreview preview = restarted.preview(List.of("run_crashed"));
        assertTrue(preview.ready(), "崩溃收敛后快照必须可安全回退");
        assertEquals(List.of("app.txt", "cmd_out.txt"), preview.files());
        assertFalse(preview.diffs().isEmpty(), "预览应携带真实 Unified Diff");
        assertTrue(preview.diffs().stream().anyMatch(d -> d.path().equals("app.txt") && d.diff().contains("+v1")));

        RunSnapshotService.RollbackReport report = restarted.rollback("run_crashed");
        assertTrue(report.failed().isEmpty() && report.conflicts().isEmpty());
        assertEquals("v1\n", Files.readString(tracked));
        assertFalse(Files.exists(created));
    }

    @Test
    void checkpointPreviewShowsDiffAndForceRestoreSupportsOneClickUndo(@TempDir Path workDir) throws Exception {
        Path file = workDir.resolve("notes.txt");
        Files.writeString(file, "line-one\n");

        Session session = sessions.createSession("时光机测试", workDir.toString(), null, false);
        String run1 = "run_tt_" + UUID.randomUUID().toString().substring(0, 8);
        EventEnvelope started = sessions.publish(session.id(), run1, new RunStarted("改写 notes.txt"));
        snapshots.saveConversation(run1, List.of(), List.of(), "act", null);
        snapshots.bind(run1, workDir);
        snapshots.beforeWrite(file);
        Files.writeString(file, "line-two-by-agent\n");
        snapshots.afterWrite(file);
        snapshots.finish();
        snapshots.clear();

        // 外部编辑器随后改动了同一文件
        Files.writeString(file, "line-three-manual-edit\n");

        // 1. 预览检查点：暴露冲突、canForce=true 以及真实 Unified Diff
        String previewJson = mvc
            .perform(get("/api/sessions/{id}/checkpoints", session.id()).param("sequence",
                String.valueOf(started.sequence())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.code.ready").value(false))
            .andExpect(jsonPath("$.code.canForce").value(true))
            .andExpect(jsonPath("$.code.conflicts[0]").value("notes.txt"))
            .andExpect(jsonPath("$.code.diffs[0].path").value("notes.txt")).andReturn().getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
        JsonNode previewNode = mapper.readTree(previewJson);
        String patch = previewNode.path("code").path("diffs").get(0).path("diff").asText();
        assertTrue(patch.contains("-line-three-manual-edit") && patch.contains("+line-one"),
            "Diff 应展示从当前磁盘回到检查点的真实行差异：" + patch);
        long revision = previewNode.path("revision").asLong();

        // 2. 默认 force=false 拒绝覆盖外部修改
        mvc.perform(post("/api/sessions/{id}/checkpoints/restore", session.id()).contentType(MediaType.APPLICATION_JSON)
            .content(mapper
                .writeValueAsString(Map.of("sequence", started.sequence(), "mode", "code", "revision", revision))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(false));
        assertEquals("line-three-manual-edit\n", Files.readString(file));

        // 3. 确认 force=true 强制还原，并返回自动创建的 undoToken
        String forcedJson = mvc
            .perform(
                post("/api/sessions/{id}/checkpoints/restore", session.id()).contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsString(
                        Map.of("sequence", started.sequence(), "mode", "code", "revision", revision, "force", true))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(true)).andReturn().getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
        String undoToken = mapper.readTree(forcedJson).path("undoToken").asText();
        assertFalse(undoToken.isBlank(), "强制回退前必须自动创建撤销点");
        assertEquals("line-one\n", Files.readString(file));

        // 4. 一键「撤销本次回退」无损恢复回退前的手工修改
        mvc.perform(post("/api/sessions/{id}/checkpoints/undo-restore", session.id())
            .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("token", undoToken))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(true))
            .andExpect(jsonPath("$.restored[0]").value("notes.txt"));
        assertEquals("line-three-manual-edit\n", Files.readString(file));
    }

    @Test
    void crashSafeResumePreservesPlanModeDeferredToolsJournalGroupAndReadGuard(@TempDir Path workDir) throws Exception {
        Path untouched = workDir.resolve("untouched.txt");
        Path editedAfterCrash = workDir.resolve("edited.txt");
        Files.writeString(untouched, "same content\n");
        Files.writeString(editedAfterCrash, "old content\n");
        Instant checkpointTime = Instant.now();
        Files.setLastModifiedTime(untouched, FileTime.from(checkpointTime.minusSeconds(10)));
        Files.setLastModifiedTime(editedAfterCrash, FileTime.from(checkpointTime.plusSeconds(10)));

        // 1. 验证 ReadGuard 安全预热：只预热检查点之后未变的文件，外部改过的文件绝不跳过重读
        ReadTracker guard = new ReadTracker();
        PathValidator validator = new PathValidator(workDir);
        List<Message> historyWithReads = List.of(Message.user("检查两个文件"),
            Message.assistant("",
                List.of(new ToolCall("c1", "read_file", Map.of("path", "untouched.txt")),
                    new ToolCall("c2", "read_file", Map.of("path", "edited.txt")))),
            Message.tool("c1", "1 | same content"), Message.tool("c2", "1 | old content"));
        preparation.warmReadGuardFromHistory(guard, validator, historyWithReads, checkpointTime);
        Path resolvedUntouched = validator.resolve("untouched.txt");
        Path resolvedEdited = validator.resolve("edited.txt");
        assertTrue(guard.isObserved(resolvedUntouched) && guard.isFresh(resolvedUntouched), "未改动文件应在续跑时直接预热为已观察且新鲜");
        assertFalse(guard.isObserved(resolvedEdited), "检查点之后被外部改动过的文件必须保持未观察以防盲写");

        // 2. 验证 plan 模式 + deferredTools + journalGroupId 落库与重启后 /continue 恢复
        Session session = sessions.createSession("Plan 续跑测试", workDir.toString(), null, false);
        String originalRunId = "run_plan_orig_" + UUID.randomUUID().toString().substring(0, 8);
        conversations.save(session.id(), List.of(Message.user("仅分析架构，不要改文件")));
        runStates.begin(session.id(), originalRunId, workDir.toString(), RunCheckpoint.MODE_PLAN, null, originalRunId,
            List.of("office"));
        runStates.finish(session.id(), originalRunId, RunCheckpoint.STATUS_INTERRUPTED);
        // 模拟服务重启：清空内存里的延迟工具缓存
        deferredTools.forget(session.id());

        // 预先在幂等账本中以 originalRunId 记一笔写调用，验证重启续跑共用 journalGroupId 可命中重放
        ToolCallJournal journal = journals.forWorkspace(session.id(), workDir);
        ToolCall writeCall =
            new ToolCall("call_w1", "edit_file", Map.of("path", "untouched.txt", "old", "a", "new", "b"));
        journal.record(originalRunId, writeCall, "已修改 untouched.txt", List.of("untouched.txt"), List.of(), true);

        CopyOnWriteArrayList<List<ToolDefinition>> observedTools = new CopyOnWriteArrayList<>();
        model.use((messages, tools) -> {
            observedTools.add(tools);
            return new ModelResponse("已按只读规划模式继续完成分析。", List.of(), null, null);
        });

        String continueJson = mvc.perform(post("/api/sessions/{id}/continue", session.id())).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String resumedRunId = mapper.readTree(continueJson).path("runId").asText();
        awaitIdle(session.id());

        assertFalse(observedTools.isEmpty());
        List<String> toolNames = observedTools.getFirst().stream().map(ToolDefinition::name).toList();
        assertFalse(toolNames.contains("edit_file"), "Plan 模式续跑严禁静默提权暴露写工具：" + toolNames);
        assertFalse(toolNames.contains("create_file"), "Plan 模式续跑严禁暴露建文件工具：" + toolNames);

        RunCheckpoint resumedCheckpoint = runStates.checkpoint(resumedRunId).orElseThrow();
        assertTrue(resumedCheckpoint.isPlanMode(), "续跑检查点必须保留 plan 模式");
        assertEquals(originalRunId, resumedCheckpoint.journalGroupId(), "续跑检查点必须沿用原 journalGroupId");
        // 用续跑检查点的 journalGroupId 查询幂等账本：文件未变应命中重放；文件被改后不再重放
        assertTrue(journal.replay(resumedCheckpoint.journalGroupId(), writeCall).isPresent(),
            "跨重启同 journalGroupId 且文件未变时幂等账本必须命中");
        Files.writeString(untouched, "changed externally\n");
        assertTrue(journal.replay(resumedCheckpoint.journalGroupId(), writeCall).isEmpty(), "文件被外部修改后幂等账本不得盲目重放");
    }

    @Test
    void resendAfterCompactionRestoresExactCheckpointAndOptionallyRollsBackCode(@TempDir Path workDir)
        throws Exception {
        Path target = workDir.resolve("feature.txt");
        Files.writeString(target, "v0\n");

        Session session = sessions.createSession("压缩重发测试", workDir.toString(), null, false);
        // 构造两轮历史：第 1 轮把 feature.txt 改为 v1，第 2 轮把 feature.txt 改为 v2
        String run1 = "run_cmp_1_" + UUID.randomUUID().toString().substring(0, 8);
        sessions.publish(session.id(), run1, new RunStarted("第一轮需求"));
        snapshots.saveConversation(run1, List.of(), List.of(), "act", null);
        snapshots.bind(run1, workDir);
        snapshots.beforeWrite(target);
        Files.writeString(target, "v1\n");
        snapshots.afterWrite(target);
        snapshots.finish();
        snapshots.clear();

        String run2 = "run_cmp_2_" + UUID.randomUUID().toString().substring(0, 8);
        EventEnvelope turn2Start = sessions.publish(session.id(), run2, new RunStarted("第二轮原始需求"));
        List<Message> beforeTurn2 = List.of(Message.user("第一轮需求"), Message.assistant("第一轮已完成 v1", List.of()));
        snapshots.saveConversation(run2, beforeTurn2, List.of(), "act", null);
        snapshots.bind(run2, workDir);
        snapshots.beforeWrite(target);
        Files.writeString(target, "v2\n");
        snapshots.afterWrite(target);
        snapshots.finish();
        snapshots.clear();

        // 模拟上下文压缩把「第二轮原始需求」折叠成了摘要（旧的字符串匹配方式会彻底失效！）
        conversations.save(session.id(), List.of(Message.user("[摘要] 早期两轮对话已压缩，原文已折叠")));

        CopyOnWriteArrayList<List<Message>> seenRequests = new CopyOnWriteArrayList<>();
        model.use((messages, tools) -> {
            seenRequests.add(messages);
            return new ModelResponse("已基于精确检查点重新执行。", List.of(), null, null);
        });

        mvc.perform(post("/api/sessions/{id}/resend", session.id()).contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(
                Map.of("sequence", turn2Start.sequence(), "content", "第二轮修改后需求", "rollbackCode", true))))
            .andExpect(status().isOk());
        awaitIdle(session.id());

        assertEquals("v1\n", Files.readString(target), "resend 开启 rollbackCode 后应先将代码精确回退到第二轮之前");
        assertFalse(seenRequests.isEmpty());
        List<String> contents =
            seenRequests.getFirst().stream().map(m -> m.content() == null ? "" : m.content()).toList();
        assertTrue(contents.stream().anyMatch(text -> text.contains("第一轮已完成 v1")),
            "压缩后 resend 应按 ConversationCheckpoint 精确恢复第一轮记忆：" + contents);
        assertTrue(contents.stream().noneMatch(text -> text.contains("早期两轮对话已压缩")),
            "压缩后的旧摘要不应残留在回退后的重发上下文中：" + contents);
        assertTrue(contents.stream().anyMatch(text -> text.contains("第二轮修改后需求")));
    }

    @Test
    void regenerateReplacesPreviousTurnEventsWithoutDuplicateUserMessage(@TempDir Path workDir) throws Exception {
        Session session = sessions.createSession("重新生成测试", workDir.toString(), null, false);
        String run1 = "run_regen_1_" + UUID.randomUUID().toString().substring(0, 8);
        sessions.publish(session.id(), run1, new RunStarted("请总结模块结构"));
        snapshots.saveConversation(run1, List.of(), List.of(), "act", null);
        conversations.save(session.id(), List.of(Message.user("请总结模块结构"), Message.assistant("旧版回答", List.of())));

        model.use((messages, tools) -> new ModelResponse("新版重新生成回答", List.of(), null, null));

        mvc.perform(
            post("/api/sessions/{id}/regenerate", session.id()).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isOk());
        awaitIdle(session.id());

        long startedCount =
            sessions.events(session.id()).stream().filter(e -> e.payload() instanceof RunStarted).count();
        assertEquals(1L, startedCount, "重新生成后事件流不应残留重复的旧用户 RunStarted 气泡");
    }

    private void awaitIdle(String sessionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (runStarter.activeRun(sessionId).isEmpty()) {
                return;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("等待会话空闲超时: " + sessionId);
    }

    private static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process process = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output;
    }
}
