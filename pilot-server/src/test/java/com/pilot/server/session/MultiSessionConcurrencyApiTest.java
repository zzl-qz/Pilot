package com.pilot.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Message;
import com.pilot.core.session.SessionService;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;
import com.pilot.server.security.LocalControlTestConfig;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

/**
 * 多会话并发写同一目录的端到端集成测试：验证 409 冲突结构、plan 并发放行、queue 等待排队、
 * worktree 一键隔离、Git 写操作互斥、/fork 自动隔离与删除会话联动回收 worktree。
 */
@SpringBootTest(properties = "pilot.store=memory")
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(LocalControlTestConfig.class)
@com.pilot.server.WindowsJdkLoopbackSensitive
class MultiSessionConcurrencyApiTest {
    private static final Path DATA =
        Path.of(System.getProperty("java.io.tmpdir"), "pilot-concurrency-" + UUID.randomUUID());

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("pilot.data.dir", DATA::toString);
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    SessionService sessions;
    @Autowired
    RunRegistry registry;
    @Autowired
    RunStarter runs;
    @Autowired
    GitWorktrees worktrees;
    @Autowired
    RunSnapshotService snapshots;
    @Autowired
    ObjectMapper mapper;

    @TempDir
    Path tempDir;

    @Test
    void concurrentWriteReturnsStructuredConflictWhileQueuePlanAndGitLockRespectExclusivity() throws Exception {
        Path repo = initRepo("conflict-repo");
        String sesA = sessions.createSession("主会话A", repo.toString()).id();
        String sesB = sessions.createSession("并发会话B", repo.toString()).id();

        String runA = runs.claimRun(sesA, "act").orElseThrow();
        try {
            // 1. 默认冲突策略：返回结构化 409 WORKSPACE_BUSY，准确指明占用会话与 git 能力
            mvc.perform(post("/api/sessions/{id}/messages", sesB).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("content", "修改代码", "mode", "act"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WORKSPACE_BUSY"))
                .andExpect(jsonPath("$.occupantSessionId").value(sesA))
                .andExpect(jsonPath("$.occupantSessionTitle").value("主会话A"))
                .andExpect(jsonPath("$.gitRepository").value(true));

            // 2. Git 写操作（ChangeController）同样受写锁保护，避免人工点提交/切分支与运行中的 Agent 撞车
            mvc.perform(post("/api/sessions/{id}/git/stash/push", sesB).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("message", "wip")))).andExpect(status().isConflict());

            // 3. plan 只读模式可以安全抢占（不撞写锁）
            String planSlot = runs.claimRun(sesB, "plan").orElseThrow();
            runs.abandon(planSlot);

            // 4. conflictPolicy="queue"：排入等待队列并展示等待原因
            mvc.perform(post("/api/sessions/{id}/messages", sesB).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("content", "等A结束再做", "conflictPolicy", "queue"))))
                .andExpect(status().isAccepted());
            assertEquals(List.of("等A结束再做"), runs.queued(sesB));
            assertTrue(runs.queueWaitingReason(sesB).contains("主会话A"));

            // 5. 工作区总览真实呈现写入锁与会话模式
            mvc.perform(get("/api/workspaces/overview").param("path", repo.toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.activeLocks[0].sessionId").value(sesA))
                .andExpect(jsonPath("$.activeLocks[0].mode").value("write"));
        } finally {
            runs.forget(sesB);
            runs.abandon(runA);
        }
    }

    @Test
    void worktreeConflictPolicyIsolatesSessionAndCarriesUncommittedChanges() throws Exception {
        Path repo = initRepo("auto-wt-repo");
        Files.writeString(repo.resolve("README.md"), "dirty-before-conflict\n");
        String sesA = sessions.createSession("占用会话A", repo.toString()).id();
        String sesB = sessions.createSession("需要隔离的会话B", repo.toString()).id();

        String runA = runs.claimRun(sesA, "act").orElseThrow();
        String isolatedPath = null;
        try {
            String json = mvc
                .perform(post("/api/sessions/{id}/messages", sesB).contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsString(
                        Map.of("content", "在独立目录并行执行", "mode", "act", "conflictPolicy", "worktree"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.runId").isNotEmpty())
                .andExpect(jsonPath("$.workspace").isNotEmpty()).andExpect(jsonPath("$.worktreeBranch").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
            var tree = mapper.readTree(json);
            isolatedPath = tree.path("workspace").asString();
            String branch = tree.path("worktreeBranch").asString();
            assertNotEquals(repo.toRealPath().toString(), Path.of(isolatedPath).toRealPath().toString());
            assertTrue(branch.startsWith("pilot/wt_"));
            assertEquals("dirty-before-conflict\n", Files.readString(Path.of(isolatedPath, "README.md")));
            // 原会话 B 已被绑定到新 worktree
            assertEquals(isolatedPath, sessions.find(sesB).orElseThrow().workspace());
        } finally {
            runs.activeRun(sesB).ifPresent(runs::cancel);
            runs.forget(sesB);
            runs.abandon(runA);
            if (isolatedPath != null && worktrees.findByPath(Path.of(isolatedPath)).isPresent()) {
                worktrees.remove(Path.of(isolatedPath), true);
            }
        }
    }

    @Test
    void forkInGitRepoIsolatesIntoWorktreeAndDeletingSessionCleansItUp() throws Exception {
        Path repo = initRepo("fork-repo");
        Files.writeString(repo.resolve("note.txt"), "uncommitted-change\n");

        String source = sessions.createSession("原仓库会话", repo.toString()).id();
        var first = sessions.publish(source, "run-1", new RunStarted("第一句"));
        snapshots.saveConversation("run-1", List.of(Message.user("第一句")), List.of());

        String json = mvc
            .perform(post("/api/sessions/{id}/checkpoints/fork", source).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("sequence", first.sequence()))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.worktreeBranch").isNotEmpty()).andReturn().getResponse()
            .getContentAsString();

        var tree = mapper.readTree(json);
        String forkId = tree.path("sessionId").asString();
        String forkWorkspace = tree.path("workspace").asString();
        String branch = tree.path("worktreeBranch").asString();

        assertNotEquals(repo.toRealPath().toString(), Path.of(forkWorkspace).toRealPath().toString());
        assertTrue(branch.startsWith("pilot/wt_"));
        assertEquals("uncommitted-change\n", Files.readString(Path.of(forkWorkspace, "note.txt")));
        assertTrue(worktrees.findByPath(Path.of(forkWorkspace)).isPresent());

        // 列表接口可见该 worktree，且归属 forkId 非孤儿
        mvc.perform(get("/api/worktrees/list").param("workspace", repo.toString())).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].sessionId").value(forkId)).andExpect(jsonPath("$[0].orphan").value(false));

        // 删除分支会话后，worktree 目录与临时分支自动回收
        mvc.perform(delete("/api/sessions/{id}", forkId)).andExpect(status().isNoContent());
        assertFalse(Files.exists(Path.of(forkWorkspace)));
        assertTrue(worktrees.findByPath(Path.of(forkWorkspace)).isEmpty());
    }

    private Path initRepo(String name) throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve(name));
        git(repo, "init");
        git(repo, "config", "user.email", "test@pilot.local");
        git(repo, "config", "user.name", "Pilot Test");
        git(repo, "config", "core.autocrlf", "false");
        Files.writeString(repo.resolve("README.md"), "hello\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "init");
        return repo;
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), new String(p.getInputStream().readAllBytes()));
    }
}
