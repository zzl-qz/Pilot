package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.MockMakers.SUBCLASS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.RunStarted;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.session.repository.memory.InMemoryPlanRepository;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.file.CreateFileTool;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.observability.RunMetrics;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.QueuedMessageRepository;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.validation.ValidationReason;
import com.pilot.server.validation.ValidationSnapshot;
import com.pilot.server.validation.ValidationStatusService;
import com.pilot.server.work.products.WorkProductService;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 验证真实运行链路中 {@code run_command} 与 {@code publish_artifact} 的证据关联诚实性：
 * 1) 未校验直接发布仍为 UNVERIFIED；2) 真实通过静态检查后发布为 VERIFIED；3) 修改文件后旧检查自然变 STALE。
 */
class ArtifactVerificationRunTest {
    @TempDir
    Path temp;

    @Test
    void unverifiedHtmlPublishRemainsHonestWithoutChecks() throws Exception {
        AtomicInteger step = new AtomicInteger();
        ModelClient model = (messages, tools) -> switch (step.getAndIncrement()) {
            case 0 -> new ModelResponse("", List.of(new ToolCall("c1", "create_file", Map.of("path", "docs/canvas.html",
                "content", "<!doctype html><html><body><canvas></canvas></body></html>"))));
            case 1 ->
                new ModelResponse("", List.of(new ToolCall("p1", "run_command", Map.of("command", "node --version"))));
            case 2 -> new ModelResponse("", List
                .of(new ToolCall("pub1", "publish_artifact", Map.of("path", "docs/canvas.html", "title", "未校验画布"))));
            default -> new ModelResponse("已生成未校验画布。", List.of());
        };
        try (Fixture f = new Fixture(temp, model)) {
            f.run("生成画布");
            var products = f.products.list(f.sessionId);
            assertEquals(1, products.size());
            assertEquals(ValidationSnapshot.UNVERIFIED, products.getFirst().verification().status());
            assertEquals(ValidationReason.NO_EVIDENCE, products.getFirst().verification().code());

            JsonNode toolResult = f.publishedToolJson("pub1");
            assertEquals(ValidationSnapshot.UNVERIFIED, toolResult.get("verification").get("status").asString());
        }
    }

    @Test
    void passingStaticNodeCheckVerifiesPublishedHtmlAndBecomesStaleOnLaterEdit() throws Exception {
        String htmlV1 = "<!doctype html><html><body><canvas id=\"c\"></canvas>"
            + "<script>const n = 42; console.log(n);</script></body></html>";
        String verifyCmd = "node -e \"const fs=require('fs'); const h=fs.readFileSync('docs/canvas.html','utf8'); "
            + "const m=h.match(/<script>([\\\\s\\\\S]*?)<\\\\/script>/); if(!m) process.exit(1); new Function(m[1]);\"";
        AtomicInteger step = new AtomicInteger();
        ModelClient model = (messages, tools) -> switch (step.getAndIncrement()) {
            case 0 -> new ModelResponse("",
                List.of(new ToolCall("c1", "create_file", Map.of("path", "docs/canvas.html", "content", htmlV1))));
            case 1 -> new ModelResponse("", List.of(new ToolCall("chk1", "run_command", Map.of("command", verifyCmd))));
            case 2 -> new ModelResponse("", List
                .of(new ToolCall("pub1", "publish_artifact", Map.of("path", "docs/canvas.html", "title", "架构交互画布"))));
            default -> new ModelResponse("已完成静态校验并发布成果。", List.of());
        };
        try (Fixture f = new Fixture(temp, model)) {
            f.run("执行静态校验后发布画布");
            JsonNode toolResult = f.publishedToolJson("pub1");
            assertEquals(ValidationSnapshot.VERIFIED, toolResult.get("verification").get("status").asString(),
                "run_command 真实校验通过后，同轮随后调用 publish_artifact 应立即返回 VERIFIED：" + toolResult);
            assertFalse(toolResult.get("verification").get("evidenceId").asString().isBlank());
            assertFalse(toolResult.get("verification").get("recordedAt").asString().isBlank());

            var listed = f.products.list(f.sessionId);
            assertEquals(1, listed.size());
            assertEquals(ValidationSnapshot.VERIFIED, listed.getFirst().verification().status());
            assertFalse(listed.getFirst().verification().evidenceId().isBlank());
            assertEquals(1, f.validations.recent(f.sessionId).size());
            assertTrue(f.validations.recent(f.sessionId).getFirst().checks().getFirst().contains("exit 0"));

            // 修改工作区原文件后，成果验证结论应自然退化为 STALE
            Files.writeString(f.workspace.resolve("docs/canvas.html"), htmlV1.replace("42", "99"));
            var stale = f.products.get(f.sessionId, listed.getFirst().id());
            assertEquals(ValidationSnapshot.STALE, stale.verification().status());
            assertEquals(ValidationReason.STALE_CANDIDATE, stale.verification().code());
        }
    }

    @Test
    void editAfterCheckMarksArtifactStaleBeforeAndAfterRunCompletion() throws Exception {
        String htmlV1 = "<!doctype html><html><body><script>const x = 1;</script></body></html>";
        String htmlV2 = "<!doctype html><html><body><script>const x = 2;</script></body></html>";
        String verifyCmd = "node -e \"const fs=require('fs'); const h=fs.readFileSync('docs/canvas.html','utf8'); "
            + "if(!h.includes('</html>')) process.exit(1);\"";
        AtomicInteger step = new AtomicInteger();
        ModelClient model = (messages, tools) -> switch (step.getAndIncrement()) {
            case 0 -> new ModelResponse("",
                List.of(new ToolCall("c1", "create_file", Map.of("path", "docs/canvas.html", "content", htmlV1))));
            case 1 -> new ModelResponse("", List.of(new ToolCall("chk1", "run_command", Map.of("command", verifyCmd))));
            case 2 -> new ModelResponse("", List.of(new ToolCall("e1", "edit_file",
                Map.of("path", "docs/canvas.html", "old_string", "const x = 1;", "new_string", "const x = 2;"))));
            case 3 -> new ModelResponse("", List
                .of(new ToolCall("pub1", "publish_artifact", Map.of("path", "docs/canvas.html", "title", "先改后未重检画布"))));
            default -> new ModelResponse("已修改并发布。", List.of());
        };
        try (Fixture f = new Fixture(temp, model)) {
            f.run("检查后又改文件再发布");
            JsonNode toolResult = f.publishedToolJson("pub1");
            assertEquals(ValidationSnapshot.STALE, toolResult.get("verification").get("status").asString(),
                "校验后再次修改文件却未重检，publish_artifact 必须诚实报告 STALE");

            var listed = f.products.list(f.sessionId);
            assertEquals(1, listed.size());
            assertEquals(htmlV2, f.products.preview(listed.getFirst()).text());
            assertEquals(ValidationSnapshot.STALE, listed.getFirst().verification().status(),
                "运行收尾也不得用早于修改的旧通过记录洗白成 VERIFIED");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Path workspace;
        final ObjectMapper mapper = JsonMapper.builder().build();
        final SessionService sessions = new SessionService();
        final InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        final InMemoryPlanRepository plans = new InMemoryPlanRepository();
        final CommandTaskManager commandTasks;
        final ValidationLedger validations;
        final WorkProductService products;
        final AgentRunService service;
        final String sessionId;
        final BlockingQueue<String> finished = new LinkedBlockingQueue<>();

        Fixture(Path root, ModelClient model) throws Exception {
            this.workspace = Files.createDirectories(root.resolve("ws")).toRealPath();
            Path dataPath = Files.createDirectories(root.resolve("data"));
            PilotDataDir dataDir = new PilotDataDir(dataPath.toString());
            AgentProperties props =
                new AgentProperties(workspace.toString(), PermissionMode.AUTO, 10, 3, 5, 300, 1, 60_000, false);
            this.commandTasks = new CommandTaskManager(dataDir.file("commands"), mapper);
            this.validations = new ValidationLedger(dataDir, mapper);
            WorkspaceToolFactory factory = mock(WorkspaceToolFactory.class, withSettings().mockMaker(SUBCLASS));
            when(factory.resolve(anyString())).thenReturn(workspace);
            when(factory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
            RunSnapshotService snapshots = new RunSnapshotService(mapper, dataDir);
            ReadTracker readTracker = new ReadTracker();
            when(factory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(inv -> {
                PathValidator validator = new PathValidator(workspace);
                ToolRegistry reg = new ToolRegistry();
                reg.register(new ReadFileTool(validator, readTracker));
                reg.register(new CreateFileTool(validator, snapshots, readTracker));
                reg.register(new EditFileTool(validator, snapshots, readTracker));
                return reg;
            });
            AutomationStore automationStore = new AutomationStore(new SqliteStore(root.resolve("state.db")));
            this.products = new WorkProductService(automationStore, mapper, sessions, conversations, factory,
                new ValidationStatusService(validations), dataDir);
            this.sessionId = sessions.createSession("画布验证测试", workspace.toString()).id();
            TaskControlService taskControls = new TaskControlService(mapper, dataDir);
            SkillService skills = new SkillService(new SkillProperties(false, null), props, dataDir);
            AgentRunPreparation preparation = new AgentRunPreparation(sessions, factory, props, taskControls,
                commandTasks, snapshots, plans, mapper, skills);
            preparation.setWorkProducts(products, null);
            RunMetrics metrics = new RunMetrics() {
                @Override
                public void recordRun(String status, long durationMs) {
                    super.recordRun(status, durationMs);
                    finished.add(status);
                }
            };
            this.service = new AgentRunService(sessions, model, factory, new PolicyPermissionGate(PermissionMode.AUTO),
                ApprovalBroker.denyAll(), props,
                new ModelSettings(new ModelProperties("", "http://localhost", "test", List.of()),
                    new InMemorySettingsStore()),
                snapshots, new RunRegistry(), RunRepository.noop(), conversations, plans, mapper, dataDir,
                new QueuedMessageRepository(), metrics, taskControls, commandTasks, preparation,
                new DeferredToolRegistry(), null, null, validations);
        }

        void run(String prompt) throws InterruptedException {
            String runId = service.claimRun(sessionId).orElseThrow();
            sessions.publish(sessionId, runId, new RunStarted(prompt));
            service.start(sessionId, runId, prompt);
            assertEquals("COMPLETED", finished.poll(10, TimeUnit.SECONDS));
        }

        JsonNode publishedToolJson(String callId) {
            return conversations.load(sessionId).stream()
                .filter(m -> "tool".equals(m.role()) && callId.equals(m.toolCallId())).findFirst()
                .map(m -> mapper.readTree(m.content().lines().findFirst().orElseThrow())).orElseThrow();
        }

        @Override
        public void close() {
            service.shutdown();
            commandTasks.close();
        }
    }
}
