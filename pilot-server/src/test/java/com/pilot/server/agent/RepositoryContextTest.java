package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.message.Message;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.json.JsonMapper;

class RepositoryContextTest {
    @TempDir
    Path tempRoot;

    @Test
    void doesNotDuplicateRepositoryBriefAcrossEditsOrRestartAndRefreshesOnLintToggle() throws Exception {
        Path repoDir = Files.createDirectories(tempRoot.resolve("repo"));
        Files.writeString(repoDir.resolve("package.json"), "{\"name\":\"demo\",\"scripts\":{\"lint\":\"eslint .\"}}\n");
        git(repoDir, "init");
        git(repoDir, "config", "user.email", "test@example.com");
        git(repoDir, "config", "user.name", "Test");
        git(repoDir, "add", ".");
        git(repoDir, "commit", "-m", "init");

        Path cacheDir = Files.createDirectories(tempRoot.resolve("cache"));
        AgentProperties properties = new AgentProperties(repoDir.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        AtomicBoolean lintEnabled = new AtomicBoolean(false);
        try (WorkspaceToolFactory factory = new WorkspaceToolFactory(properties,
            new WebSearchProperties(false, "", "", ""), SnapshotSink.none(), JsonMapper.builder().build())) {
            RepositoryContext context =
                new RepositoryContext(properties, factory, new RepositoryBriefCache(cacheDir), lintEnabled::get);

            // 首轮注入 1 条仓库现状
            List<Message> turn1 = context.withRepositoryBrief(List.of(), repoDir.toString(), "ses-1");
            assertEquals(1, turn1.size());
            assertTrue(turn1.getFirst().content().startsWith("## 仓库现状"));

            // 修改工作区文件（未提交数变化）后同会话第二轮不应重复追加
            Files.writeString(repoDir.resolve("extra.js"), "console.log(1);\n");
            List<Message> turn2 = context.withRepositoryBrief(turn1, repoDir.toString(), "ses-1");
            assertEquals(1, turn2.size(), "同会话仅未提交文件数变化不应重复追加仓库现状");

            // 模拟服务重启（全新 RepositoryContext 实例，内存 sessionBriefs 为空），历史已有仓库现状则不重复追加
            RepositoryContext restarted =
                new RepositoryContext(properties, factory, new RepositoryBriefCache(cacheDir), lintEnabled::get);
            List<Message> afterRestart = restarted.withRepositoryBrief(turn2, repoDir.toString(), "ses-1");
            assertEquals(1, afterRestart.size(), "服务重启后历史已存在结构等价的仓库现状，不得重复追加");

            // 热切换规范门禁开关时，实质策略变化应刷新一次仓库现状
            lintEnabled.set(true);
            List<Message> afterLintToggle = restarted.withRepositoryBrief(afterRestart, repoDir.toString(), "ses-1");
            assertEquals(2, afterLintToggle.size(), "热开启规范门禁后应刷新仓库现状");
            assertTrue(afterLintToggle.getLast().content().contains("运行开始后命令和规则文件会被锁定"));
        }
    }

    private static void git(Path dir, String... args) throws Exception {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        var res = ProcessSupport.captureUtf8(new ProcessBuilder(cmd).directory(dir.toFile()), Duration.ofSeconds(10),
            64 * 1024);
        assertEquals(0, res.exitCode(), res.output());
    }
}
