package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.message.Message;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeLocator;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.json.JsonMapper;

/** 验证 RepositoryContext 与 PreFlightLocator 在原生 ON/OFF 双模式与边界场景下的严格等价性。 */
class NativeAgentEquivalenceTest {
    @TempDir
    Path tempRoot;

    @Test
    void repositoryContextMatchesAcrossNativeOnAndOffForUnbornHeadDetachedWorktreeAndNonGit() throws Exception {
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过双模式实测");

        Path nonGit = Files.createDirectories(tempRoot.resolve("plain"));
        Files.writeString(nonGit.resolve("hello.txt"), "hi\n");
        assertBriefEquivalent(nonGit, "non-git");

        Path unbornRepo = Files.createDirectories(tempRoot.resolve("unborn"));
        Assumptions.assumeTrue(git(unbornRepo, "init", "-b", "main") || git(unbornRepo, "init"), "需要本机 git");
        Files.writeString(unbornRepo.resolve("README.md"), "empty repo\n");
        assertBriefEquivalent(unbornRepo, "unborn-head");

        Assumptions.assumeTrue(git(unbornRepo, "add", "."));
        Assumptions.assumeTrue(
            git(unbornRepo, "-c", "user.name=Pilot", "-c", "user.email=pilot@local", "commit", "-m", "init"));
        assertBriefEquivalent(unbornRepo, "committed-branch");

        // Detached HEAD
        Path detachedRepo = Files.createDirectories(tempRoot.resolve("detached"));
        Assumptions.assumeTrue(git(detachedRepo, "init", "-b", "main") || git(detachedRepo, "init"));
        Files.writeString(detachedRepo.resolve("a.txt"), "one\n");
        Assumptions.assumeTrue(git(detachedRepo, "add", "."));
        Assumptions.assumeTrue(
            git(detachedRepo, "-c", "user.name=Pilot", "-c", "user.email=pilot@local", "commit", "-m", "c1"));
        Assumptions.assumeTrue(git(detachedRepo, "checkout", "--detach", "HEAD"));
        assertBriefEquivalent(detachedRepo, "detached-head");

        // Linked Git worktree
        Path wtDir = tempRoot.resolve("wt-feature");
        Assumptions.assumeTrue(git(unbornRepo, "worktree", "add", "-b", "feat/demo", wtDir.toString()));
        try {
            assertBriefEquivalent(wtDir, "git-worktree");
        } finally {
            git(unbornRepo, "worktree", "remove", "--force", wtDir.toString());
        }
    }

    @Test
    void preFlightLocatorRespectsAgentScopeAndHiddenDotDirsAcrossNativeOnAndOff() throws Exception {
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过双模式实测");

        Path repo = Files.createDirectories(tempRoot.resolve("locator-ws"));
        Files.createDirectories(repo.resolve("allowed/src"));
        Files.createDirectories(repo.resolve("blocked/src"));
        Files.createDirectories(repo.resolve(".hidden-cache"));
        Files.writeString(repo.resolve("allowed/src/OrderEngine.java"),
            "class OrderEngine { void handleOrderSettlementTimeout() {} }\n");
        Files.writeString(repo.resolve("blocked/src/OtherEngine.java"),
            "class OtherEngine { void handleOrderSettlementTimeout() {} }\n");
        Files.writeString(repo.resolve(".hidden-cache/Shadow.java"),
            "class Shadow { void handleOrderSettlementTimeout() {} }\n");

        PathValidator fullValidator = new PathValidator(repo);
        PathValidator scopedValidator =
            new PathValidator(repo, List.of(), AgentScope.readOnly(Set.of("allowed"), Set.of()));
        PreFlightLocator locator = new PreFlightLocator(true, 1_500, 2_000, 6);

        var onFull = locator.locate(repo, fullValidator, "排查 handleOrderSettlementTimeout 异常", Set.of());
        var onScoped = locator.locate(repo, scopedValidator, "排查 handleOrderSettlementTimeout 异常", Set.of());

        String previous = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        try {
            var offFull = locator.locate(repo, fullValidator, "排查 handleOrderSettlementTimeout 异常", Set.of());
            var offScoped = locator.locate(repo, scopedValidator, "排查 handleOrderSettlementTimeout 异常", Set.of());

            assertEquals(offFull.candidatePaths(), onFull.candidatePaths(), "隐藏点目录过滤在双模式下必须一致");
            assertFalse(onFull.candidatePaths().stream().anyMatch(p -> p.contains(".hidden-cache")));
            assertEquals(offScoped.candidatePaths(), onScoped.candidatePaths(), "AgentScope 裁剪在双模式下必须一致");
            assertEquals(Set.of("allowed/src/OrderEngine.java"), onScoped.candidatePaths());
        } finally {
            restoreProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, previous);
            PilotNativeLibrary.resetForTests();
        }
    }

    private void assertBriefEquivalent(Path repoDir, String scenario) throws Exception {
        String onBrief = renderBrief(repoDir, scenario + "-on");
        String previous = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        try {
            String offBrief = renderBrief(repoDir, scenario + "-off");
            assertFalse(onBrief.isBlank(), scenario + " 应生成仓库摘要");
            assertEquals(offBrief, onBrief, scenario + " 原生 ON 与 Java 回退生成的仓库摘要必须完全一致");
        } finally {
            restoreProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, previous);
            PilotNativeLibrary.resetForTests();
        }
    }

    private String renderBrief(Path repoDir, String sessionId) throws Exception {
        Path cacheDir = Files.createDirectories(tempRoot.resolve("brief-cache-" + sessionId));
        AgentProperties properties = new AgentProperties(repoDir.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        try (WorkspaceToolFactory factory = new WorkspaceToolFactory(properties,
            new WebSearchProperties(false, "", "", ""), SnapshotSink.none(), JsonMapper.builder().build())) {
            RepositoryContext context = new RepositoryContext(properties, factory, new RepositoryBriefCache(cacheDir));
            List<Message> result = context.withRepositoryBrief(List.of(), repoDir.toString(), sessionId);
            assertTrue(result.size() == 1, "应注入 1 条仓库摘要消息");
            return result.getFirst().content();
        }
    }

    private static boolean git(Path dir, String... args) {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        try {
            return ProcessSupport
                .captureUtf8(new ProcessBuilder(cmd).directory(dir.toFile()), Duration.ofSeconds(10), 64 * 1024)
                .exitCode() == 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
}
