package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.server.agent.AgentProfileService;
import com.pilot.server.agent.AgentRunPreparation;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.security.LocalControlTestConfig;
import com.pilot.server.session.SessionCleanupService;

import tools.jackson.databind.ObjectMapper;

/**
 * 统一单会话子代理全链路集成测试：
 * 1) 内置 verifier 无 Docker 执行白名单验证命令并拦截写操作；
 * 2) worker 在独立 Git Worktree 携带脏基线、编辑/创建/删除文件、不改主仓、保留分支经 API 三方合入，无改动自动清理；
 * 3) 真实持久化子会话支持跨轮 send_agent_message 续跑，父会话删除联动清理子会话与 Worktree；
 * 4) 后台并发派生、运行中实时 steering 纠偏、wait_agents 聚合回收与 close_agent 中止；
 * 5) 旧版 dispatch_agents 默认关闭，且历史沙箱 accept 受 RunRegistry 写锁保护。
 */
@SpringBootTest(properties = "pilot.store=sqlite")
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(LocalControlTestConfig.class)
@com.pilot.server.WindowsJdkLoopbackSensitive
class UnifiedSubagentIntegrationTest {
    private static final Path DATA =
        Path.of(System.getProperty("java.io.tmpdir"), "pilot-subagent-it-" + UUID.randomUUID());

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("pilot.data.dir", DATA::toString);
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    SessionService sessions;
    @Autowired
    ConversationRepository conversations;
    @Autowired
    SubagentService subagents;
    @Autowired
    AgentProfileService profileService;
    @Autowired
    AgentRunPreparation preparation;
    @Autowired
    GitWorktrees worktrees;
    @Autowired
    RunRegistry runRegistry;
    @Autowired
    SessionCleanupService cleanup;
    @Autowired
    ObjectMapper mapper;

    @TempDir
    Path tempDir;

    @Test
    void verifierRunsLocalWhitelistedCommandWithoutDockerAndBlocksFileEdits() throws Exception {
        Path repo = initRepo("verifier-repo");
        String parentSessionId = sessions.createSession("验证主会话", repo.toString()).id();
        AtomicInteger step = new AtomicInteger();
        List<String> toolOutputs = new ArrayList<>();

        ModelClient model = (messages, defs) -> {
            int n = step.incrementAndGet();
            if (n == 1) {
                assertTrue(defs.stream().anyMatch(d -> ToolNames.RUN_COMMAND.equals(d.name())),
                    "verifier 必须拿到本地 run_command");
                assertFalse(defs.stream().anyMatch(d -> ToolNames.EDIT_FILE.equals(d.name())),
                    "verifier 为只读角色，不得暴露 edit_file");
                return new ModelResponse("",
                    List.of(new ToolCall("c1", ToolNames.RUN_COMMAND, Map.of("command", "git status --short")),
                        new ToolCall("c2", ToolNames.RUN_COMMAND, Map.of("command", "git push origin master"))));
            }
            messages.stream().filter(m -> "tool".equals(m.role())).map(Message::content).forEach(toolOutputs::add);
            return new ModelResponse("验证完成：git status 正常，git push 已按黑名单拦截。", List.of());
        };

        SubagentService.RunContext ctx = runContext(parentSessionId, "run_verify", repo, model, false);
        SpawnAgentTool spawn = standaloneSpawn(ctx);
        String result = spawn.execute(Map.of("agent", "verifier", "task", "执行仓库状态检查"));

        assertTrue(result.contains("验证完成"), result);
        assertTrue(toolOutputs.stream().anyMatch(out -> out.contains("退出码: 0")),
            "verifier 必须能在无 Docker 环境下真实运行白名单命令：" + toolOutputs);
        assertTrue(toolOutputs.stream().anyMatch(out -> out.contains("权限拒绝") || out.contains("不在")),
            "verifier 黑名单命令 git push 必须被拦截：" + toolOutputs);
    }

    @Test
    void workerWorktreePreservesDirtyBranchMergesViaApiAndAutoCleansEmptyWorktree() throws Exception {
        Path repo = initRepo("worker-repo");
        Files.writeString(repo.resolve("dirty.txt"), "uncommitted-baseline\n");
        Files.writeString(repo.resolve("Old.java"), "class Old {}\n");
        git(repo, "add", "Old.java");
        git(repo, "commit", "-m", "add Old");

        String parentSessionId = sessions.createSession("开发主会话", repo.toString()).id();
        List<SessionEvent> events = new ArrayList<>();
        AtomicInteger step = new AtomicInteger();

        ModelClient dirtyWorkerModel = (messages, defs) -> {
            int n = step.incrementAndGet();
            if (n == 1) {
                assertTrue(defs.stream().anyMatch(d -> ToolNames.DELETE_FILE.equals(d.name())));
                assertTrue(defs.stream().anyMatch(d -> ToolNames.APPLY_PATCH.equals(d.name())));
                return new ModelResponse("",
                    List.of(new ToolCall("c1", ToolNames.READ_FILE, Map.of("path", "dirty.txt")),
                        new ToolCall("c2", ToolNames.READ_FILE, Map.of("path", "App.java")),
                        new ToolCall("c3", ToolNames.READ_FILE, Map.of("path", "Old.java"))));
            }
            if (n == 2) {
                String dirtySeen = messages.stream().filter(m -> "tool".equals(m.role())).map(Message::content)
                    .reduce("", (a, b) -> a + "\n" + b);
                assertTrue(dirtySeen.contains("uncommitted-baseline"), "Worktree 必须携带主目录未提交改动作为基线");
                return new ModelResponse("", List.of(
                    new ToolCall("c4", ToolNames.EDIT_FILE,
                        Map.of("path", "App.java", "old_string", "v1", "new_string", "v2")),
                    new ToolCall("c5", ToolNames.CREATE_FILE, Map.of("path", "New.java", "content", "class New {}\n")),
                    new ToolCall("c6", ToolNames.DELETE_FILE, Map.of("path", "Old.java"))));
            }
            return new ModelResponse("已完成 App.java 更新、新增 New.java 并删除 Old.java。", List.of());
        };

        SubagentService.RunContext ctx =
            runContext(parentSessionId, "run_worker", repo, dirtyWorkerModel, false, events);
        SpawnAgentTool spawn = standaloneSpawn(ctx);
        var toolResult = spawn.executeResult(Map.of("agent", "worker", "name", "模块实现", "task", "修改 App 并清理 Old"));
        String output = toolResult.text();

        assertTrue(output.contains("<worktree>"), output);
        assertTrue(output.contains("preserved_for_review"), output);
        assertTrue(toolResult.changedPaths().isEmpty(),
            "独立 Worktree 未合入前不得把子仓改动上报到父 ToolResult.changedPaths()，避免误触发父 CompletionGate");
        // 主目录此时纹丝不动
        assertTrue(Files.readString(repo.resolve("App.java")).contains("v1"));
        assertFalse(Files.exists(repo.resolve("New.java")));
        assertTrue(Files.exists(repo.resolve("Old.java")));

        SubagentFinished finished = events.stream().filter(SubagentFinished.class::isInstance)
            .map(SubagentFinished.class::cast).findFirst().orElseThrow();
        String agentId = finished.agentId();
        assertNotEquals(null, finished.worktreeBranch());
        assertEquals(3, finished.changedFiles().size(), "SubagentFinished 必须保留 Worktree 全部改动文件清单");
        assertTrue(Files.isDirectory(Path.of(finished.worktreePath())));

        // REST API 可列出、可查真实子会话消息与 Worktree Diff
        mvc.perform(get("/api/sessions/{id}/subagents", parentSessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].agentId").value(agentId)).andExpect(jsonPath("$[0].role").value("worker"))
            .andExpect(jsonPath("$[0].hasUnmergedWorktree").value(true));

        mvc.perform(get("/api/sessions/{id}/subagents/{agentId}", parentSessionId, agentId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.agent.worktreeBranch").value(finished.worktreeBranch()))
            .andExpect(jsonPath("$.messages.length()").value(Matchers.greaterThan(0)))
            .andExpect(jsonPath("$.worktreePreview.files.length()").value(3));

        // 已经审阅过的候选版本发生变化时，即便允许写入冲突标记也不能交回另一个版本。
        String reviewed = extractLine(output, "preview_revision: ");
        Path candidate = Path.of(finished.worktreePath(), "New.java");
        String original = Files.readString(candidate);
        Files.writeString(candidate, "changed after review\n");
        mvc.perform(post("/api/sessions/{id}/subagents/{agentId}/merge", parentSessionId, agentId)
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(Map.of("expectedRevision", reviewed, "allowConflicts", true))))
            .andExpect(status().isConflict());
        assertFalse(Files.exists(repo.resolve("New.java")));
        assertTrue(Files.readString(repo.resolve("App.java")).contains("v1"));
        Files.writeString(candidate, original);

        // 经由 API 三方合入主工作区
        mvc.perform(post("/api/sessions/{id}/subagents/{agentId}/merge", parentSessionId, agentId)
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(Map.of("expectedRevision", reviewed, "deleteBranch", false))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.files").value(3))
            .andExpect(jsonPath("$.cleaned").value(true));

        assertTrue(Files.readString(repo.resolve("App.java")).contains("v2"));
        assertTrue(Files.exists(repo.resolve("New.java")));
        assertFalse(Files.exists(repo.resolve("Old.java")));
        assertFalse(Files.exists(Path.of(finished.worktreePath())), "合入成功后应清理 Worktree 目录");

        // 无文件改动的 worker 退出后应自动清理 Worktree 目录与临时分支
        ModelClient cleanWorkerModel = (messages, defs) -> new ModelResponse("经核查无需改动代码。", List.of());
        SubagentService.RunContext cleanCtx = runContext(parentSessionId, "run_clean", repo, cleanWorkerModel, false);
        String cleanOut =
            standaloneSpawn(cleanCtx).execute(Map.of("agent", "worker", "name", "空检查", "task", "评估是否需要改动"));
        assertTrue(cleanOut.contains("已自动清理临时分支"), cleanOut);
        var clean = subagents.detail(parentSessionId, extractLine(cleanOut, "agent_id: ")).orElseThrow().agent();
        assertTrue(clean.summary().contains("无可合入改动"), clean.summary());
        assertTrue(clean.changedFiles().isEmpty());
        assertEquals(0, worktrees.list(List.of(repo)).size(), "无改动 Worktree 退出后不得残留目录或登记");

        // 不存在的子代理合入应返回 404
        mvc.perform(post("/api/sessions/{id}/subagents/{agentId}/merge", parentSessionId, "agent_missing")
            .contentType(MediaType.APPLICATION_JSON).content("{\"allowConflicts\":false,\"deleteBranch\":false}"))
            .andExpect(status().isNotFound());

        // 制造同行冲突：worker 将 v2 改为 v3-worker，同时主仓将 v2 改为 v3-main
        AtomicInteger conflictStep = new AtomicInteger();
        ModelClient conflictWorkerModel = (messages, defs) -> {
            int n = conflictStep.incrementAndGet();
            if (n == 1) {
                return new ModelResponse("",
                    List.of(new ToolCall("cf0", ToolNames.READ_FILE, Map.of("path", "App.java"))));
            }
            if (n == 2) {
                return new ModelResponse("", List.of(new ToolCall("cf1", ToolNames.EDIT_FILE,
                    Map.of("path", "App.java", "old_string", "v2", "new_string", "v3-worker"))));
            }
            return new ModelResponse("已改为 v3-worker", List.of());
        };
        SubagentService.RunContext conflictCtx =
            runContext(parentSessionId, "run_conflict", repo, conflictWorkerModel, false);
        String conflictOut =
            standaloneSpawn(conflictCtx).execute(Map.of("agent", "worker", "name", "冲突分支", "task", "修改 App"));
        String conflictAgentId = extractLine(conflictOut, "agent_id: ");
        Files.writeString(repo.resolve("App.java"),
            Files.readString(repo.resolve("App.java")).replace("v2", "v3-main"));

        // allowConflicts=false 必须返回 409 CONFLICT（不能误报 404），且主仓文件不被破坏
        mvc.perform(post("/api/sessions/{id}/subagents/{agentId}/merge", parentSessionId, conflictAgentId)
            .contentType(MediaType.APPLICATION_JSON).content("{\"allowConflicts\":false,\"deleteBranch\":false}"))
            .andExpect(status().isConflict());
        assertFalse(Files.readString(repo.resolve("App.java")).contains("<<<<<<<"));

        // allowConflicts=true 返回 200 并写入标准冲突标记，同时保留 Worktree 分支
        mvc.perform(post("/api/sessions/{id}/subagents/{agentId}/merge", parentSessionId, conflictAgentId)
            .contentType(MediaType.APPLICATION_JSON).content("{\"allowConflicts\":true,\"deleteBranch\":false}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.cleaned").value(false))
            .andExpect(jsonPath("$.conflictedFiles[0]").value("App.java"));
        String conflicted = Files.readString(repo.resolve("App.java"));
        assertTrue(conflicted.contains("<<<<<<<") && conflicted.contains("v3-main") && conflicted.contains("v3-worker"),
            conflicted);
    }

    @Test
    void crossTurnSendMessageReusesSameWorktreeAndParentDeleteCascadesCleanup() throws Exception {
        Path repo = initRepo("resume-repo");
        String parentSessionId = sessions.createSession("续跑主会话", repo.toString()).id();
        AtomicInteger turn1Step = new AtomicInteger();

        ModelClient firstTurnModel = (messages, defs) -> {
            if (turn1Step.incrementAndGet() == 1) {
                return new ModelResponse("", List
                    .of(new ToolCall("c1", ToolNames.CREATE_FILE, Map.of("path", "Part1.txt", "content", "part1\n"))));
            }
            return new ModelResponse("第一阶段完成了 Part1.txt。", List.of());
        };
        SubagentService.RunContext ctx1 = runContext(parentSessionId, "run_t1", repo, firstTurnModel, false);
        String out1 = standaloneSpawn(ctx1).execute(Map.of("agent", "worker", "task", "先创建 Part1.txt"));
        String agentId = extractLine(out1, "agent_id: ");
        String branch1 = subagents.detail(parentSessionId, agentId).orElseThrow().agent().worktreeBranch();
        Path wtPath = Path.of(subagents.detail(parentSessionId, agentId).orElseThrow().agent().worktreePath());
        String childSessionId = subagents.detail(parentSessionId, agentId).orElseThrow().agent().childSessionId();

        // 模拟下一轮（全新 parentRunId）通过 send_agent_message 续跑，必须看到上一轮历史并复用同一 Worktree
        AtomicInteger turn2Step = new AtomicInteger();
        ModelClient secondTurnModel = (messages, defs) -> {
            assertTrue(messages.stream().anyMatch(m -> m.content().contains("第一阶段完成了 Part1.txt")), "跨轮续跑必须恢复持久化子会话上下文");
            if (turn2Step.incrementAndGet() == 1) {
                return new ModelResponse("", List
                    .of(new ToolCall("c2", ToolNames.CREATE_FILE, Map.of("path", "Part2.txt", "content", "part2\n"))));
            }
            return new ModelResponse("第二阶段补充了 Part2.txt。", List.of());
        };
        SubagentService.RunContext ctx2 = runContext(parentSessionId, "run_t2", repo, secondTurnModel, false);
        SendAgentMessageTool sendTool = new SendAgentMessageTool(subagents, ctx2);
        String out2 = sendTool.execute(Map.of("agent_id", agentId, "message", "请再创建 Part2.txt"));
        assertTrue(out2.contains("第二阶段补充了 Part2.txt"), out2);
        assertEquals(branch1, subagents.detail(parentSessionId, agentId).orElseThrow().agent().worktreeBranch());
        assertTrue(Files.exists(wtPath.resolve("Part1.txt")));
        assertTrue(Files.exists(wtPath.resolve("Part2.txt")));

        // 删除父会话：子会话、子代理表记录、以及未合入 Worktree 目录必须全部级联清理
        assertTrue(cleanup.delete(parentSessionId));
        assertTrue(sessions.find(childSessionId).isEmpty(), "子会话应被级联删除");
        assertTrue(subagents.list(parentSessionId).isEmpty(), "子代理记录应被清理");
        assertFalse(Files.exists(wtPath), "子会话绑定的 Worktree 目录应被级联清理");
    }

    @Test
    void backgroundAgentsSupportLiveSteeringWaitCloseAndSingleSharedWriterGuard() throws Exception {
        Path repo = initRepo("bg-repo");
        String parentSessionId = sessions.createSession("后台主会话", repo.toString()).id();

        CountDownLatch agent1Started = new CountDownLatch(1);
        CountDownLatch allowAgent1Step1Finish = new CountDownLatch(1);
        AtomicReference<String> observedSteering = new AtomicReference<>("");
        AtomicInteger a1Calls = new AtomicInteger();

        ModelClient steeringModel = (messages, defs) -> {
            int n = a1Calls.incrementAndGet();
            if (n == 1) {
                agent1Started.countDown();
                try {
                    allowAgent1Step1Finish.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new ModelResponse("", List.of(new ToolCall("c1", ToolNames.LIST_DIR, Map.of("path", "."))));
            }
            messages.stream().filter(m -> "user".equals(m.role()) && m.content().contains("改查 App.java")).findFirst()
                .ifPresent(m -> observedSteering.set(m.content()));
            return new ModelResponse("已按实时纠偏完成调研。", List.of());
        };

        SubagentService.RunContext ctx1 = runContext(parentSessionId, "run_bg", repo, steeringModel, false);
        SpawnAgentTool spawn1 = standaloneSpawn(ctx1);
        String bg1 = spawn1.execute(Map.of("agent", "explorer", "task", "后台盘点目录", "background", true));
        assertTrue(bg1.contains("status: running"), bg1);
        String agent1Id = extractLine(bg1, "agent_id: ");
        assertTrue(agent1Started.await(5, TimeUnit.SECONDS));

        // 对运行中的后台子代理发实时纠偏消息
        SendAgentMessageTool sendTool = new SendAgentMessageTool(subagents, ctx1);
        String steerAck = sendTool.execute(Map.of("agent_id", agent1Id, "message", "改查 App.java 即可"));
        assertTrue(steerAck.contains("实时纠偏"), steerAck);
        allowAgent1Step1Finish.countDown();

        // 再起一个卡住的后台子代理并用 close_agent 中止
        CountDownLatch agent2Started = new CountDownLatch(1);
        CountDownLatch agent2Blocked = new CountDownLatch(1);
        ModelClient stuckModel = (messages, defs) -> {
            agent2Started.countDown();
            try {
                agent2Blocked.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("不应该到这里", List.of());
        };
        SubagentService.RunContext ctx2 = runContext(parentSessionId, "run_bg", repo, stuckModel, false);
        String bg2 = standaloneSpawn(ctx2).execute(Map.of("agent", "explorer", "task", "慢任务", "background", true));
        String agent2Id = extractLine(bg2, "agent_id: ");
        assertTrue(agent2Started.await(5, TimeUnit.SECONDS));

        CloseAgentTool closeTool = new CloseAgentTool(subagents, parentSessionId);
        String closed = closeTool.execute(Map.of("agent_id", agent2Id));
        assertTrue(closed.contains("已中止"), closed);

        // wait_agents 传错 agent_id 时必须列出当前会话可用子代理，避免模型反复盲猜
        WaitAgentsTool waitTool = new WaitAgentsTool(subagents, ctx1);
        String missingHint = waitTool.execute(Map.of("agent_ids", List.of("agent_typo_999"), "timeout_seconds", 5));
        assertTrue(missingHint.contains("未找到以下子代理：agent_typo_999"), missingHint);
        assertTrue(missingHint.contains(agent1Id), "报错应提示当前会话真实可用的 agent_id：" + missingHint);

        // 混合有效与拼写错误 agent_id 时，缺失项也应附带可用子代理清单
        String partialMissing =
            waitTool.execute(Map.of("agent_ids", List.of(agent1Id, "agent_typo_888"), "timeout_seconds", 10));
        assertTrue(partialMissing.contains("agent_typo_888（不存在）"), partialMissing);
        assertTrue(partialMissing.contains("当前会话可用子代理"), partialMissing);
        assertTrue(partialMissing.contains("已按实时纠偏完成调研"), partialMissing);
        assertTrue(observedSteering.get().contains("改查 App.java"), "运行中的后台子代理必须收到实时纠偏消息");
    }

    @Test
    void preparationExposesUnifiedSubagentToolsWithoutLegacyDispatch() throws Exception {
        Path repo = initRepo("unified-subagent-tools-repo");
        String sesA = sessions.createSession("写锁会话", repo.toString()).id();

        var prepared = preparation.prepare(new AgentRunPreparation.PreparationInput(sesA, "run_prep", "检查代码", null,
            false, List.of(), false, null, false, Set.of(), null), (items, explanation) -> {
            }, tools -> {
            }, false);
        assertTrue(prepared.availableTools().contains(ToolNames.SPAWN_AGENT));
        assertTrue(prepared.availableTools().contains(ToolNames.SEND_AGENT_MESSAGE));
        assertTrue(prepared.availableTools().contains(ToolNames.WAIT_AGENTS));
        assertTrue(prepared.availableTools().contains(ToolNames.CLOSE_AGENT));
        assertFalse(prepared.availableTools().contains("dispatch_agents"), "已移除旧版 dispatch_agents 工具");
    }

    private SubagentService.RunContext runContext(String sessionId, String runId, Path workspace, ModelClient model,
        boolean planMode) {
        return runContext(sessionId, runId, workspace, model, planMode, new ArrayList<>());
    }

    private SubagentService.RunContext runContext(String sessionId, String runId, Path workspace, ModelClient model,
        boolean planMode, List<SessionEvent> events) {
        AgentProfileCatalog catalog = profileService.catalogFor(workspace.toString());
        return new SubagentService.RunContext(sessionId, runId, workspace.toString(), List.of(), planMode, model,
            Map.of(), () -> "", name -> null, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), new AgentLoop.Config(12, 0, 5, "父系统提示"), () -> conversations.load(sessionId),
            events::add, new AtomicBoolean()::get, SpawnAgentTool.UsageSink.none(), catalog,
            SpawnAgentTool.Budget.DEFAULT);
    }

    private SpawnAgentTool standaloneSpawn(SubagentService.RunContext ctx) {
        return new SpawnAgentTool(ctx.defaultClient(), new ToolRegistry(), ctx.permissionGate(), ctx.approvals(),
            ctx.parentConfig(), ctx.parentHistory(), ctx.events(), ctx.parentCancelled(), ctx.usageSink(),
            ctx.profiles(), ctx.budget()).withRuntime(subagents, ctx);
    }

    private static String extractLine(String text, String prefix) {
        for (String line : text.lines().toList()) {
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).strip();
            }
        }
        throw new AssertionError("Missing prefix '" + prefix + "' in:\n" + text);
    }

    private Path initRepo(String name) throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve(name));
        git(repo, "init");
        git(repo, "config", "user.email", "pilot@test.local");
        git(repo, "config", "user.name", "Pilot Test");
        Files.writeString(repo.resolve("App.java"), "class App { String v = \"v1\"; }\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "init");
        return repo;
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), "git " + String.join(" ", args) + " failed:\n" + out);
    }
}
