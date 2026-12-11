package com.pilot.server.session.history;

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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunStarted;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.message.Message;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.server.WindowsJdkLoopbackSensitive;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.security.LocalControlTestConfig;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {"pilot.store=sqlite", "pilot.runtime.provision=false", "pilot.web-search.local=false",
    "pilot.desktop.launch=false"})
@AutoConfigureMockMvc
@Import(LocalControlTestConfig.class)
@WindowsJdkLoopbackSensitive
class SessionForkAndCompareTest {
    private static final Path DATA =
        Path.of(System.getProperty("java.io.tmpdir"), "pilot-fork-compare-" + UUID.randomUUID());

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
    GitWorktrees worktrees;
    @Autowired
    ObjectMapper mapper;

    @Test
    void forkPersistsLineageToSqliteAndExposesOnSessionAndLineageEndpoints(@TempDir Path workspace) throws Exception {
        Session parent = sessions.createSession("重构主对话", workspace.toString());
        long forkSeq = seedTwoTurns(parent.id());

        String firstBody = mvc
            .perform(post("/api/sessions/{id}/checkpoints/fork", parent.id()).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("sequence", forkSeq, "isolateWorktree", false))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.forkedFromSessionId").value(parent.id()))
            .andExpect(jsonPath("$.forkedAtSequence").value(forkSeq))
            .andExpect(jsonPath("$.forkedFromTitle").value("重构主对话")).andReturn().getResponse().getContentAsString();
        String firstForkId = mapper.readTree(firstBody).path("sessionId").asString();

        String secondBody = mvc
            .perform(post("/api/sessions/{id}/checkpoints/fork", parent.id()).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("sequence", forkSeq, "isolateWorktree", false))))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String secondForkId = mapper.readTree(secondBody).path("sessionId").asString();

        Session persisted = sessions.find(firstForkId).orElseThrow();
        assertEquals(parent.id(), persisted.forkedFromSessionId());
        assertEquals(forkSeq, persisted.forkedAtSequence());
        assertEquals("重构主对话", persisted.forkedFromTitle());

        mvc.perform(get("/api/sessions/{id}", firstForkId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.forkedFromSessionId").value(parent.id()))
            .andExpect(jsonPath("$.forkedAtSequence").value(forkSeq))
            .andExpect(jsonPath("$.forkedFromTitle").value("重构主对话")).andExpect(jsonPath("$.scratch").value(false));

        mvc.perform(get("/api/sessions/{id}/lineage", parent.id())).andExpect(status().isOk())
            .andExpect(jsonPath("$.sessionId").value(parent.id())).andExpect(jsonPath("$.children.length()").value(2))
            .andExpect(jsonPath("$.children[0].id").value(firstForkId))
            .andExpect(jsonPath("$.children[0].forkedAtSequence").value(forkSeq))
            .andExpect(jsonPath("$.children[1].id").value(secondForkId));

        mvc.perform(get("/api/sessions/{id}/lineage", firstForkId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.forkedFromSessionId").value(parent.id()))
            .andExpect(jsonPath("$.forkedFromTitle").value("重构主对话"))
            .andExpect(jsonPath("$.forkedAtSequence").value(forkSeq))
            .andExpect(jsonPath("$.children.length()").value(0));

        // 两个兄弟分叉共享同一个来源会话
        mvc.perform(get("/api/sessions/{left}/compare/{right}", firstForkId, secondForkId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.sameWorkspace").value(true)).andExpect(jsonPath("$.sharedForkOrigin").value(true))
            .andExpect(jsonPath("$.diffAvailable").value(false));
    }

    @Test
    void compareComputesRealFileDiffsAcrossDistinctDirectoriesAndIgnoresBuildDirs(@TempDir Path root) throws Exception {
        Path leftDir = Files.createDirectories(root.resolve("left"));
        Path rightDir = Files.createDirectories(root.resolve("right"));

        Files.writeString(leftDir.resolve("common.txt"), "same\n");
        Files.writeString(rightDir.resolve("common.txt"), "same\n");

        Files.createDirectories(leftDir.resolve("src"));
        Files.createDirectories(rightDir.resolve("src"));
        Files.writeString(leftDir.resolve("src/App.java"), "class App {\n    int v = 1;\n}\n");
        Files.writeString(rightDir.resolve("src/App.java"),
            "class App {\n    int v = 2;\n    String tag = \"ok\";\n}\n");
        Files.writeString(rightDir.resolve("src/NewFeature.java"), "line1\nline2\n");
        Files.writeString(leftDir.resolve("legacy.txt"), "old1\nold2\n");

        // 应被忽略的目录与 worktree .git 指针文件
        Files.createDirectories(leftDir.resolve(".git"));
        Files.writeString(leftDir.resolve(".git/HEAD"), "ref: refs/heads/main\n");
        Files.writeString(rightDir.resolve(".git"), "gitdir: ../left/.git/worktrees/wt_1\n");
        Files.createDirectories(rightDir.resolve("node_modules/pkg"));
        Files.writeString(rightDir.resolve("node_modules/pkg/index.js"), "module.exports = 1;\n");
        Files.createDirectories(leftDir.resolve("target"));
        Files.writeString(leftDir.resolve("target/app.class"), "bytecode");

        Session left = sessions.createSession("方案 A", leftDir.toString());
        Session right = sessions.createSession("方案 B", rightDir.toString());
        sessions.updateForkOrigin(right.id(), left.id(), 3L, left.title());

        String response = mvc.perform(get("/api/sessions/{left}/compare/{right}", left.id(), right.id()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.sameWorkspace").value(false))
            .andExpect(jsonPath("$.sharedForkOrigin").value(true)).andExpect(jsonPath("$.diffAvailable").value(true))
            .andExpect(jsonPath("$.files.length()").value(3)).andReturn().getResponse().getContentAsString();

        JsonNode tree = mapper.readTree(response);
        JsonNode files = tree.path("files");
        assertEquals("legacy.txt", files.get(0).path("path").asString());
        assertEquals("D", files.get(0).path("status").asString());
        assertEquals(0, files.get(0).path("additions").asInt());
        assertEquals(2, files.get(0).path("deletions").asInt());

        assertEquals("src/App.java", files.get(1).path("path").asString());
        assertEquals("M", files.get(1).path("status").asString());
        assertEquals(2, files.get(1).path("additions").asInt());
        assertEquals(1, files.get(1).path("deletions").asInt());
        assertTrue(files.get(1).path("patch").asString().contains("--- a/src/App.java"));
        assertTrue(files.get(1).path("patch").asString().contains("+++ b/src/App.java"));
        assertTrue(files.get(1).path("patch").asString().contains("@@"));

        assertEquals("src/NewFeature.java", files.get(2).path("path").asString());
        assertEquals("A", files.get(2).path("status").asString());
        assertEquals(2, files.get(2).path("additions").asInt());
        assertEquals(0, files.get(2).path("deletions").asInt());
    }

    @Test
    void compareHandlesSameWorkspaceAndIdenticalDistinctDirectories(@TempDir Path root) throws Exception {
        Path dirA = Files.createDirectories(root.resolve("dirA"));
        Path dirB = Files.createDirectories(root.resolve("dirB"));
        Files.writeString(dirA.resolve("readme.md"), "hello\n");
        Files.writeString(dirB.resolve("readme.md"), "hello\n");

        Session first = sessions.createSession("同一目录甲", dirA.toString());
        Session second = sessions.createSession("同一目录乙", dirA.toString());
        Session third = sessions.createSession("镜像目录丙", dirB.toString());

        mvc.perform(get("/api/sessions/{left}/compare/{right}", first.id(), second.id())).andExpect(status().isOk())
            .andExpect(jsonPath("$.sameWorkspace").value(true)).andExpect(jsonPath("$.sharedForkOrigin").value(false))
            .andExpect(jsonPath("$.diffAvailable").value(false)).andExpect(jsonPath("$.files.length()").value(0));

        mvc.perform(get("/api/sessions/{left}/compare/{right}", first.id(), third.id())).andExpect(status().isOk())
            .andExpect(jsonPath("$.sameWorkspace").value(false)).andExpect(jsonPath("$.diffAvailable").value(true))
            .andExpect(jsonPath("$.files.length()").value(0));
    }

    @Test
    void forkWithIsolatedGitWorktreeComputesRealWorktreeDiff(@TempDir Path repo) throws Exception {
        Assumptions.assumeTrue(git(repo, "init"), "需要本机 git 来验证 worktree 隔离对照");
        Files.writeString(repo.resolve("README.md"), "base line\n");
        Assumptions.assumeTrue(git(repo, "add", "."), "git add 失败");
        Assumptions.assumeTrue(
            git(repo, "-c", "user.name=Pilot", "-c", "user.email=pilot@local", "commit", "-m", "init"),
            "git commit 失败");

        Session parent = sessions.createSession("Git 主线", repo.toString());
        long forkSeq = seedTwoTurns(parent.id());

        String forkJson = mvc
            .perform(post("/api/sessions/{id}/checkpoints/fork", parent.id()).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("sequence", forkSeq, "isolateWorktree", true))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.forkedFromSessionId").value(parent.id())).andReturn()
            .getResponse().getContentAsString();
        JsonNode forkNode = mapper.readTree(forkJson);
        String forkId = forkNode.path("sessionId").asString();
        String forkWorkspace = forkNode.path("workspace").asString();
        String branch = forkNode.path("worktreeBranch").asString();
        assertNotEquals(repo.toRealPath().toString(), Path.of(forkWorkspace).toRealPath().toString());
        assertFalse(branch.isBlank());

        try {
            Files.writeString(Path.of(forkWorkspace).resolve("README.md"), "base line\nworktree branch change\n");
            Files.writeString(Path.of(forkWorkspace).resolve("notes.txt"), "branch note\n");

            mvc.perform(get("/api/sessions/{left}/compare/{right}", parent.id(), forkId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.sameWorkspace").value(false))
                .andExpect(jsonPath("$.sharedForkOrigin").value(true))
                .andExpect(jsonPath("$.diffAvailable").value(true))
                .andExpect(jsonPath("$.right.worktreeBranch").value(branch))
                .andExpect(jsonPath("$.files.length()").value(2))
                .andExpect(jsonPath("$.files[0].path").value("README.md"))
                .andExpect(jsonPath("$.files[0].status").value("M"))
                .andExpect(jsonPath("$.files[1].path").value("notes.txt"))
                .andExpect(jsonPath("$.files[1].status").value("A"));
        } finally {
            worktrees.remove(Path.of(forkWorkspace), true);
        }
    }

    private long seedTwoTurns(String sessionId) {
        String run1 = "run_" + UUID.randomUUID();
        sessions.publish(sessionId, run1, new RunStarted("第一轮提问"));
        snapshots.saveConversation(run1, List.of(), List.of());
        sessions.publish(sessionId, run1,
            AssistantBlockEvent.settledText(run1 + ":0:0", 0, 1, "第一轮答复", AssistantBlockPhase.FINAL));
        sessions.publish(sessionId, run1, new RunCompleted("完成", List.of(), List.of()));

        String run2 = "run_" + UUID.randomUUID();
        long secondSeq = sessions.publish(sessionId, run2, new RunStarted("第二轮提问")).sequence();
        snapshots.saveConversation(run2, List.of(Message.user("第一轮提问"), Message.assistant("第一轮答复", List.of())),
            List.of());
        sessions.publish(sessionId, run2,
            AssistantBlockEvent.settledText(run2 + ":0:0", 0, 1, "第二轮答复", AssistantBlockPhase.FINAL));
        sessions.publish(sessionId, run2, new RunCompleted("完成", List.of(), List.of()));
        return secondSeq;
    }

    private static boolean git(Path directory, String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        try {
            var result = ProcessSupport.captureUtf8(new ProcessBuilder(command).directory(directory.toFile()),
                Duration.ofSeconds(15), 64 * 1024);
            return result.exitCode() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
