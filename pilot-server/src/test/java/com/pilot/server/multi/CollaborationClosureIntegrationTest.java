package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.server.agent.AgentProfileService;
import com.pilot.server.agent.AgentRunPreparation;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;

import tools.jackson.databind.ObjectMapper;

/**
 * 阶段 A 协同收口集成测试：
 * 1) 父代理 merge_agent_worktree 自动三方合入（含重入父写锁）并默认删除多余 pilot/wt_* 分支，冲突时安全保留；
 * 2) 非 Git 目录下 worker 自动降级为主工作区安全写入，owned_paths 硬拦截越界写且互不重叠时可真并行；
 * 3) 非 Git 多会话 conflictPolicy=coordinate 激活双向原子文件认领、防互相覆盖、跨会话实时提醒与防死锁环/防无限协商护栏。
 */
@SpringBootTest(properties = "pilot.store=sqlite")
@AutoConfigureMockMvc
@com.pilot.server.WindowsJdkLoopbackSensitive
class CollaborationClosureIntegrationTest {
    private static final Path DATA =
        Path.of(System.getProperty("java.io.tmpdir"), "pilot-collab-closure-" + UUID.randomUUID());

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("pilot.data.dir", DATA::toString);
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    SessionService sessions;
    @Autowired
    SubagentService subagents;
    @Autowired
    AgentProfileService profileService;
    @Autowired
    AgentRunPreparation preparation;
    @Autowired
    SessionCoordinationService coordination;
    @Autowired
    WorkspaceOverviewService overview;
    @Autowired
    GitWorktrees worktrees;
    @Autowired
    RunRegistry runRegistry;
    @Autowired
    RunStarter runStarter;
    @Autowired
    ObjectMapper mapper;

    @TempDir
    Path tempDir;

    @Test
    void parentMergeToolReentersParentLockAndDeletesTemporaryBranchByDefault() throws Exception {
        Path repo = initGitRepo("parent-merge-repo");
        String parentSessionId = sessions.createSession("父合并会话", repo.toString()).id();
        String parentRunId = runStarter.claimRun(parentSessionId, "act").orElseThrow();

        try {
            AtomicInteger step = new AtomicInteger();
            ModelClient workerModel = (messages, defs) -> {
                int n = step.incrementAndGet();
                if (n == 1) {
                    return new ModelResponse("",
                        List.of(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "App.java"))));
                }
                if (n == 2) {
                    return new ModelResponse("", List.of(new ToolCall("e1", ToolNames.EDIT_FILE,
                        Map.of("path", "App.java", "old_string", "v1", "new_string", "v2"))));
                }
                return new ModelResponse("已完成 App.java 修改。", List.of());
            };

            SubagentService.RunContext ctx = runContext(parentSessionId, parentRunId, repo, workerModel);
            SpawnAgentTool spawn =
                new SpawnAgentTool(workerModel, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO),
                    ApprovalBroker.denyAll(), new AgentLoop.Config(10, 4, 8, "parent"), List::of, ignored -> {
                    }, () -> false, SpawnAgentTool.UsageSink.none(), profileService.catalogFor(repo.toString()))
                    .withRuntime(subagents, ctx);
            String spawnOut = spawn.execute(Map.of("agent", "worker", "name", "模块更新", "task", "更新 App"));
            String agentId = extractLine(spawnOut, "agent_id: ");
            String branch = subagents.detail(parentSessionId, agentId).orElseThrow().agent().worktreeBranch();
            assertTrue(git(repo, "branch", "--list", branch).contains(branch), "合入前应存在临时分支");

            // 父代理持有 parentRunId 写锁期间直接调用 merge_agent_worktree，不发生死锁且默认删除多余临时分支
            MergeAgentWorktreeTool mergeTool = new MergeAgentWorktreeTool(subagents, ctx);
            var merged = mergeTool.executeResult(Map.of("agent_id", agentId));
            assertTrue(merged.text().contains("已将子代理"), merged.text());
            assertTrue(merged.changedPaths().contains("App.java"), "合入后应把合入文件回传父循环驱动联调验证");
            assertTrue(Files.readString(repo.resolve("App.java")).contains("v2"));
            assertTrue(git(repo, "branch", "--list", branch).isBlank(), "无冲突合入后应默认删除多余的临时分支 " + branch);
            assertEquals(0, worktrees.list(List.of(repo)).size(), "Worktree 登记与目录应已清理");
        } finally {
            runStarter.abandon(parentRunId);
        }
    }

    @Test
    void nonGitWorkerDowngradesGracefullyEnforcesOwnedPathsAndRunsDisjointScopesInParallel() throws Exception {
        Path nonGitDir = Files.createDirectories(tempDir.resolve("non-git-project"));
        Files.createDirectories(nonGitDir.resolve("modA"));
        Files.createDirectories(nonGitDir.resolve("modB"));
        Files.writeString(nonGitDir.resolve("modA/A.txt"), "a-v1\n");
        Files.writeString(nonGitDir.resolve("modB/B.txt"), "b-v1\n");

        String parentSessionId = sessions.createSession("非Git主会话", nonGitDir.toString()).id();
        CountDownLatch bothEntered = new CountDownLatch(2);
        List<String> outOfScopeToolResult = new ArrayList<>();

        ModelClient modelA = new AtomicInteger(0) instanceof AtomicInteger stepA ? (messages, defs) -> {
            int n = stepA.incrementAndGet();
            if (n == 1) {
                bothEntered.countDown();
                try {
                    bothEntered.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                return new ModelResponse("",
                    List.of(new ToolCall("a1", ToolNames.READ_FILE, Map.of("path", "modA/A.txt")),
                        new ToolCall("a2", ToolNames.READ_FILE, Map.of("path", "modB/B.txt"))));
            }
            if (n == 2) {
                // 合法修改 modA/A.txt，同时尝试越界修改 modB/B.txt（必须被硬拦截）
                return new ModelResponse("",
                    List.of(
                        new ToolCall("a3", ToolNames.EDIT_FILE,
                            Map.of("path", "modA/A.txt", "old_string", "a-v1", "new_string", "a-v2")),
                        new ToolCall("a4", ToolNames.EDIT_FILE,
                            Map.of("path", "modB/B.txt", "old_string", "b-v1", "new_string", "hack"))));
            }
            messages.stream().filter(m -> "tool".equals(m.role())).map(Message::content)
                .forEach(outOfScopeToolResult::add);
            return new ModelResponse("A 完成。", List.of());
        } : null;

        ModelClient modelB = new AtomicInteger(0) instanceof AtomicInteger stepB ? (messages, defs) -> {
            int n = stepB.incrementAndGet();
            if (n == 1) {
                bothEntered.countDown();
                try {
                    bothEntered.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                return new ModelResponse("",
                    List.of(new ToolCall("b1", ToolNames.READ_FILE, Map.of("path", "modB/B.txt"))));
            }
            if (n == 2) {
                return new ModelResponse("", List.of(new ToolCall("b2", ToolNames.EDIT_FILE,
                    Map.of("path", "modB/B.txt", "old_string", "b-v1", "new_string", "b-v2"))));
            }
            return new ModelResponse("B 完成。", List.of());
        } : null;

        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<String> fa = pool.submit(() -> {
                var ctxA = runContext(parentSessionId, "run_nongit", nonGitDir, modelA);
                return subagents.spawn(ctxA, new SubagentService.SpawnRequest("改 modA", "worker", "模块A", "write",
                    "worktree", false, "none", "", "", List.of("modA/**"))).text();
            });
            Future<String> fb = pool.submit(() -> {
                var ctxB = runContext(parentSessionId, "run_nongit", nonGitDir, modelB);
                return subagents.spawn(ctxB, new SubagentService.SpawnRequest("改 modB", "worker", "模块B", "write",
                    "worktree", false, "none", "", "", List.of("modB/**"))).text();
            });
            String resA = fa.get(15, TimeUnit.SECONDS);
            String resB = fb.get(15, TimeUnit.SECONDS);
            assertTrue(resA.contains("非 Git 仓库") || resA.contains("自动降级"), resA);
            assertTrue(resB.contains("非 Git 仓库") || resB.contains("自动降级"), resB);
            assertEquals(0, bothEntered.getCount(), "非 Git 下互不重叠 owned_paths 的两个写子代理应真正并行进入");
        }

        assertEquals("a-v2\n", Files.readString(nonGitDir.resolve("modA/A.txt")));
        assertEquals("b-v2\n", Files.readString(nonGitDir.resolve("modB/B.txt")));
        assertTrue(outOfScopeToolResult.stream().anyMatch(out -> out.contains("可写范围") || out.contains("禁止")),
            "modA 子代理尝试越界写 modB 必须被硬拦截：" + outOfScopeToolResult);
    }

    @Test
    void nonGitCoordinateSessionsEnforceAtomicClaimsPreventDeadlocksAndCapNegotiation() throws Exception {
        Path nonGitDir = Files.createDirectories(tempDir.resolve("collab-nongit"));
        Files.writeString(nonGitDir.resolve("shared.txt"), "init\n");
        Files.writeString(nonGitDir.resolve("other.txt"), "other\n");

        String sesA = sessions.createSession("协作会话A", nonGitDir.toString()).id();
        String sesB = sessions.createSession("协作会话B", nonGitDir.toString()).id();
        String runA = runStarter.claimRun(sesA, "act").orElseThrow();
        String runB = null;
        try {
            // 1. 无 Git 时默认发送返回 409 WORKSPACE_BUSY (gitRepository=false)
            mvc.perform(post("/api/sessions/{id}/messages", sesB).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("content", "修改代码", "mode", "act"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WORKSPACE_BUSY"))
                .andExpect(jsonPath("$.gitRepository").value(false));

            // 2. 使用协同模式抢占槽位：两者共存并自动激活 hasConcurrentWriters
            runB = runStarter.claimRun(sesB, "act", true).orElseThrow();
            assertTrue(runRegistry.hasConcurrentWriters(nonGitDir));

            // 3. 写前守卫自动为 A 原子认领 shared.txt，B 再试图写 shared.txt 立刻被非阻塞拦截（绝不死锁）
            PathValidator.WriteGuard guardA = invokeWriteGuard(sesA, nonGitDir);
            PathValidator.WriteGuard guardB = invokeWriteGuard(sesB, nonGitDir);
            Path sharedFile = nonGitDir.resolve("shared.txt").toRealPath();
            Path otherFile = nonGitDir.resolve("other.txt").toRealPath();

            guardA.checkWrite(sharedFile);
            WorkspaceViolationException blocked =
                assertThrows(WorkspaceViolationException.class, () -> guardB.checkWrite(sharedFile));
            assertTrue(blocked.getMessage().contains("协作会话A"), blocked.getMessage());
            // B 写无冲突文件 other.txt 畅通无阻
            guardB.checkWrite(otherFile);

            // 4. 实时协作上下文应通过瞬态 peerCoordinationBrief 向 B 暴露 A 的占用信息，同时保持静态 taskContext 前缀稳定
            String peerBriefForB = preparation.peerCoordinationBrief(sesB);
            assertTrue(peerBriefForB.contains("并发会话协作态势") && peerBriefForB.contains("shared.txt"), peerBriefForB);
            assertFalse(preparation.currentTaskContext(sesB).contains("并发会话协作态势"));

            // 5. coordinate_session：B -> A 发提醒成功并实时触发通知；A -> B 再回发构成互等环，必须立刻触发 DEADLOCK_PREVENTED
            List<String> deliveredNotices = new ArrayList<>();
            var sharedGuard = new CoordinateSessionTool.NegotiationGuard();
            CoordinateSessionTool toolB =
                new CoordinateSessionTool(coordination, overview, sessions, nonGitDir, sesB, (target, msg) -> {
                    deliveredNotices.add(target + ":" + msg);
                    return true;
                }, sharedGuard);
            CoordinateSessionTool toolA =
                new CoordinateSessionTool(coordination, overview, sessions, nonGitDir, sesA, (target, msg) -> {
                    deliveredNotices.add(target + ":" + msg);
                    return true;
                }, sharedGuard);

            String n1 = toolB
                .execute(Map.of("action", "notify", "target_session_id", sesA, "message", "请先暴露 shared.txt 的接口定义"));
            assertTrue(n1.contains("已向"), n1);
            assertEquals(1, deliveredNotices.size());

            // 反向互等：必须拦截为 DEADLOCK_PREVENTED
            String cycle =
                toolA.execute(Map.of("action", "notify", "target_session_id", sesB, "message", "我也等你先改完 other.txt"));
            assertTrue(cycle.contains("DEADLOCK_PREVENTED"), cycle);

            // 6. 频控护栏：同一对会话连续协商超过 3 次触发 NEGOTIATION_CAP_REACHED（不无限循环）
            toolB.execute(Map.of("action", "notify", "target_session_id", sesA, "message", "第二次补充说明"));
            toolB.execute(Map.of("action", "notify", "target_session_id", sesA, "message", "第三次补充说明"));
            String capped = toolB.execute(Map.of("action", "notify", "target_session_id", sesA, "message", "第四次应触发上限"));
            assertTrue(capped.contains("NEGOTIATION_CAP_REACHED"), capped);

            // 7. A 释放占用后，B 即可立刻写入 shared.txt
            String released = toolA.execute(Map.of("action", "release"));
            assertTrue(released.contains("已释放路径占用"), released);
            guardB.checkWrite(sharedFile);
        } finally {
            coordination.releaseBySession(sesA);
            coordination.releaseBySession(sesB);
            if (runB != null) {
                runStarter.abandon(runB);
            }
            runStarter.abandon(runA);
        }
    }

    private PathValidator.WriteGuard invokeWriteGuard(String sessionId, Path root) throws Exception {
        var method = AgentRunPreparation.class.getDeclaredMethod("collaborativeWriteGuard", String.class, Path.class);
        method.setAccessible(true);
        return (PathValidator.WriteGuard)method.invoke(preparation, sessionId, root.toRealPath());
    }

    private SubagentService.RunContext runContext(String parentSessionId, String runId, Path workspace,
        ModelClient model) {
        return new SubagentService.RunContext(parentSessionId, runId, workspace.toString(), List.of(), false, model,
            Map.of(), () -> "", name -> null, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), new AgentLoop.Config(12, 4, 8, "parent"), List::of, ignored -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), profileService.catalogFor(workspace.toString()),
            SpawnAgentTool.Budget.DEFAULT);
    }

    private Path initGitRepo(String name) throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve(name));
        git(repo, "init");
        git(repo, "config", "user.email", "test@pilot.local");
        git(repo, "config", "user.name", "Pilot Test");
        git(repo, "config", "core.autocrlf", "false");
        Files.writeString(repo.resolve("App.java"), "class App {\n  String ver = \"v1\";\n}\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "init");
        return repo;
    }

    private static String git(Path cwd, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        if (code != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed: " + out);
        }
        return out;
    }

    private static String extractLine(String text, String prefix) {
        for (String line : text.split("\\R")) {
            if (line.strip().startsWith(prefix)) {
                return line.strip().substring(prefix.length()).strip();
            }
        }
        throw new AssertionError("Missing line starting with " + prefix + " in:\n" + text);
    }
}
