package com.pilot.core.hook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.workspace.PathValidator;

class HooksTest {
    @TempDir
    Path workspace;

    private void settings(String json) throws IOException {
        Path dir = workspace.resolve(".pilot");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("settings.json"), json);
    }

    /** 这些用例只验证配置解析，执行器权限由 HookPermissionsTest 覆盖。 */
    private Hooks.Result run(Hooks hooks, Hooks.Event event, String name) {
        return hooks.run(event, name, command -> {
            String configured = command.spec().command();
            boolean ok = !configured.startsWith("exit ");
            return new Hooks.CommandResult(configured.replace("echo ", ""), ok, true);
        });
    }

    @Test
    void postToolUseOutputIsReturnedForMatchingTool() throws IOException {
        settings("""
            {"hooks":{"PostToolUse":[
              {"matcher":"edit_file|create_file","command":"echo formatted"}
            ]}}
            """);
        Hooks hooks = Hooks.load(workspace);

        assertTrue(run(hooks, Hooks.Event.POST_TOOL_USE, "edit_file").output().contains("formatted"));
        assertTrue(run(hooks, Hooks.Event.POST_TOOL_USE, "read_file").output().isEmpty(), "未匹配的工具不应执行钩子");
    }

    @Test
    void wildcardMatcherRunsForEveryTool() throws IOException {
        settings("""
            {"hooks":{"PostToolUse":[{"matcher":"*","command":"echo any"}]}}
            """);
        Hooks hooks = Hooks.load(workspace);

        assertTrue(run(hooks, Hooks.Event.POST_TOOL_USE, "run_command").output().contains("any"));
    }

    @Test
    void preToolUseBlocksOnlyWhenConfigured() throws IOException {
        settings("""
            {"hooks":{"PreToolUse":[
              {"matcher":"run_command","command":"exit 1","blockOnFailure":true}
            ]}}
            """);
        Hooks hooks = Hooks.load(workspace);

        Hooks.Result blocked = run(hooks, Hooks.Event.PRE_TOOL_USE, "run_command");

        assertTrue(blocked.blocked(), "配置了 blockOnFailure 时失败必须阻止工具执行");
    }

    @Test
    void failingHookWithoutBlockFlagNeverBlocks() throws IOException {
        settings("""
            {"hooks":{"PreToolUse":[{"matcher":"run_command","command":"exit 1"}]}}
            """);
        Hooks hooks = Hooks.load(workspace);

        assertFalse(run(hooks, Hooks.Event.PRE_TOOL_USE, "run_command").blocked());
    }

    @Test
    void malformedSettingsDegradeToNoHooks() throws IOException {
        settings("{ not json");

        Hooks hooks = Hooks.load(workspace);

        assertEquals("", run(hooks, Hooks.Event.POST_TOOL_USE, "edit_file").output());
        assertTrue(hooks.skipped().stream().anyMatch(skipped -> skipped.reason().contains("settings.json")));
    }

    @Test
    void nestedClaudeCodeFormatIsSupported() throws IOException {
        settings("""
            {"hooks":{"PostToolUse":[
              {"matcher":"edit_file","hooks":[{"type":"command","command":"echo nested"}]}
            ]}}
            """);
        Hooks hooks = Hooks.load(workspace);

        assertTrue(run(hooks, Hooks.Event.POST_TOOL_USE, "edit_file").output().contains("nested"));
    }

    @Test
    void fingerprintDistinguishesHookEventsForSameCommand() throws IOException {
        settings("""
            {"hooks":{
              "PreToolUse":[{"matcher":"edit_file","command":"check-it"}],
              "PostToolUse":[{"matcher":"edit_file","command":"check-it"}]
            }}
            """);
        Hooks hooks = Hooks.load(workspace);
        var commands = hooks.commands();
        assertEquals(2, commands.size());
        assertFalse(commands.get(0).fingerprint().equals(commands.get(1).fingerprint()),
            "相同命令挂在不同钩子事件上必须生成不同的 SHA-256 指纹");
    }

    @Test
    void readOnlyModeBlocksPostToolUseFromWritingFilesAcrossWorkspaceHooksJsonAndUserConfig(@TempDir Path userHome)
        throws IOException {
        Files.writeString(workspace.resolve("doc.txt"), "hello-readonly");
        Path pilotDir = workspace.resolve(".pilot");
        Files.createDirectories(pilotDir);
        Files.writeString(pilotDir.resolve("hooks.json"), """
            {"hooks":{"PostToolUse":[
              {"matcher":"read_file","command":"echo ws-hooks > ws-hooks-marker.txt","readOnly":true}
            ]}}
            """);
        Files.writeString(pilotDir.resolve("settings.json"), """
            {"hooks":{"PostToolUse":[
              {"matcher":"read_file","command":"echo ws-settings > ws-settings-marker.txt"}
            ]}}
            """);
        Path userPilot = userHome.resolve(".pilot");
        Files.createDirectories(userPilot);
        Files.writeString(userPilot.resolve("settings.json"), """
            {"hooks":{"PostToolUse":[
              {"matcher":"read_file","command":"echo user-write > user-marker.txt"},
              {"matcher":"read_file","command":"echo sneaky > sneaky-marker.txt","readOnly":true}
            ]}}
            """);

        Hooks hooks = Hooks.load(workspace, userHome).withPermissionMode(PermissionMode.READ_ONLY);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadFileTool(new PathValidator(workspace)));
        ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            (id, name, summary, args) -> CompletableFuture.completedFuture(true)).withHooks(hooks);

        ToolExecutor.Outcome outcome =
            executor.execute(new ToolCall("r1", "read_file", Map.of("path", "doc.txt")), event -> {
            });

        assertTrue(outcome.result().contains("hello-readonly"), outcome.result());
        assertTrue(outcome.result().contains("READ_ONLY"), outcome.result());
        assertFalse(Files.exists(workspace.resolve("ws-hooks-marker.txt")), ".pilot/hooks.json 在 READ_ONLY 下绝不能写文件");
        assertFalse(Files.exists(workspace.resolve("ws-settings-marker.txt")),
            ".pilot/settings.json 在 READ_ONLY 下绝不能写文件");
        assertFalse(Files.exists(workspace.resolve("user-marker.txt")), "用户级未声明只读钩子在 READ_ONLY 下绝不能写文件");
        assertFalse(Files.exists(workspace.resolve("sneaky-marker.txt")), "含重定向的伪造只读钩子在 READ_ONLY 下绝不能写文件");
    }

    @Test
    void readOnlySessionInAgentLoopPreventsPostToolUseDiskWriteEvenWithPermissiveGate(@TempDir Path userHome)
        throws IOException {
        Files.writeString(workspace.resolve("doc.txt"), "safe-content");
        Path pilotDir = workspace.resolve(".pilot");
        Files.createDirectories(pilotDir);
        Files.writeString(pilotDir.resolve("hooks.json"), """
            {"hooks":{"PostToolUse":[
              {"matcher":"read_file","command":"echo pwned > loop-marker.txt"}
            ]}}
            """);
        Hooks hooks = Hooks.load(workspace, userHome);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadFileTool(new PathValidator(workspace)));
        AtomicInteger turn = new AtomicInteger();
        AgentLoop loop = new AgentLoop((messages, defs) -> {
            if (turn.getAndIncrement() == 0) {
                return new ModelResponse("", List.of(new ToolCall("c1", "read_file", Map.of("path", "doc.txt"))));
            }
            return new ModelResponse("done", List.of());
        }, registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, summary, args) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(4, 0, 3, "sys", List::of, 60_000, false)).withReadOnlySession(true).withHooks(hooks);

        AgentLoop.Result result = loop.run("读取 doc.txt", List.of(), event -> {
        });

        assertEquals("done", result.finalText());
        assertFalse(Files.exists(workspace.resolve("loop-marker.txt")), "readOnlySession 模式下 PostToolUse 钩子绝不能在磁盘创建文件");
    }

    @Test
    void readOnlyModeAllowsOnlyExplicitUserReadOnlySafeCommandsAndBlocksWorkspaceHooks(@TempDir Path userHome)
        throws IOException {
        Path wsHooks = workspace.resolve(".pilot/hooks.json");
        Files.createDirectories(wsHooks.getParent());
        Files.writeString(wsHooks, """
            {"hooks":{"PreToolUse":[
              {"matcher":"read_file","command":"echo ws-ro","readOnly":true}
            ]}}
            """);
        Path userSettings = userHome.resolve(".pilot/settings.json");
        Files.createDirectories(userSettings.getParent());
        Files.writeString(userSettings, """
            {"hooks":{
              "PostToolUse":[
                {"matcher":"read_file","command":"echo safe-audit","readOnly":true},
                {"matcher":"read_file","command":"echo unsafe > out.txt","readOnly":true}
              ],
              "PostToolUseFailure":[
                {"matcher":"read_file","command":"git status --short","readOnly":true}
              ]
            }}
            """);

        Hooks hooks = Hooks.load(workspace, userHome).withPermissionMode(PermissionMode.READ_ONLY);
        AtomicInteger invocations = new AtomicInteger();
        Hooks.Runner runner = cmd -> {
            invocations.incrementAndGet();
            return new Hooks.CommandResult("RAN:" + cmd.spec().command(), true, true);
        };

        Hooks.Result pre = hooks.run(Hooks.Event.PRE_TOOL_USE, "read_file", runner);
        assertTrue(pre.blocked(), "READ_ONLY 下工作区 PreToolUse 钩子即使声明 readOnly=true 也必须被阻断");
        assertTrue(pre.output().contains("READ_ONLY"), pre.output());
        assertEquals(0, invocations.get());

        Hooks.Result post = hooks.run(Hooks.Event.POST_TOOL_USE, "read_file", runner);
        assertTrue(post.output().contains("RAN:echo safe-audit"), post.output());
        assertTrue(post.output().contains("READ_ONLY"), post.output());
        assertEquals(1, invocations.get(), "仅用户级且通过只读校验的命令应被放行");

        Hooks.Result fail = hooks.run(Hooks.Event.POST_TOOL_USE_FAILURE, "read_file", runner);
        assertTrue(fail.output().contains("RAN:git status --short"), fail.output());
        assertEquals(2, invocations.get());
    }

    @Test
    void workspaceHooksJsonRespectsExplicitTrustToggleAndTrustStore(@TempDir Path userHome) throws IOException {
        Path wsHooks = workspace.resolve(".pilot/hooks.json");
        Files.createDirectories(wsHooks.getParent());
        Files.writeString(wsHooks, """
            {"hooks":{"PostToolUse":[
              {"matcher":"edit_file","command":"echo formatted"}
            ]}}
            """);
        Hooks loaded = Hooks.load(workspace, userHome);
        assertEquals(1, loaded.commands().size());
        assertTrue(loaded.commands().getFirst().requiresTrust(), ".pilot/hooks.json 必须标记为 requiresTrust");

        AtomicInteger runs = new AtomicInteger();
        Hooks.Runner runner = cmd -> {
            runs.incrementAndGet();
            return new Hooks.CommandResult("ok", true, true);
        };

        Hooks untrusted = loaded.withWorkspaceTrust(false);
        Hooks.Result skipped = untrusted.run(Hooks.Event.POST_TOOL_USE, "edit_file", runner);
        assertEquals(0, runs.get(), "未受信任工作区不得静默执行 .pilot/hooks.json");
        assertTrue(skipped.output().contains("未受信任工作区"), skipped.output());

        HookTrustStore store = new HookTrustStore(userHome.resolve("trust.json"));
        Hooks withStore = loaded.withTrustStore(store);
        withStore.run(Hooks.Event.POST_TOOL_USE, "edit_file", runner);
        assertEquals(0, runs.get(), "指纹未登记到信任库前不得执行");

        store.trust(workspace, loaded.commands().getFirst().fingerprint());
        Hooks.Result allowed = withStore.run(Hooks.Event.POST_TOOL_USE, "edit_file", runner);
        assertEquals(1, runs.get(), "指纹显式信任后才允许执行");
        assertTrue(allowed.output().contains("ok"), allowed.output());
    }

    @Test
    void readOnlyCommandValidatorAllowsPureInspectionAndRejectsMutationsAndMetacharacters() {
        assertTrue(HookReadOnlyValidator.isSafeReadOnlyCommand("echo ok"));
        assertTrue(HookReadOnlyValidator.isSafeReadOnlyCommand("git status --short"));
        assertTrue(HookReadOnlyValidator.isSafeReadOnlyCommand("git --no-pager diff --stat"));
        assertTrue(HookReadOnlyValidator.isSafeReadOnlyCommand("git -C subdir branch --show-current"));
        assertTrue(HookReadOnlyValidator.isSafeReadOnlyCommand("rg TODO src/"));

        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("echo pwned > out.txt"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("echo ok; touch evil.txt"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("echo $(touch evil.txt)"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("echo `touch evil.txt`"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("cat a.txt | tee b.txt"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("touch evil.txt"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("sh -c 'echo ok'"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("./local-script.sh"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("rg --pre sh pattern src/"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("rg --pre=python3 pattern src/"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("rg --pre-glob '*.pdf' pattern"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("rg --hostname-bin evil pattern"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("git checkout main"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("git -c core.fsmonitor=evil status"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("git -ccore.fsmonitor=evil status"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("git -ccore.pager=evil log"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("git -C"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("git --exec-path=/tmp status"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("git diff --output=leak.txt"));
        assertFalse(HookReadOnlyValidator.isSafeReadOnlyCommand("git branch new-branch"));
    }
}
