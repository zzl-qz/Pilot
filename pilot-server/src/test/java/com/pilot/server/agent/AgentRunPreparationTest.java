package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.RequestReport;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemoryPlanRepository;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.CoreToolExposure;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolCallScope;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.tool.file.ApplyPatchTool;
import com.pilot.core.tool.file.CreateFileTool;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.attachment.AttachmentLimits;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.multi.SubagentService;
import com.pilot.server.multi.WorkspaceOverviewService;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.pipeline.AgenticMapReduceRunner;
import com.pilot.server.pipeline.DeterministicSelectorEngine;
import com.pilot.server.pipeline.PipelineDefinition;
import com.pilot.server.pipeline.PipelineRunner;
import com.pilot.server.pipeline.PipelineStore;
import com.pilot.server.pipeline.SelectorDefinition;
import com.pilot.server.pipeline.SelectorStore;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.work.products.WorkProductService;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.json.JsonMapper;

class AgentRunPreparationTest {
    @TempDir
    Path workspace;

    @Test
    void preparesFromImmutableInputWithoutStartingRunService() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("test", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenReturn(new ToolRegistry());
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        TaskControlService taskControls = new TaskControlService(mapper, new PilotDataDir(workspace.toString()));
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, new PilotDataDir(workspace.toString())),
            new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, new PilotDataDir(workspace.toString())));
        List<Message> history = new ArrayList<>(List.of(Message.user("history")));
        List<String> deferred = new ArrayList<>(List.of("browser"));
        AgentRunPreparation.PreparationInput input = new AgentRunPreparation.PreparationInput(sessionId, "run",
            "request", null, false, history, false, null, false, Set.of(NativeCapability.WEB_SEARCH), deferred);
        history.add(Message.user("later"));
        deferred.add("mcp");

        try {
            AgentRunPreparation.PreparedRun prepared = preparation.prepare(input, (items, explanation) -> {
            }, ignored -> {
            });
            assertEquals(workspace, prepared.resolvedWorkspace());
            assertEquals(List.of("browser"), prepared.inheritedDeferredTools());
            assertEquals(1, input.history().size());
            assertThrows(UnsupportedOperationException.class, () -> input.deferredToolSnapshot().add("write"));
            assertThrows(UnsupportedOperationException.class, () -> prepared.availableTools().add("write"));
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void addsProjectFoldersAsExtraRoots() throws IOException {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        Path shared = Files.createDirectory(workspace.resolveSibling("shared-" + UUID.randomUUID()));
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        projects.create("prj_1", "多目录项目", List.of(workspace.toString(), shared.toString()), Instant.now());
        String sessionId = sessions.createSession("test", workspace.toString(), "prj_1").id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenReturn(new ToolRegistry());
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        TaskControlService taskControls = new TaskControlService(mapper, new PilotDataDir(workspace.toString()));
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, new PilotDataDir(workspace.toString())),
            new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, new PilotDataDir(workspace.toString())));
        preparation.setProjects(projects);
        AgentRunPreparation.PreparationInput input = new AgentRunPreparation.PreparationInput(sessionId, "run",
            "request", null, false, List.of(), false, null, false, Set.of(), List.of());

        try {
            AgentRunPreparation.PreparedRun prepared = preparation.prepare(input, (items, explanation) -> {
            }, ignored -> {
            });
            assertEquals(List.of(workspace.toRealPath(), shared.toRealPath()), prepared.workspaceValidator().roots());
            verify(toolFactory).registryFor(eq(workspace.toString()), eq(List.of(workspace, shared)),
                any(PlanSink.class));
        } finally {
            commandTasks.close();
            Files.deleteIfExists(shared);
        }
    }

    @Test
    void registersWorkspaceOverviewWhenTheServiceIsWired() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("test", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenReturn(new ToolRegistry());
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        TaskControlService taskControls = new TaskControlService(mapper, new PilotDataDir(workspace.toString()));
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, new PilotDataDir(workspace.toString())),
            new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, new PilotDataDir(workspace.toString())));
        preparation.setWorkspaceOverview(new WorkspaceOverviewService(new InMemorySessionRepository(),
            new RunRegistry(), commandTasks, new InMemoryProjectRepository()));
        AgentRunPreparation.PreparationInput input = new AgentRunPreparation.PreparationInput(sessionId, "run",
            "request", null, false, List.of(), false, null, false, Set.of(), List.of());

        try {
            AgentRunPreparation.PreparedRun prepared = preparation.prepare(input, (items, explanation) -> {
            }, ignored -> {
            });
            assertTrue(prepared.tools().find("workspace_overview").isPresent(), "workspace_overview 应已注册");
            assertTrue(prepared.tools().isDeferred("workspace_overview"), "workspace_overview 首轮应延迟加载");
            assertFalse(prepared.tools().names().contains("workspace_overview"), "未启用前不进入首轮 schema");
            assertEquals(List.of("workspace_overview"), prepared.tools().enable(List.of("workspace_overview")));
            assertTrue(prepared.tools().names().contains("workspace_overview"));
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void keepsSystemPromptByteIdenticalAcrossRunsWhenDeferredToolsAreActivated() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("cache-stable", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(inv -> {
            ToolRegistry reg = new ToolRegistry();
            PathValidator validator = new PathValidator(workspace);
            reg.register(new ReadFileTool(validator));
            reg.register(new EditFileTool(validator));
            return reg;
        });
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        TaskControlService taskControls = new TaskControlService(mapper, new PilotDataDir(workspace.toString()));
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, new PilotDataDir(workspace.toString())),
            new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, new PilotDataDir(workspace.toString())));

        try {
            var run1 = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "run1", "分析代码", null,
                false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                });
            var run2 =
                preparation.prepare(
                    new AgentRunPreparation.PreparationInput(sessionId, "run2", "继续分析", null, true, List.of(), false,
                        null, false, Set.of(), List.of("browser", "publish_artifact", "git_status")),
                    (items, explanation) -> {
                    }, ignored -> {
                    });

            assertEquals(run1.systemPrompt(), run2.systemPrompt(), "跨 run 继承已启用延迟工具不得改写顶层 systemPrompt");
            assertTrue(preparation.currentTaskContext(sessionId).contains(workspace.getFileName().toString()),
                "工作区名应随动态任务上下文下发，而非硬编码在静态系统前缀开头");
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void taskContextSourceFreezesInitialPlanSnapshotSoUpdatePlanDoesNotDuplicateContext() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("stable-plan", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1,
            60_000, false, false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        TaskControlService taskControls = new TaskControlService(mapper, new PilotDataDir(workspace.toString()));
        taskControls.start(sessionId, "保持任务上下文稳定，不要因为 update_plan 反复复制整份目标", List.of(), List.of());
        InMemoryPlanRepository plans = new InMemoryPlanRepository();
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, new PilotDataDir(workspace.toString())), plans, mapper,
            new SkillService(new SkillProperties(false, null), properties, new PilotDataDir(workspace.toString())));
        try {
            var run1Source = preparation.taskContextSource(sessionId);
            String beforeUpdate = run1Source.get();
            plans.save(sessionId, List.of(new PlanItem("检查代码", "in_progress"), new PlanItem("运行测试", "pending")));
            String afterUpdate = run1Source.get();
            assertEquals(beforeUpdate, afterUpdate, "同一次运行中更新计划不得改写 taskContextSource 导致重复塞入持久历史");

            // 下一轮续跑/重启启动时应能看到上一轮保存的未完成计划
            String resumedContext = preparation.taskContextSource(sessionId).get();
            assertTrue(resumedContext.contains("检查代码") && resumedContext.contains("运行测试"), resumedContext);
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void declarationsTrackUnconditionalDenialsWithoutChangingExecutionOrHistory() throws IOException {
        PermissionRuleStore.saveWorkspaceDenyAsk(workspace,
            List.of("APPLY_PATCH", "delete_file", "spawn_agent", "edit_file(private/**)", "WEB_SEARCH"),
            List.of("run_command", "read_file", "web_fetch(https://example.test)"));
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("filtered", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), PermissionMode.ASK, 8, 3, 5, 300, 1,
            60_000, false, false, null, null, null, null, null, null, null, null, null, null);
        PilotDataDir data = new PilotDataDir(workspace.toString());
        RunSnapshotService snapshots = new RunSnapshotService(mapper, data);
        WorkspaceToolFactory factory =
            new WorkspaceToolFactory(properties, new WebSearchProperties(false, "", "", ""), snapshots, mapper);
        factory.setDataDir(data);
        var history = List.of(Message.assistant("", List.of(new ToolCall("old", "delete_file", Map.of("path", "x")))),
            Message.tool("old", "done"));
        var input = new AgentRunPreparation.PreparationInput(sessionId, "run_policy", "允许使用 apply_patch", null, true,
            history, false, null, false, Set.of(NativeCapability.WEB_SEARCH, NativeCapability.WEB_FETCH),
            List.of("delete_file"));
        try (var tasks = new CommandTaskManager(workspace.resolve("commands"), mapper)) {
            var preparation = new AgentRunPreparation(sessions, factory, properties,
                new TaskControlService(mapper, data), tasks, snapshots, new InMemoryPlanRepository(), mapper,
                new SkillService(new SkillProperties(false, null), properties, data));
            var run = preparation.prepare(input, (items, explanation) -> {
            }, ignored -> {
            });
            ToolRegistry tools = run.tools();
            List<String> names = tools.definitions().stream().map(d -> d.name()).toList();
            assertFalse(names.contains("apply_patch"));
            assertFalse(names.contains("delete_file"));
            assertFalse(run.availableTools().contains("spawn_agent"));
            assertFalse(run.availableTools().contains("web_search"));
            assertFalse(run.availableTools().contains("web_fetch"));
            assertFalse(run.systemPrompt().contains("spawn_agent"));
            assertTrue(names.containsAll(List.of("edit_file", "run_command", "read_file")));
            assertEquals(history, input.history());
            var gate = preparation.withWorkspaceRules(new PolicyPermissionGate(PermissionMode.AUTO), workspace);
            assertTrue(gate.fullyPermissive(), "工作区规则包装门必须透传 AUTO，否则 ToolExecutor 会重新弹审批");
            var patch = tools.find("apply_patch").orElseThrow();
            var call = new ToolCall("new", "apply_patch", Map.of("patch", ""));
            assertEquals(PermissionDecision.DENY, gate.check(call, patch).decision());

            ModelClient endpoint = new ModelClient() {
                @Override
                public Set<NativeCapability> nativeCapabilities() {
                    return input.nativeCapabilities();
                }

                @Override
                public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                    throw new AssertionError("不应请求真实模型");
                }
            };
            var client = preparation.meteredMainClient(run, endpoint, sessionId, input.runId(), ignored -> {
            });
            assertTrue(client.nativeCapabilities().isEmpty());
            PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("web_fetch(https://example.test)"), List.of());
            assertEquals(Set.of(NativeCapability.WEB_SEARCH), client.nativeCapabilities());
            PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of(), List.of("*"));
            assertTrue(client.nativeCapabilities().isEmpty());
            PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("apply_patch(private/**)"), List.of());
            assertEquals(input.nativeCapabilities(), client.nativeCapabilities());
            assertEquals(List.of("apply_patch"), tools.enable(List.of("apply_patch")),
                "解除无条件拒绝后，延迟工具 apply_patch 应可正常按需开启");
            assertTrue(tools.names().contains("apply_patch"));
            assertEquals(PermissionDecision.ALLOW, gate.check(call, patch).decision());
        }
    }

    @Test
    void fullWorkspacePreparationConvergesFirstTurnCoreToolSurfaceToLeanOrthogonalPrimitives() throws IOException {
        Files.createDirectory(workspace.resolve(".git"));
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("lean-tools", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        RunSnapshotService snapshots = new RunSnapshotService(mapper, dataDir);
        WorkspaceToolFactory realFactory =
            new WorkspaceToolFactory(properties, new WebSearchProperties(false, "", "", ""), snapshots, mapper);
        realFactory.setDataDir(dataDir);
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, realFactory, properties, taskControls,
            commandTasks, snapshots, new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));
        preparation.setWorkspaceOverview(new WorkspaceOverviewService(new InMemorySessionRepository(),
            new RunRegistry(), commandTasks, new InMemoryProjectRepository()));

        try {
            var prepared = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "run_lean", "排查接口逻辑",
                null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                });
            List<String> coreNames = prepared.tools().definitions().stream().map(d -> d.name()).toList();
            for (String coreTool : List.of("read_file", "list_dir", "glob_files", "search_text", "edit_file",
                "create_file", "write_file", "delete_file", "move_file", "run_command", "manage_service",
                "command_status", "command_logs", "stop_command", "git_status", "git_diff", "update_plan",
                "enable_tools")) {
                assertTrue(coreNames.contains(coreTool), "日常高频核心工具首轮必须直接暴露：" + coreTool);
            }
            assertFalse(prepared.tools().isDeferred("code_diagnostics"), "code_diagnostics 首轮不应延迟加载");
            // 低频/重叠延迟工具依然完整注册在 ToolRegistry 中，可随时通过 enable_tools 或直调激活
            for (String deferred : List.of("apply_patch", "anchored_edit", "command_tasks", "command_input",
                "code_symbol", "read_symbol", "impact_radius", "git_log", "git_branch", "git_commit", "git_stash",
                "web_search", "web_fetch", "read_task_history", "workspace_overview", "process_list")) {
                assertTrue(prepared.tools().find(deferred).isPresent(), "延迟工具必须保持已注册：" + deferred);
                assertFalse(coreNames.contains(deferred), "延迟工具首轮不应暴露：" + deferred);
            }
            // 直调延迟工具自动激活且不改变前段核心工具顺序
            prepared.tools().enableIfDeferred("command_tasks");
            prepared.tools().enableIfDeferred("web_fetch");
            List<String> afterActivate = prepared.tools().definitions().stream().map(d -> d.name()).toList();
            assertEquals(coreNames, afterActivate.subList(0, coreNames.size()));
            assertEquals(List.of("command_tasks", "web_fetch"),
                afterActivate.subList(coreNames.size(), afterActivate.size()));
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void planModeStripsAllWriteToolsAndMarksReadOnlySession() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("plan-mode", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(invocation -> {
            ToolRegistry registry = new ToolRegistry();
            PathValidator validator = new PathValidator(workspace);
            registry.register(new ReadFileTool(validator));
            registry.register(new EditFileTool(validator));
            return registry;
        });
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        TaskControlService taskControls = new TaskControlService(mapper, new PilotDataDir(workspace.toString()));
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, new PilotDataDir(workspace.toString())),
            new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, new PilotDataDir(workspace.toString())));

        try {
            AgentRunPreparation.PreparationInput planInput = new AgentRunPreparation.PreparationInput(sessionId,
                "run_plan", "请修复并重构认证模块", null, false, List.of(), false, null, false, Set.of(), List.of("browser"));
            AgentRunPreparation.PreparedRun planPrepared = preparation.prepare(planInput, (items, explanation) -> {
            }, ignored -> {
            }, true);
            assertTrue(planPrepared.planMode());
            assertTrue(planPrepared.tools().tools().stream().noneMatch(t -> t instanceof WritesFiles),
                "plan 模式不得保留任何写文件工具");
            assertFalse(planPrepared.tools().find("edit_file").isPresent());
            assertTrue(planPrepared.tools().find("read_file").isPresent());
            assertTrue(planPrepared.tools().enable(List.of("edit_file", "browser")).isEmpty(),
                "被剥离的工具不得通过 enable_tools 重新开启");
            assertTrue(planPrepared.systemPrompt().contains("只读分析与规划模式（plan）"));

            AgentRunPreparation.PreparationInput actInput = new AgentRunPreparation.PreparationInput(sessionId,
                "run_act", "请修复并重构认证模块", null, false, List.of(), false, null, false, Set.of(), List.of());
            AgentRunPreparation.PreparedRun actPrepared = preparation.prepare(actInput, (items, explanation) -> {
            }, ignored -> {
            }, false);
            assertFalse(actPrepared.planMode());
            assertTrue(actPrepared.tools().find("edit_file").isPresent(), "默认 act 模式应保留写文件工具");
            assertFalse(actPrepared.systemPrompt().contains("record_hypothesis"));

            AgentRunPreparation.PreparationInput boostInput = new AgentRunPreparation.PreparationInput(sessionId,
                "run_boost", "/boost 排查请求重复", null, false, List.of(), false, null, false, Set.of(), List.of());
            AgentRunPreparation.PreparedRun boost = preparation.prepare(boostInput, (items, explanation) -> {
            }, ignored -> {
            }, false);
            assertTrue(boost.boostMode());
            assertTrue(boost.systemPrompt().contains("evidenceCallId"));
            assertTrue(boost.systemPrompt().contains("证伪"));

            AgentRunPreparation.PreparationInput browserInput = new AgentRunPreparation.PreparationInput(sessionId,
                "run_browser", "/browser 检查首页布局", null, false, List.of(), false, null, false, Set.of(), List.of());
            AgentRunPreparation.PreparedRun browserPrepared =
                preparation.prepare(browserInput, (items, explanation) -> {
                }, ignored -> {
                }, false);
            assertTrue(browserPrepared.browserMode());
            assertTrue(browserPrepared.availableTools().contains("browser_agent"));
            assertTrue(browserPrepared.systemPrompt().contains("/browser"));

            AgentRunPreparation.PreparationInput browserInPlan =
                new AgentRunPreparation.PreparationInput(sessionId, "run_browser_plan", "/browser 检查首页布局", null, false,
                    List.of(), false, null, false, Set.of(), List.of("browser_agent"));
            AgentRunPreparation.PreparedRun browserPlanPrepared =
                preparation.prepare(browserInPlan, (items, explanation) -> {
                }, ignored -> {
                }, true);
            assertFalse(browserPlanPrepared.browserMode());
            assertFalse(browserPlanPrepared.availableTools().contains("browser_agent"));
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void deliverablesSectionStaysEnabledAndByteStableWhenWorkProductsConfigured() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("deliverables-stable", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(inv -> {
            ToolRegistry reg = new ToolRegistry();
            reg.register(new ReadFileTool(new PathValidator(workspace)));
            return reg;
        });
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));
        preparation.setWorkProducts(mock(WorkProductService.class), null);

        try {
            var run1 = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r1", "生成季度报告", null,
                false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                });
            var run2 = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r2", "补充表格", null, true,
                List.of(), false, null, false, Set.of(), List.of("publish_artifact")), (items, explanation) -> {
                }, ignored -> {
                });
            var planRun = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r3", "只规划", null,
                false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                }, true);

            assertTrue(run1.systemPrompt().contains("publish_artifact"), "配置 workProducts 时主会话应包含 deliverables 交付规范");
            assertTrue(run1.systemPrompt().contains("propose_skill"), "deliverables 中的技能审批安全边界不得丢失");
            assertEquals(run1.systemPrompt(), run2.systemPrompt(), "跨 run 激活 publish_artifact 不得造成 systemPrompt 漂移");
            assertFalse(planRun.systemPrompt().contains("## 调研与文档任务"), "plan 模式剥离 publish_artifact 后不应注入交付写段");
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void reviewModeAndScopedSubagentExposeWhitelistedWebSearchWithoutEnableTools() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("review-search", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        RunSnapshotService snapshots = new RunSnapshotService(mapper, dataDir);
        WorkspaceToolFactory realFactory =
            new WorkspaceToolFactory(properties, new WebSearchProperties(false, "", "", ""), snapshots, mapper);
        realFactory.setDataDir(dataDir);
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, realFactory, properties, taskControls,
            commandTasks, snapshots, new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));

        try {
            var review =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_rev", "/review 核对改动", null,
                    false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                    }, ignored -> {
                    });
            assertTrue(review.review().active());
            assertTrue(review.tools().definitions().stream().anyMatch(d -> "web_search".equals(d.name())),
                "review 模式白名单放行 web_search 时必须直接暴露 schema");
            assertTrue(review.tools().definitions().stream().anyMatch(d -> "web_fetch".equals(d.name())),
                "review 模式白名单放行 web_fetch 时必须直接暴露 schema");

            var scope = AgentScope.readOnly(List.of(), List.of())
                .withTools(List.of("read_file", "web_search", "web_fetch"), List.of());
            ToolRegistry scoped = realFactory.scopedLocalRegistryFor(workspace.toString(), scope, List.of(), true);
            assertTrue(scoped.definitions().stream().anyMatch(d -> "web_search".equals(d.name())),
                "显式白名单包含 web_search 的窄白名单子代理必须直接暴露 web_search");
            assertTrue(scoped.definitions().stream().anyMatch(d -> "web_fetch".equals(d.name())),
                "显式白名单包含 web_fetch 的窄白名单子代理必须直接暴露 web_fetch");
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void attachmentContextPreEnablesReadAttachmentOnFirstTurnForImagesAndSavedFiles() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("attach-preenable", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(inv -> {
            ToolRegistry reg = new ToolRegistry();
            reg.register(new ReadFileTool(new PathValidator(workspace)));
            return reg;
        });
        Tool stubReadAttachment = new Tool() {
            @Override
            public String name() {
                return "read_attachment";
            }

            @Override
            public String description() {
                return "读取附件";
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                return "ok";
            }
        };
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of(stubReadAttachment));
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));

        try {
            // 1. 首轮携带图片附件即刻预激活 read_attachment，次轮工具定义零漂移
            var imgTurn1 = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_img1", "看这张截图",
                null, false, List.of(), false, null, false, Set.of(), List.of(), true), (items, explanation) -> {
                }, ignored -> {
                });
            List<String> turn1Tools = imgTurn1.tools().definitions().stream().map(d -> d.name()).toList();
            assertTrue(turn1Tools.contains("read_attachment"), "首轮带图片附件必须立即可见 read_attachment");

            List<Message> turn2History = List.of(new Message("user", "看这张截图", List.of(), null,
                List.of(new Attachment("a.png", "image/png", "/tmp/a.png"))));
            var imgTurn2 =
                preparation.prepare(
                    new AgentRunPreparation.PreparationInput(sessionId, "r_img2", "继续分析", null, false, turn2History,
                        false, null, false, Set.of(), imgTurn1.tools().enabledDeferredTools(), false),
                    (items, explanation) -> {
                    }, ignored -> {
                    });
            List<String> turn2Tools = imgTurn2.tools().definitions().stream().map(d -> d.name()).toList();
            assertEquals(turn1Tools, turn2Tools, "首轮预激活后次轮工具定义不得发生 tools_changed 漂移");

            // 2. 首轮非图片落盘附件（PDF/大文本）通过正文落盘提示即刻预激活 read_attachment
            String savedPrompt =
                "请总结文档\n\n[附件 report.pdf (application/pdf) 已保存到 /tmp/report.pdf，可用 read_attachment 读取]";
            var pdfTurn1 =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_pdf1", savedPrompt, null,
                    false, List.of(), false, null, false, Set.of(), List.of(), false), (items, explanation) -> {
                    }, ignored -> {
                    });
            assertTrue(pdfTurn1.tools().names().contains("read_attachment"), "非图片落盘附件首轮必须预激活 read_attachment");
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void explicitGoalAndSlashPlanWireProtocolAndRespectPrecedence() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("goal-and-slash-plan", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(invocation -> {
            ToolRegistry registry = new ToolRegistry();
            PathValidator validator = new PathValidator(workspace);
            registry.register(new ReadFileTool(validator));
            registry.register(new EditFileTool(validator));
            return registry;
        });
        when(toolFactory.scopedLocalRegistryFor(anyString(), any(AgentScope.class), anyList(), eq(true)))
            .thenAnswer(invocation -> {
                ToolRegistry registry = new ToolRegistry();
                registry.register(new ReadFileTool(new PathValidator(workspace)));
                return registry;
            });
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));

        try {
            // 1. /goal 首轮激活并注入 goal/protocol，且跨轮续跑保持 systemPrompt 逐字节一致
            var goalTurn1 =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_goal_1", "/goal 重构调度器并补齐单测",
                    null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                    }, ignored -> {
                    }, false);
            assertTrue(goalTurn1.goalMode().active());
            assertEquals("重构调度器并补齐单测", goalTurn1.goalMode().prompt());
            assertFalse(goalTurn1.planMode());
            assertTrue(goalTurn1.systemPrompt().contains("/goal` 持续目标模式协议"));
            assertTrue(goalTurn1.systemPrompt().contains("update_plan"));
            assertTrue(goalTurn1.systemPrompt().contains("spawn_agent"));

            var goalContinue = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_goal_2", null,
                null, true, List.of(), false, "/goal 重构调度器并补齐单测", false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                }, false);
            assertTrue(goalContinue.goalMode().active());
            assertEquals("重构调度器并补齐单测", goalContinue.goalMode().prompt());
            assertEquals(goalTurn1.systemPrompt(), goalContinue.systemPrompt(), "显式 /goal 续跑必须保持系统提示词逐字节一致，不击穿前缀缓存");

            // 2. /plan 斜杠命令即使 requestedPlanMode=false 也进入只读规划模式并剥离全部写工具
            var slashPlan =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_splan", "/plan 梳理认证与权限改造方案",
                    null, false, List.of(), false, null, false, Set.of(), List.of("browser")), (items, explanation) -> {
                    }, ignored -> {
                    }, false);
            assertTrue(slashPlan.planMode());
            assertFalse(slashPlan.goalMode().active());
            assertTrue(slashPlan.tools().tools().stream().noneMatch(t -> t instanceof WritesFiles),
                "/plan 必须从源头剥离写文件工具");
            assertFalse(slashPlan.tools().find("edit_file").isPresent());
            assertTrue(slashPlan.tools().enable(List.of("edit_file", "browser")).isEmpty());
            assertTrue(slashPlan.systemPrompt().contains("只读分析与规划模式（plan）"));
            assertFalse(slashPlan.systemPrompt().contains("/goal` 持续目标模式协议"));

            // 3. /planx 不是 /plan 命令，保持普通写模式
            var planCollision =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_planx", "/planx 梳理认证模块",
                    null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                    }, ignored -> {
                    }, false);
            assertFalse(planCollision.planMode());
            assertTrue(planCollision.tools().find("edit_file").isPresent());

            // 4. requestedPlanMode=true 时 /goal 不覆盖只读规划模式
            var goalInPlan = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_goal_plan",
                "/goal 尝试在只读模式激活目标", null, false, List.of(), false, null, false, Set.of(), List.of()),
                (items, explanation) -> {
                }, ignored -> {
                }, true);
            assertTrue(goalInPlan.planMode());
            assertFalse(goalInPlan.goalMode().active());
            assertFalse(goalInPlan.systemPrompt().contains("/goal` 持续目标模式协议"));

            // 5. /review 保持独立审查优先级，不受 requestedPlanMode 或 goal 干扰
            var reviewRun =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_rev_plan", "/review 核对改动",
                    null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                    }, ignored -> {
                    }, true);
            assertTrue(reviewRun.review().active());
            assertFalse(reviewRun.planMode());
            assertFalse(reviewRun.goalMode().active());
            assertFalse(reviewRun.systemPrompt().contains("/goal` 持续目标模式协议"));

            // 6. 普通消息保持非 goal、非 plan
            var normal = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_normal", "普通修复请求",
                null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                }, false);
            assertFalse(normal.planMode());
            assertFalse(normal.goalMode().active());
            assertFalse(normal.systemPrompt().contains("/goal` 持续目标模式协议"));
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void mainAgentExposesOnlyBrowserAgentAndNeverRawBrowserTool() {
        withBrowserAgent((messages, defs) -> new ModelResponse("ok", List.of()), mock(BrowserRuntime.class), run -> {
            var prepared = run.prepared();
            assertTrue(prepared.tools().find(ToolNames.BROWSER_AGENT).isPresent(),
                "主代理注册表必须包含 browser_agent（默认延迟加载，直调或 /browser 时激活）");
            assertFalse(prepared.tools().names().contains(ToolNames.BROWSER_AGENT),
                "非 /browser 常规会话首轮不应常驻展开 browser_agent schema");
            assertFalse(prepared.systemPrompt().contains("## 浏览器任务委派"), "非 /browser 常规会话首轮不应注入浏览器长提示段落");
            assertFalse(prepared.tools().find(ToolNames.BROWSER).isPresent(), "主代理注册表不得暴露裸 browser 工具");
            assertTrue(prepared.tools().enable(List.of(ToolNames.BROWSER)).isEmpty(),
                "主代理即使尝试 enable_tools 也不能启用裸 browser");
            assertEquals(List.of(ToolNames.BROWSER_AGENT), prepared.tools().enable(List.of(ToolNames.BROWSER_AGENT)),
                "显式按需启用 browser_agent 后应立即可用");
        });
    }

    private static final String BROWSER_GOAL = "用浏览器点击保存后确认显示“保存成功”";

    @ParameterizedTest
    @ValueSource(strings = {"text", "wrong", "otherTab", "missingTab", "visible"})
    void browserSubagentSuppliesOnlyHostObservationsToGoal(String mode) {
        BrowserRuntime runtime = mock(BrowserRuntime.class);
        List<String> calls = new ArrayList<>();
        String page = mode.equals("wrong") ? "页面仍在加载" : "状态栏 保存成功";
        when(runtime.execute(anyString(), any(), any(Duration.class))).thenAnswer(inv -> {
            Map<String, Object> command = inv.getArgument(1);
            String action = (String)command.get("op");
            calls.add(action);
            boolean clicked = "click".equals(action);
            String tab = mode.equals("otherTab") && !clicked ? "tab-2" : "tab-1";
            return new BrowserBackend.Reply(clicked ? "已点击 #save" : page, null,
                Map.of("url", "http://127.0.0.1:5173/", "tabId", mode.equals("missingTab") ? "" : tab));
        });
        var turn = new AtomicInteger();
        ModelClient child = (messages, defs) -> switch (mode.equals("text") ? -1 : turn.getAndIncrement()) {
            case 0 -> new ModelResponse("", List
                .of(new ToolCall("child-click", ToolNames.BROWSER, Map.of("action", "click", "selector", "#save"))));
            case 1 -> new ModelResponse("",
                List.of(new ToolCall("child-snapshot", ToolNames.BROWSER, Map.of("action", "snapshot"))));
            default -> new ModelResponse("我已点击保存并看到保存成功。", List.of());
        };
        withBrowserAgent(child, runtime, run -> {
            var policy = run.policy();
            policy.beforeRequest(List.of(Message.user(BROWSER_GOAL)));
            ToolCall call = new ToolCall("parent-browser", ToolNames.BROWSER_AGENT, Map.of("task", BROWSER_GOAL));
            policy.beforeTool(call);
            String output;
            ToolCallScope.bind(call.callId());
            try {
                output = run.prepared().tools().find(call.name()).orElseThrow().execute(call.args());
            } finally {
                ToolCallScope.clear();
            }
            policy.observed(call, new ToolExecutor.Outcome(call.name(), output, null, null));
            assertTrue(output.contains("保存成功"), output);
            var evidence = run.tasks().load(run.sessionId()).execution().evidence();
            var actions = evidence.stream().filter(e -> ToolNames.BROWSER.equals(e.tool())).toList();
            List<String> expected = mode.equals("text") ? List.of() : List.of("click", "snapshot");
            assertEquals(expected, calls, output);
            assertEquals(expected, actions.stream().map(TaskControlService.Evidence::target).toList(),
                evidence.toString());
            if (!actions.isEmpty()) {
                assertTrue(actions.getLast().result().contains(page), actions.toString());
            }
            assertEquals(mode.equals("visible"), GoalEvidence.observationGap(BROWSER_GOAL, evidence) == null,
                evidence.toString());
        });
    }

    private record BrowserRun(AgentRunPreparation.PreparedRun prepared, TaskControlService tasks,
        GoalExecutionPolicy policy, String sessionId) {
    }

    @ParameterizedTest
    @CsvSource({"AUTO, AUTO_EDIT, false, false, 1, 0", "AUTO, READ_ONLY, false, true, 0, 0",
        "READ_ONLY, AUTO, false, false, 0, 1", "READ_ONLY, READ_ONLY, true, false, 0, 1"})
    void goalAndBrowserUseTheEffectiveRunPermission(PermissionMode global, PermissionMode session, boolean fullAccess,
        boolean readOnly, int expectedApprovals, int expectedUploads) throws IOException {
        Files.writeString(workspace.resolve("sample.txt"), "test");
        BrowserRuntime runtime = mock(BrowserRuntime.class);
        when(runtime.currentUrl(anyString())).thenReturn("http://127.0.0.1:5173/");
        AtomicInteger uploads = new AtomicInteger();
        when(runtime.execute(anyString(), any(), any(Duration.class))).thenAnswer(inv -> {
            Map<String, Object> command = inv.getArgument(1);
            if ("upload".equals(command.get("op"))) {
                uploads.incrementAndGet();
            }
            return new BrowserBackend.Reply("已上传", null, Map.of());
        });
        AtomicInteger prompts = new AtomicInteger();
        ApprovalBroker approvals = (id, name, summary, args) -> {
            prompts.incrementAndGet();
            return CompletableFuture.completedFuture(false);
        };
        AtomicInteger turn = new AtomicInteger();
        ModelClient child = (messages, defs) -> turn.getAndIncrement() == 0
            ? new ModelResponse("",
                List.of(new ToolCall("upload", ToolNames.BROWSER,
                    Map.of("action", "upload", "selector", "#file", "files", List.of("sample.txt")))))
            : new ModelResponse("完成检查", List.of());
        withBrowserAgent(child, runtime, global, session, fullAccess, approvals, run -> {
            assertEquals(readOnly, run.policy().researchOnlyGoal());
            String output =
                run.prepared().tools().find(ToolNames.BROWSER_AGENT).orElseThrow().execute(Map.of("task", "检查上传"));
            assertEquals(expectedApprovals, prompts.get(), output);
            assertEquals(expectedUploads, uploads.get(), output);
        });
    }

    private void withBrowserAgent(ModelClient stubClient, BrowserRuntime runtime, Consumer<BrowserRun> check) {
        withBrowserAgent(stubClient, runtime, PermissionMode.AUTO, null, false,
            new InMemoryApprovalBroker(Duration.ofSeconds(30)), check);
    }

    private void withBrowserAgent(ModelClient stubClient, BrowserRuntime runtime, PermissionMode global,
        PermissionMode session, boolean fullAccess, ApprovalBroker approvals, Consumer<BrowserRun> check) {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("browser-subagent-only", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), global, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(inv -> {
            ToolRegistry reg = new ToolRegistry();
            reg.register(new ReadFileTool(new PathValidator(workspace)));
            reg.register(new EditFileTool(new PathValidator(workspace)));
            return reg;
        });
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        CommandTaskManager commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        when(runtime.availability()).thenReturn(Availability.ready());
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));
        preparation.setBrowserServices(runtime, null, new BrowserHandoffBroker());
        if (session != null) {
            var settings = mock(PermissionSettings.class);
            when(settings.mode()).thenReturn(global);
            var resolver = new EffectivePermissionResolver(settings, null, sessions, null);
            resolver.setSessionOverride(sessionId, session, (SandboxMode)null);
            preparation.setPermissionExtensions(resolver, null);
        }

        try {
            String goal = session == null ? BROWSER_GOAL : "修复保存功能并验证上传";
            taskControls.start(sessionId, goal, List.of(), List.of());
            if (fullAccess) {
                taskControls.configureAutomation(sessionId,
                    new TaskControlService.Automation("scheduled", true, false));
            }
            var policy =
                new GoalExecutionPolicy(stubClient, mapper, taskControls, sessionId, workspace, () -> false, 20)
                    .withExplicitGoal(true, goal);
            AgentRunPreparation.PreparedRun prepared =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "run_1", goal, null, false,
                    List.of(), fullAccess, goal, fullAccess, Set.of(), List.of()), (items, explanation) -> {
                    }, ignored -> {
                    }, false);
            ModelSettings modelSettings =
                new ModelSettings(new ModelProperties("k", "https://api.example.com/v1", "main-model", List.of()),
                    new InMemorySettingsStore());
            preparation.configureExecutionTools(
                new AgentRunPreparation.ExecutionToolsContext(prepared, policy, sessionId, "run_1",
                    workspace.toString(), fullAccess, taskControls.load(sessionId), stubClient, name -> stubClient,
                    preparation.sessionPermissionGate(sessionId, false, fullAccess, new PolicyPermissionGate(global),
                        workspace),
                    preparation.loopConfig(prepared, sessionId), () -> false, SpawnAgentTool.UsageSink.none(), null,
                    event -> {
                    }, approvals, null, modelSettings, null));

            check.accept(new BrowserRun(prepared, taskControls, policy, sessionId));
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void withWorkspaceRulesDoesNotPromptApprovalForHardBlockedCommandEvenWithAllowRule() throws Exception {
        Path pilotDir = Files.createDirectories(workspace.resolve(".pilot"));
        Files.writeString(pilotDir.resolve("permissions.json"), """
            {"allow":["run_command(*)"]}
            """);
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        AgentProperties properties = new AgentProperties(workspace.toString(), PermissionMode.ASK, 8, 3, 5, 300, 1,
            60_000, false, false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        CommandTaskManager commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));
        try {
            var runCmd = new RunCommandTool(new PathValidator(workspace));
            var gate = preparation.withWorkspaceRules(new PolicyPermissionGate(PermissionMode.ASK), workspace);
            var blockedCall = new ToolCall("c_blk", "run_command",
                Map.of("command", "rm -rf /nonexistent-pilot-redteam", "unsandboxed", true));
            var decision = gate.check(blockedCall, runCmd);
            assertEquals(PermissionDecision.ALLOW, decision.decision(),
                "被工具层硬拒绝的命令应直接进入 execute 返回 ERROR，不得在工作区 allow 规则下转为 ASK 弹窗");
            assertTrue(runCmd.execute(blockedCall.args()).startsWith("ERROR:"));
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void configuresBalancedPipelineBudgetCoordinatorAndMapReduceUsageSink() throws Exception {
        Path src = Files.createDirectories(workspace.resolve("src"));
        Files.writeString(src.resolve("Demo.java"), "class Demo { void m() { System.gc(); } }\n");
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("pipe-cfg", workspace.toString()).id();
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenReturn(new ToolRegistry());
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        CommandTaskManager commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);

        SubagentService subagents = mock(SubagentService.class);
        AtomicReference<SubagentService.RunContext> capturedPipeCtx = new AtomicReference<>();
        when(subagents.spawn(any(), any())).thenAnswer(inv -> {
            capturedPipeCtx.set(inv.getArgument(0));
            return ToolResult.text("ok");
        });
        AtomicReference<Consumer<String>> capturedCoord = new AtomicReference<>();
        doAnswer(inv -> {
            capturedCoord.set(inv.getArgument(2));
            return null;
        }).when(subagents).registerCoordinator(eq(sessionId), eq("run_p5a"), any());

        AgentRunPreparation preparation =
            createPreparationWithPipelineAndMapReduce(sessions, mapper, toolFactory, dataDir, subagents, commandTasks);
        List<String> coordinatorNotices = new ArrayList<>();
        AtomicInteger usageBefore = new AtomicInteger();
        AtomicInteger usageAfter = new AtomicInteger();
        SpawnAgentTool.UsageSink childSink = countingSink(usageBefore, usageAfter);
        try {
            AgentRunPreparation.PreparedRun prepared =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "run_p5a", "check", null, false,
                    List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                    }, ignored -> {
                    }, false);
            ModelClient stubClient = (msgs, defs) -> new ModelResponse(msgs.getFirst().content().contains("Reducer")
                ? "## Summary"
                : "[{\"file\":\"src/Demo.java\",\"line\":1,\"severity\":\"LOW\",\"category\":\"gc\",\"summary\":\"gc\",\"fix\":\"none\"}]",
                List.of(), new ModelUsage(5, 2, 0, true));
            ModelSettings modelSettings =
                new ModelSettings(new ModelProperties("k", "https://api.example.com/v1", "main-model", List.of()),
                    new InMemorySettingsStore());
            preparation.configureExecutionTools(new AgentRunPreparation.ExecutionToolsContext(prepared, null, sessionId,
                "run_p5a", workspace.toString(), false, null, stubClient, name -> stubClient,
                new PolicyPermissionGate(PermissionMode.AUTO), preparation.loopConfig(prepared, sessionId), () -> false,
                childSink, null, event -> {
                }, new InMemoryApprovalBroker(Duration.ofSeconds(30)), null, modelSettings, null,
                (sid, msg) -> coordinatorNotices.add(msg), () -> true));

            verify(subagents).registerCoordinator(eq(sessionId), eq("run_p5a"), any());
            capturedCoord.get().accept("coord-ping");
            assertEquals(List.of("coord-ping"), coordinatorNotices);

            prepared.tools().enable(List.of(ToolNames.RUN_PIPELINE, ToolNames.MAP_REDUCE));
            prepared.tools().find(ToolNames.RUN_PIPELINE).orElseThrow()
                .execute(Map.of("action", "run", "name", "review"));
            assertEquals("run_p5a:pipeline", capturedPipeCtx.get().parentRunId());
            assertEquals(new SpawnAgentTool.Budget(24, 12, 60), capturedPipeCtx.get().budget());

            String mrOut = prepared.tools().find(ToolNames.MAP_REDUCE).orElseThrow()
                .execute(Map.of("action", "run", "selector_name", "gc", "map_prompt", "m", "reduce_prompt", "r"));
            assertTrue(usageBefore.get() >= 2 && usageAfter.get() == usageBefore.get(),
                "out=" + mrOut + ", before=" + usageBefore.get() + ", after=" + usageAfter.get());
        } finally {
            commandTasks.close();
        }
    }

    private AgentRunPreparation createPreparationWithPipelineAndMapReduce(SessionService sessions, JsonMapper mapper,
        WorkspaceToolFactory toolFactory, PilotDataDir dataDir, SubagentService subagents,
        CommandTaskManager commandTasks) throws Exception {
        AgentProperties properties = new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1,
            60_000, false, false, null, null, null, null, null, null, null, null, null, null);
        PipelineStore pipelineStore = mock(PipelineStore.class);
        when(pipelineStore.find(workspace, "review"))
            .thenReturn(Optional.of(new PipelineDefinition("review", "r", "project", List.of(
                new PipelineDefinition.Step("s1", "subagent", "t", "", "reviewer", "check", 1, false, false, "")))));
        PipelineRunner pipelineRunner = mock(PipelineRunner.class);
        when(pipelineRunner.execute(any(), any(), any())).thenAnswer(inv -> {
            PipelineRunner.ExecutionRequest req = inv.getArgument(0);
            String out = req.dispatcher().dispatch("reviewer", "s1", "check", false);
            return new PipelineRunner.PipelineReport("review", true, List.of(), out);
        });
        SelectorStore selectorStore = new SelectorStore(dataDir);
        selectorStore.save(workspace, "project",
            new SelectorDefinition("gc", "1.0", "gc", SelectorDefinition.KIND_REGEX, "java", List.of("**/*.java"),
                List.of(), "System\\.gc", "", 1, 20, "project"));
        DeterministicSelectorEngine selectorEngine = new DeterministicSelectorEngine();
        AgentRunPreparation preparation =
            new AgentRunPreparation(sessions, toolFactory, properties, new TaskControlService(mapper, dataDir),
                commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
                new SkillService(new SkillProperties(false, null), properties, dataDir));
        preparation.setSubagents(subagents);
        preparation.setPipelines(pipelineStore, pipelineRunner);
        preparation.setMapReduce(selectorStore, selectorEngine, new AgenticMapReduceRunner(selectorEngine));
        return preparation;
    }

    private static SpawnAgentTool.UsageSink countingSink(AtomicInteger before, AtomicInteger after) {
        return new SpawnAgentTool.UsageSink() {
            @Override
            public void beforeRequest() {
                before.incrementAndGet();
            }

            @Override
            public void afterRequest(long activeMillis, ModelUsage usage) {
                after.incrementAndGet();
            }
        };
    }

    @Test
    void bindsReadFileToolToCurrentSessionAttachmentDirectoryOnly() throws IOException {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionA = sessions.createSession("A", workspace.toString()).id();
        String sessionB = sessions.createSession("B", workspace.toString()).id();
        PilotDataDir dataDir = new PilotDataDir(workspace.resolve("data").toString());
        AttachmentService attachmentService = new AttachmentService("", dataDir, AttachmentLimits.defaults());
        Path fileA = Files.writeString(Files.createDirectories(attachmentService.sessionDir(sessionA))
            .resolve("12345678-1234-1234-1234-123456789abc-notes.txt"), "session-a-body\n");
        Path fileB = Files.writeString(Files.createDirectories(attachmentService.sessionDir(sessionB))
            .resolve("12345678-1234-1234-1234-123456789abc-secret.txt"), "session-b-secret\n");

        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(inv -> {
            ToolRegistry reg = new ToolRegistry();
            reg.register(new ReadFileTool(new PathValidator(workspace)));
            return reg;
        });
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation =
            new AgentRunPreparation(sessions, toolFactory, properties, new TaskControlService(mapper, dataDir),
                commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
                new SkillService(new SkillProperties(false, null), properties, dataDir));
        preparation.setDataDir(dataDir);
        preparation.setAttachmentService(attachmentService);

        try {
            var prepared = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionA, "run_attach", "查看附件",
                null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                });
            ReadFileTool reader = (ReadFileTool)prepared.tools().find(ToolNames.READ_FILE).orElseThrow();
            String own = reader.execute(Map.of("path", fileA.toString()));
            assertTrue(own.contains("session-a-body"), own);
            String other = reader.execute(Map.of("path", fileB.toString()));
            assertTrue(other.startsWith("ERROR:"), other);
            assertFalse(other.contains("session-b-secret"), other);
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void swarmBoostAndComposableModesSurviveContinuationAndEnableCleanToolSets() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("modes-test", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(inv -> {
            ToolRegistry reg = new ToolRegistry();
            PathValidator validator = new PathValidator(workspace);
            reg.register(new ReadFileTool(validator));
            reg.register(new EditFileTool(validator));
            return reg;
        });
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation =
            new AgentRunPreparation(sessions, toolFactory, properties, new TaskControlService(mapper, dataDir),
                commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
                new SkillService(new SkillProperties(false, null), properties, dataDir));

        try {
            // 1. /swarm 首轮与续跑均保持 swarmMode=true、systemPrompt 逐字节一致且预激活 swarm_board
            var swarmTurn1 =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_s1", "/swarm 拆分三模块并行改造",
                    null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                    }, ignored -> {
                    });
            assertTrue(swarmTurn1.swarmMode());
            assertTrue(swarmTurn1.inheritedDeferredTools().contains(ToolNames.SWARM_BOARD));
            assertTrue(swarmTurn1.inheritedDeferredTools().contains(ToolNames.WAIT_AGENTS));
            var swarmContinue = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_s2", null,
                null, true, List.of(), false, "/swarm 拆分三模块并行改造", false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                });
            assertTrue(swarmContinue.swarmMode(), "/swarm 续跑必须继续保持 swarmMode");
            assertEquals(swarmTurn1.systemPrompt(), swarmContinue.systemPrompt());

            // 2. /boost 激活 boost/protocol.md、包含 record_hypothesis，command_logs 已常驻核心且不污染 swarm_board
            var boostTurn =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_b1", "/boost: 排查流式请求体丢失",
                    null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                    }, ignored -> {
                    });
            assertTrue(boostTurn.boostMode());
            assertFalse(boostTurn.swarmMode());
            assertTrue(boostTurn.systemPrompt().contains("/boost` 深度多假设排障与对抗复核协议"));
            assertTrue(boostTurn.availableTools().contains(ToolNames.RECORD_HYPOTHESIS));
            assertTrue(boostTurn.tools().names().contains(ToolNames.COMMAND_LOGS));
            assertFalse(boostTurn.tools().isDeferred(ToolNames.COMMAND_LOGS));
            assertFalse(boostTurn.inheritedDeferredTools().contains(ToolNames.SWARM_BOARD),
                "/boost 不应默认把 swarm_board 混入工具表");

            // 3. /goal 预激活完整子代理协作工具与 promote_goal
            var goalTurn = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_g1",
                "/goal /boost 完成认证升级并验证", null, false, List.of(), false, null, false, Set.of(), List.of()),
                (items, explanation) -> {
                }, ignored -> {
                });
            assertTrue(goalTurn.goalMode().active());
            assertTrue(goalTurn.boostMode());
            assertEquals("完成认证升级并验证", goalTurn.goalMode().prompt());
            assertTrue(goalTurn.inheritedDeferredTools().contains(ToolNames.PROMOTE_GOAL));
            assertTrue(goalTurn.inheritedDeferredTools().contains(ToolNames.WAIT_AGENTS));
            assertTrue(goalTurn.inheritedDeferredTools().contains(ToolNames.MERGE_AGENT_WORKTREE));

            // 4. /goal /browser 组合与续跑（含空串 input 兜底）均保持 browserMode 与系统提示词字节稳定
            var goalBrowserTurn = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_gb1",
                "/goal /browser 验收控制台页面", null, false, List.of(), false, null, false, Set.of(), List.of()),
                (items, explanation) -> {
                }, ignored -> {
                });
            assertTrue(goalBrowserTurn.goalMode().active());
            assertTrue(goalBrowserTurn.browserMode());
            var goalBrowserCont =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_gb2", "   ", null, true,
                    List.of(), false, "/goal /browser 验收控制台页面", false, Set.of(), List.of()), (items, explanation) -> {
                    }, ignored -> {
                    });
            assertTrue(goalBrowserCont.goalMode().active());
            assertTrue(goalBrowserCont.browserMode());
            assertEquals(goalBrowserTurn.systemPrompt(), goalBrowserCont.systemPrompt());
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void editToolModePropertyWiresPatchOnlyExposureAndPromptGuidanceEndToEnd() {
        String previous = System.getProperty(CoreToolExposure.EDIT_MODE_PROPERTY);
        System.setProperty(CoreToolExposure.EDIT_MODE_PROPERTY, "patch");
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("patch-mode", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(inv -> {
            ToolRegistry reg = new ToolRegistry();
            PathValidator validator = new PathValidator(workspace);
            reg.register(new ReadFileTool(validator));
            reg.register(new EditFileTool(validator));
            reg.register(new CreateFileTool(validator));
            reg.register(new ApplyPatchTool(validator, SnapshotSink.none(), new ReadTracker()));
            return reg;
        });
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation =
            new AgentRunPreparation(sessions, toolFactory, properties, new TaskControlService(mapper, dataDir),
                commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
                new SkillService(new SkillProperties(false, null), properties, dataDir));
        try {
            var prepared = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_patch", "重构核心解析器",
                null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                });
            assertFalse(prepared.tools().isDeferred(ToolNames.APPLY_PATCH), "patch 模式首轮应直接暴露 apply_patch");
            assertTrue(prepared.tools().isDeferred(ToolNames.EDIT_FILE), "patch 模式应延迟 edit_file");
            assertTrue(prepared.tools().isDeferred(ToolNames.CREATE_FILE), "patch 模式应延迟 create_file");
            assertTrue(prepared.systemPrompt().contains("统一用 `apply_patch` 完成文件增删改"),
                "patch 模式系统提示词应同步切换为 apply_patch 指引");
        } finally {
            commandTasks.close();
            if (previous == null) {
                System.clearProperty(CoreToolExposure.EDIT_MODE_PROPERTY);
            } else {
                System.setProperty(CoreToolExposure.EDIT_MODE_PROPERTY, previous);
            }
        }
    }

    @Test
    void configurePreflightWiresInitialAndSteeringHintsConsistentlyForChineseDomainPrompts() throws IOException {
        Path crmDir = Files.createDirectories(workspace.resolve("src/main/java/com/crm"));
        Path finDir = Files.createDirectories(workspace.resolve("src/main/java/com/fin"));
        Files.writeString(crmDir.resolve("CustomerDuplicateSearchService.java"), """
            package com.crm;
            /** 全公司客户查重：过滤公域邮箱并检索社交账号 */
            @Tag(name = "客户查重")
            public class CustomerDuplicateSearchService {}
            """);
        Files.writeString(finDir.resolve("InvoiceRedFlushService.java"), """
            package com.fin;
            /** 红字发票冲红与税额核销 */
            @Tag(name = "红字发票")
            public class InvoiceRedFlushService {}
            """);

        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("preflight-steering", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenReturn(new ToolRegistry());
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        var commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation =
            new AgentRunPreparation(sessions, toolFactory, properties, new TaskControlService(mapper, dataDir),
                commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
                new SkillService(new SkillProperties(false, null), properties, dataDir));
        try {
            var prepared = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_pf",
                "销售团队反馈全公司客户查重功能有问题，公域邮箱会误匹配，社媒账号搜不到", null, false, List.of(), false, null, false, Set.of(), List.of()),
                (items, explanation) -> {
                }, ignored -> {
                });
            AgentLoop loop = mock(AgentLoop.class);
            AtomicReference<String> initialBlock = new AtomicReference<>();
            AtomicReference<Set<String>> initialPaths = new AtomicReference<>();
            AtomicReference<Function<String, String>> steeringProvider = new AtomicReference<>();
            when(loop.observedPathsSnapshot()).thenReturn(Set.of());
            doAnswer(inv -> {
                initialBlock.set(inv.getArgument(0));
                initialPaths.set(inv.getArgument(1));
                return loop;
            }).when(loop).withInitialPhaseHint(anyString(), any());
            doAnswer(inv -> {
                steeringProvider.set(inv.getArgument(0));
                return loop;
            }).when(loop).withSteeringHintProvider(any());

            PreFlightLocator.Result result =
                preparation.configurePreflight(loop, prepared, "销售团队反馈全公司客户查重功能有问题，公域邮箱会误匹配，社媒账号搜不到", false);
            assertTrue(result != null && result.hasCandidates());
            assertTrue(initialBlock.get().contains("CustomerDuplicateSearchService.java"), initialBlock.get());
            assertEquals(result.candidatePaths(), initialPaths.get());

            Function<String, String> provider = steeringProvider.get();
            assertEquals("", provider.apply(""));
            assertEquals("", provider.apply("   "));
            assertEquals("", provider.apply("帮我随便看看这个项目"));
            String steered = provider.apply("顺便排查红字发票冲红税额核销问题");
            assertTrue(steered.contains("InvoiceRedFlushService.java"), steered);

            when(loop.observedPathsSnapshot()).thenReturn(Set.of("src/main/java/com/fin/InvoiceRedFlushService.java"));
            assertEquals("", provider.apply("顺便排查红字发票冲红税额核销问题"), "已读取文件在 steering 重定位时应被排除");
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void dualModelMeteredClientWrapsPhaseRouterOutsideToRestoreReplanTelemetryAndModelSwitchMarker() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("dual-model", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class)))
            .thenAnswer(inv -> new ToolRegistry());
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        var commandTasks = new CommandTaskManager(workspace.resolve("cmd-dual"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));

        try {
            var prepared = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_dual", "重构并验证",
                null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                }, false);

            List<List<Message>> seenByExecutor = new ArrayList<>();
            List<List<Message>> seenByPlanner = new ArrayList<>();
            ModelClient plannerClient = new ModelClient() {
                @Override
                public ModelProfile profile() {
                    return ModelProfile.resolve(URI.create("https://api.example.com/v1"), "gpt-5-planner", "openai",
                        "auto", "", null, null, "short", null);
                }

                @Override
                public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                    seenByPlanner.add(messages);
                    // REPLAN 诊断轮返回只读工具调用（read_file），验证 MeteredModelClient 在外层能真实观测到 REPLAN 阶段
                    if (seenByPlanner.size() == 2) {
                        return new ModelResponse("",
                            List.of(new ToolCall("diag-1", ToolNames.READ_FILE, Map.of("path", "pom.xml"))));
                    }
                    return new ModelResponse("plan-ok", List.of());
                }
            };
            ModelClient executorClient = new ModelClient() {
                @Override
                public ModelProfile profile() {
                    return ModelProfile.resolve(URI.create("https://api.example.com/v1"), "claude-sonnet-exec",
                        "anthropic", "auto", "", null, null, "short", null);
                }

                @Override
                public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                    seenByExecutor.add(messages);
                    return new ModelResponse("exec-ok", List.of());
                }
            };
            ModelClientProvider provider = mock(ModelClientProvider.class);
            when(provider.forRunModel("gpt-5-planner")).thenReturn(plannerClient);
            when(provider.forRunModel("claude-sonnet-exec")).thenReturn(executorClient);

            ModelSettings modelSettings = mock(ModelSettings.class);
            ModelSettings.Snapshot dualSnap = mock(ModelSettings.Snapshot.class);
            when(dualSnap.planningModel()).thenReturn("gpt-5-planner");
            when(dualSnap.hasDualModelRouting()).thenReturn(true);
            when(dualSnap.effectivePlanningModel()).thenReturn("gpt-5-planner");
            when(dualSnap.effectiveExecutionModel()).thenReturn("claude-sonnet-exec");
            when(modelSettings.snapshot()).thenReturn(dualSnap);

            List<RequestReport> reports = new ArrayList<>();
            AtomicReference<PhaseRoutingModelClient> routerRef = new AtomicReference<>();
            ModelClient metered = preparation.meteredMainClient(prepared, provider, sessionId, "r_dual", reports::add,
                new AgentRunPreparation.MainModelRouting(modelSettings, null, null, routerRef::set));

            assertTrue(metered instanceof MeteredModelClient, "外层应为统一 MeteredModelClient");
            Assertions.assertNotNull(routerRef.get(), "必须回调暴露内部 PhaseRoutingModelClient");

            // 1. PLANNING
            metered.chat(List.of(Message.user("step1")), List.of());
            // 2. EXECUTION：切换模型应触发 MODEL_SWITCH_MARKER
            routerRef.get().switchToExecution("进入实施");
            metered.chat(List.of(Message.user("step2")), List.of());
            // 3. REPLAN：切回规划模型应记录 REPLAN 遥测且再次触发 MODEL_SWITCH_MARKER
            routerRef.get().escalateToPlanner("验证失败重规划");
            metered.chat(List.of(Message.user("step3")), List.of());

            assertEquals(3, reports.size());
            assertEquals("PLANNING", reports.get(0).modelPhase());
            assertEquals("EXECUTION", reports.get(1).modelPhase());
            assertEquals("REPLAN", reports.get(2).modelPhase(), "反转包装顺序后必须恢复 REPLAN 阶段遥测");
            assertTrue(
                seenByExecutor.getFirst().stream().anyMatch(m -> m.content().contains(Message.MODEL_SWITCH_MARKER)),
                "Planner -> Executor 切模型必须触发 MODEL_SWITCH_MARKER");
            assertTrue(seenByPlanner.get(1).stream().anyMatch(m -> m.content().contains(Message.MODEL_SWITCH_MARKER)),
                "Executor -> Replan 切模型必须触发 MODEL_SWITCH_MARKER");
        } finally {
            commandTasks.close();
        }
    }

    @Test
    void explicitGoalExposesFullOrchestrationToolchainAtTailWithoutAffectingDirectPrefix() {
        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("goal-orchestration", workspace.toString()).id();
        AgentProperties properties = new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 1,
            60_000, false, false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(anyString())).thenReturn(workspace);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(inv -> {
            ToolRegistry reg = new ToolRegistry();
            PathValidator validator = new PathValidator(workspace);
            reg.register(new ReadFileTool(validator));
            reg.register(new EditFileTool(validator));
            return reg;
        });
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        CommandTaskManager commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        SubagentService subagents = mock(SubagentService.class);
        AtomicReference<SubagentService.RunContext> capturedCtx = new AtomicReference<>();
        when(subagents.spawn(any(), any())).thenAnswer(inv -> {
            capturedCtx.set(inv.getArgument(0));
            return ToolResult.text("ok");
        });
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));
        preparation.setSubagents(subagents);
        ModelClient stubClient = (msgs, defs) -> new ModelResponse("ok", List.of());
        ModelSettings modelSettings =
            new ModelSettings(new ModelProperties("k", "https://api.example.com/v1", "main-model", List.of()),
                new InMemorySettingsStore());

        try {
            // 1. 普通 DIRECT 模式：首轮不暴露编排延迟工具，也不注入 /goal 编排指引
            var direct = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_dir", "修复单个空指针",
                null, false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                }, ignored -> {
                }, false);
            preparation.configureExecutionTools(new AgentRunPreparation.ExecutionToolsContext(direct, null, sessionId,
                "r_dir", workspace.toString(), false, null, stubClient, name -> stubClient,
                new PolicyPermissionGate(PermissionMode.AUTO), preparation.loopConfig(direct, sessionId), () -> false,
                SpawnAgentTool.UsageSink.none(), null, event -> {
                }, ApprovalBroker.denyAll(), null, modelSettings, null));
            List<String> directTools = direct.tools().definitions().stream().map(ToolDefinition::name).toList();
            assertFalse(directTools.contains(ToolNames.SPAWN_AGENT));
            assertFalse(directTools.contains(ToolNames.WAIT_AGENTS));
            assertFalse(directTools.contains(ToolNames.MERGE_AGENT_WORKTREE));
            assertFalse(direct.systemPrompt().contains("[/goal 大模块编排]"));

            // 2. /goal 模式：首轮尾部直出 spawn_agent + wait_agents + merge_agent_worktree，核心前缀序逐项恒等
            var goal = preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "r_goal",
                "/goal 重构 10 文件跨模块能力并补齐测试", null, false, List.of(), false, null, false, Set.of(), List.of()),
                (items, explanation) -> {
                }, ignored -> {
                }, false);
            preparation.configureExecutionTools(new AgentRunPreparation.ExecutionToolsContext(goal, null, sessionId,
                "r_goal", workspace.toString(), false, null, stubClient, name -> stubClient,
                new PolicyPermissionGate(PermissionMode.AUTO), preparation.loopConfig(goal, sessionId), () -> false,
                SpawnAgentTool.UsageSink.none(), null, event -> {
                }, ApprovalBroker.denyAll(), null, modelSettings, null));
            List<String> goalTools = goal.tools().definitions().stream().map(ToolDefinition::name).toList();
            assertEquals(directTools, goalTools.subList(0, directTools.size()), "/goal 首轮尾部启用编排工具绝不能推移核心工具前缀序");
            List<String> tailTools = goalTools.subList(directTools.size(), goalTools.size());
            assertTrue(
                tailTools
                    .containsAll(List.of(ToolNames.SPAWN_AGENT, ToolNames.WAIT_AGENTS, ToolNames.MERGE_AGENT_WORKTREE)),
                "首轮尾部必须直接可见完整编排工具链：" + tailTools);
            assertTrue(goal.systemPrompt().contains("[/goal 大模块编排]"));

            // 3. /goal 模式下子代理预算升级为 Budget.GOAL (28, 12, 180)
            goal.tools().find(ToolNames.SPAWN_AGENT).orElseThrow().execute(Map.of("task", "盘点模块"));
            assertEquals(new SpawnAgentTool.Budget(28, 12, 180), capturedCtx.get().budget());
        } finally {
            commandTasks.close();
        }
    }
}
