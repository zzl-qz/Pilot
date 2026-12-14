package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.AgentScope;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 子代理作用域里的 run_command 必须登记到子代理自己的作用域，worktree 交回/删除用同一个
 * {@link CommandTaskManager} 才能看见它仍在跑的后台命令，否则会把仍有进程在写的目录直接删掉。
 */
class SubagentCommandRegistrationTest {
    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = JsonMapper.builder().build();

    @Test
    void scopedCommandToolRegistersUnderGivenSession() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-command"));
        WorkspaceToolFactory factory = factory(workspace);
        CommandTaskManager commands = new CommandTaskManager(tempDir.resolve("commands"), mapper);
        factory.setCommandTasks(commands);
        try {
            factory.useCommandRegistration(commands, "agent_demo");
            ToolRegistry tools = factory.scopedLocalRegistryFor(workspace.toString(),
                AgentScope.readWrite(List.of(), List.of()), List.of(), true, null, () -> false);
            RunCommandTool command = runCommand(tools);
            assertEquals("agent_demo", command.managedSessionId().orElse(""),
                "子代理命令必须登记到它自己的作用域，而不是父会话");

            // 登记后同一管理器立刻能查到这条后台命令，worktree 交回就不会被误删。
            String output = runCommand(tools)
                .execute(Map.of("command", blockingCommand(), "background", true, "timeoutSeconds", 1));
            assertFalse(output.startsWith("ERROR:"), output);
            assertTrue(waitUntil(() -> commands.hasRunningInWorkspace(workspace), 20_000),
                "登记后同一管理器必须能查到子代理仍在运行的后台命令");
        } finally {
            commands.close();
        }
    }

    @Test
    void bindingWithoutScopeFallsBackToFactoryWideManager() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-parent"));
        WorkspaceToolFactory factory = factory(workspace);
        CommandTaskManager commands = new CommandTaskManager(tempDir.resolve("commands"), mapper);
        factory.setCommandTasks(commands);
        try {
            // 未绑定子代理作用域（如主会话）时仍按会话登记，不能退化成同步执行。
            factory.useCommandRegistration(null, null);
            factory.useSession("ses_parent");
            try {
                ToolRegistry tools = factory.scopedLocalRegistryFor(workspace.toString(),
                    AgentScope.readWrite(List.of(), List.of()), List.of(), true, null, () -> false);
                assertEquals("ses_parent", runCommand(tools).managedSessionId().orElse(""));
            } finally {
                factory.useSession(null);
            }
        } finally {
            commands.close();
        }
    }

    @Test
    void disposalIsBlockedWhileSubagentCommandStillRunning() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("repo"));
        Assumptions.assumeTrue(gitAvailable(), "环境没有 git，跳过 worktree 相关校验");
        git(repo, "init");
        git(repo, "config", "user.email", "test@pilot.local");
        git(repo, "config", "user.name", "Pilot Test");
        Files.writeString(repo.resolve("A.txt"), "base\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "init");

        CommandTaskManager commands = new CommandTaskManager(tempDir.resolve("commands"), mapper);
        GitWorktrees worktrees =
            new GitWorktrees(new PilotDataDir(tempDir.resolve("data").toString()), new RunRegistry(), commands);
        Path worktree = Path.of(worktrees.create(repo, "HEAD").path());
        try {
            WorkspaceToolFactory factory = factory(worktree);
            factory.setCommandTasks(commands);
            factory.useCommandRegistration(commands, "agent_demo");
            ToolRegistry tools;
            try {
                tools = factory.scopedLocalRegistryFor(worktree.toString(), AgentScope.readWrite(List.of(), List.of()),
                    List.of(), true, null, () -> false);
            } finally {
                factory.useCommandRegistration(null, null);
            }
            String output =
                runCommand(tools).execute(Map.of("command", blockingCommand(), "background", true, "timeoutSeconds", 1));
            assertFalse(output.startsWith("ERROR:"), output);

            assertTrue(waitUntil(() -> commands.hasRunningInWorkspace(worktree), 20_000),
                "子代理后台命令必须登记在 worktree 下");
            IllegalStateException blocked =
                assertThrows(IllegalStateException.class, () -> worktrees.remove(worktree, true));
            assertTrue(blocked.getMessage().contains("后台命令"), blocked.getMessage());
            assertTrue(Files.isDirectory(worktree), "仍有命令在跑时绝不能删掉 worktree");
        } finally {
            commands.close();
        }
        assertFalse(commands.hasRunningInWorkspace(worktree), "命令结束后不应再拦截");
    }

    private WorkspaceToolFactory factory(Path workspace) {
        AgentProperties props =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 2, 60_000, false);
        return new WorkspaceToolFactory(props, new WebSearchProperties(false, "", "", ""), SnapshotSink.none(), mapper);
    }

    /** Windows 没有 sleep：用 ping 制造同样的长阻塞，两端都是系统自带命令，不依赖 shell 内建。 */
    private static String blockingCommand() {
        return HostOs.isWindows() ? "ping -n 30 127.0.0.1" : "sleep 30";
    }

    private static RunCommandTool runCommand(ToolRegistry tools) {
        return tools.tools().stream()
            .filter(RunCommandTool.class::isInstance)
            .map(RunCommandTool.class::cast)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("子代理工具表里没有 run_command"));
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier condition, long timeoutMillis)
        throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(50);
        }
        return condition.getAsBoolean();
    }

    private static boolean gitAvailable() {
        try {
            return new ProcessBuilder("git", "--version").start().waitFor(20, TimeUnit.SECONDS);
        } catch (Exception missing) {
            return false;
        }
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " 失败：" + output);
        }
    }
}
