package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ContextComposition;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestReport;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.server.agent.AgentRunPreparation;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.store.InMemorySettingsStore;

class SpawnAgentToolTest {

    @Test
    void returnsSubagentConclusionAndEmitsEvents() {
        ModelClient client = (request, tools) -> new ModelResponse("有 3 个入口类：A、B、C", List.of());
        ArrayList<SessionEvent> events = new ArrayList<SessionEvent>();
        SpawnAgentTool tool =
            new SpawnAgentTool(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(5, 3, "你是测试代理"), List::of, events::add, () -> false);

        String result = tool.execute(Map.of("task", "盘点入口类"));

        assertTrue(result.startsWith("有 3 个入口类：A、B、C"));
        assertTrue(result.contains("<subagent_result>"));
        assertTrue(events.get(0) instanceof SubagentStarted started && started.task().contains("盘点入口类"));
        assertTrue(events.stream().anyMatch(event -> event instanceof SubagentFinished finished && finished.ok()),
            "子代理结束事件必须带成功标记");
    }

    @Test
    void childToolCallsCarryTheSubagentIdSoUiCanGroupThem() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(named("read_file"));
        AtomicInteger turn = new AtomicInteger();
        ModelClient client = (request, definitions) -> turn.getAndIncrement() == 0
            ? new ModelResponse("", List.of(new ToolCall("call_child_1", "read_file", Map.of())))
            : new ModelResponse("读完了", List.of());
        ArrayList<SessionEvent> events = new ArrayList<>();
        SpawnAgentTool tool = new SpawnAgentTool(client, registry, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            ApprovalBroker.denyAll(), new AgentLoop.Config(5, 3, "sys"), List::of, events::add, () -> false);

        tool.execute(Map.of("task", "读一个文件"));

        String agentId = events.stream().filter(SubagentStarted.class::isInstance)
            .map(event -> ((SubagentStarted)event).agentId()).findFirst().orElseThrow();
        List<ToolStarted> started =
            events.stream().filter(ToolStarted.class::isInstance).map(ToolStarted.class::cast).toList();
        assertFalse(started.isEmpty(), "子代理的工具调用要透传给时间线");
        assertTrue(started.stream().allMatch(item -> agentId.equals(item.agentId())), "透传的工具事件必须带上子代理归属");
    }

    @Test
    void passesTheOptionalDisplayNameToTheStartEvent() {
        ModelClient client = (request, tools) -> new ModelResponse("ok", List.of());
        ArrayList<SessionEvent> events = new ArrayList<>();
        SpawnAgentTool tool =
            new SpawnAgentTool(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(5, 3, "sys"), List::of, events::add, () -> false);

        tool.execute(Map.of("task", "盘点入口类", "name", "盘点入口"));
        tool.execute(Map.of("task", "再看看"));

        List<SubagentStarted> started =
            events.stream().filter(SubagentStarted.class::isInstance).map(SubagentStarted.class::cast).toList();
        assertEquals("盘点入口", started.get(0).name());
        assertEquals(null, started.get(1).name(), "没起名就不带名字，界面自己从任务里推");
    }

    @Test
    void rejectsBlankTask() {
        ModelClient client = (request, tools) -> new ModelResponse("不该被调用", List.of());
        SpawnAgentTool tool =
            new SpawnAgentTool(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(5, 3, "sys"), List::of, event -> {
                }, () -> false);

        assertTrue(tool.execute(Map.of("task", "  ")).startsWith("ERROR"));
    }

    @Test
    void inheritsHistoryOnlyWhenRequested() {
        ArrayList<List<Message>> seen = new ArrayList<List<Message>>();
        ModelClient client = (request, tools) -> new ModelResponse("ok", List.of());
        ModelClient recording = (request, tools) -> {
            seen.add(request);
            return client.chat(request, tools);
        };
        List<Message> history = List.of(Message.user("历史里的约束"), Message.assistant("收到", List.of()));
        SpawnAgentTool tool =
            new SpawnAgentTool(recording, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(5, 3, "sys"), () -> history, event -> {
                }, () -> false);

        tool.execute(Map.of("task", "只做子任务"));
        tool.execute(Map.of("task", "带着历史做", "fork_turns", "all"));

        assertTrue(seen.get(0).stream().noneMatch(message -> message.content().contains("历史里的约束")), "默认不继承父对话");
        assertTrue(seen.get(1).stream().anyMatch(message -> message.content().contains("历史里的约束")),
            "fork_turns=all 时应带上父对话");
    }

    @Test
    void freezesFilteredToolSnapshotAndCannotRecursivelySpawnOrControlGoal() {
        ToolRegistry parent = new ToolRegistry();
        parent.register(named("read_file"));
        parent.register(named("promote_goal"));
        parent.register(named("wait_until"));
        parent.register(named("record_research"));
        ArrayList<Set<String>> visible = new ArrayList<>();
        ModelClient client = (request, definitions) -> {
            visible.add(definitions.stream().map(ToolDefinition::name).collect(Collectors.toSet()));
            return new ModelResponse("isolated", List.of());
        };
        SpawnAgentTool tool = new SpawnAgentTool(client, parent, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            ApprovalBroker.denyAll(), new AgentLoop.Config(20, 0, 10, "sys"), List::of, event -> {
            }, () -> false);

        // 构造后的父注册表变化不能渗入子代理。
        parent.register(named("spawn_agent"));
        parent.register(named("late_parent_tool"));
        String isolated = tool.execute(Map.of("task", "inspect"));
        assertTrue(
            isolated.startsWith(
                "isolated\n\n<subagent_result>\nchanged_files: []\nchecks: []\nopen_steps: []\n</subagent_result>"),
            isolated);
        assertTrue(isolated.contains("\nagent_id: agent_"), isolated);

        assertEquals(Set.of("read_file"), visible.get(0));
        assertFalse(visible.get(0).contains("spawn_agent"));
        assertFalse(visible.get(0).contains("promote_goal"));
        assertFalse(visible.get(0).contains("late_parent_tool"));
    }

    /** 子代理工具表已经裁剪成只读，工具本身也应声明只读：READ_ONLY 会话里不该被整体拒绝。 */
    @Test
    void readOnlySubagentPassesTheReadOnlyGate() {
        ToolRegistry parent = new ToolRegistry();
        parent.register(named("read_file"));
        SpawnAgentTool tool = new SpawnAgentTool((request, tools) -> new ModelResponse("ok", List.of()), parent,
            new PolicyPermissionGate(PermissionMode.READ_ONLY), ApprovalBroker.denyAll(),
            new AgentLoop.Config(8, 0, 4, "sys"), List::of, event -> {
            }, () -> false);

        assertTrue(tool.readOnly());
        assertFalse(tool.readOnly(Map.of("mode", "write")), "写隔离派生必须进入写操作审批路径");
        assertTrue(
            new PolicyPermissionGate(PermissionMode.READ_ONLY)
                .check(new ToolCall("call_1", "spawn_agent", Map.of("task", "只读盘点")), tool).isAllowed(),
            "只读会话应允许派生只读子代理");

        AgentProfileCatalog builtins = AgentProfileCatalog.scanWithBuiltins(List.of());
        SpawnAgentTool builtinTool = new SpawnAgentTool((request, tools) -> new ModelResponse("ok", List.of()), parent,
            new PolicyPermissionGate(PermissionMode.READ_ONLY), ApprovalBroker.denyAll(),
            new AgentLoop.Config(8, 0, 4, "sys"), List::of, event -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), builtins, SpawnAgentTool.Budget.DEFAULT);

        // 内置只读探索子代理（含大小写与 readonly/read_only 别名）在 READ_ONLY / ASK 下绝不被误拦
        for (Map<String, Object> readArgs : List.of(Map.<String, Object>of("agent", "explorer", "task", "盘点目录"),
            Map.<String, Object>of("agent", "Explorer", "task", "盘点目录"),
            Map.<String, Object>of("agent", "explorer", "mode", "readonly", "task", "盘点目录"),
            Map.<String, Object>of("agent", "reviewer", "mode", "read_only", "task", "只读审查"),
            Map.<String, Object>of("agent", "verifier", "mode", "READ", "task", "只读复核"))) {
            assertTrue(builtinTool.readOnly(readArgs), "只读探索参数应判定为 readOnly: " + readArgs);
            assertTrue(builtinTool.parallelSafe(readArgs), "只读探索参数应判定为 parallelSafe: " + readArgs);
            assertTrue(
                new PolicyPermissionGate(PermissionMode.READ_ONLY)
                    .check(new ToolCall("c_ro", "spawn_agent", readArgs), builtinTool).isAllowed(),
                "READ_ONLY 门禁不得误拦只读探索子代理: " + readArgs);
            assertTrue(
                new PolicyPermissionGate(PermissionMode.ASK)
                    .check(new ToolCall("c_ask", "spawn_agent", readArgs), builtinTool).isAllowed(),
                "ASK 门禁不得误拦只读探索子代理: " + readArgs);
        }
        assertFalse(builtinTool.readOnly(Map.of("agent", "worker", "task", "修改文件")),
            "可写 worker 角色未指定 mode=read 时仍必须走写审批门禁");
        String explorerResult = builtinTool.execute(Map.of("agent", "Explorer", "task", "只读盘点"));
        assertTrue(explorerResult.startsWith("ok"), "大写角色名 Explorer 应归一化命中内置 explorer: " + explorerResult);
    }

    @Test
    void childDeclarationsFollowParentRulesAcrossFreshScopedRegistries(@TempDir Path workspace) throws Exception {
        ToolRegistry parent = new ToolRegistry();
        parent.register(named("read_file"));
        parent.register(named("web_fetch"));
        parent.withDeclarationDenials(() -> PermissionRuleStore.load(null, workspace).denyRules());
        List<Set<String>> visible = new ArrayList<>();
        ModelClient client = (request, definitions) -> {
            visible.add(definitions.stream().map(ToolDefinition::name).collect(Collectors.toSet()));
            return new ModelResponse("已检查", List.of());
        };
        SpawnAgentTool tool = new SpawnAgentTool(client, parent, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), new AgentLoop.Config(5, 3, "sys"), List::of, ignored -> {
            }, () -> false);
        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("web_fetch"), List.of());
        tool.execute(Map.of("task", "只读检查"));
        tool.withScopedTools(scope -> {
            var scoped = new ToolRegistry();
            scoped.register(named("read_file"));
            scoped.register(named("web_fetch"));
            return scoped;
        });
        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("read_file"), List.of());
        tool.execute(Map.of("task", "再查一次"));
        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("read_file(private/**)"), List.of("web_fetch"));
        tool.execute(Map.of("task", "检查剩余文件"));
        assertEquals(List.of(Set.of("read_file"), Set.of("web_fetch"), Set.of("read_file", "web_fetch")), visible);
    }

    @Test
    void exploreChildDoesNotReceiveWriteTools() {
        ToolRegistry parent = new ToolRegistry();
        parent.register(named("read_file"));
        parent.register(writing("edit_file"));
        parent.register(writing("run_command"));
        ArrayList<Set<String>> visible = new ArrayList<>();
        ModelClient client = (request, definitions) -> {
            visible.add(definitions.stream().map(ToolDefinition::name).collect(Collectors.toSet()));
            return new ModelResponse("looked", List.of());
        };
        SpawnAgentTool tool = new SpawnAgentTool(client, parent, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), new AgentLoop.Config(8, 0, 4, "sys"), List::of, event -> {
            }, () -> false);

        tool.execute(Map.of("task", "find the entry"));

        assertEquals(Set.of("read_file"), visible.get(0));
    }

    @Test
    void usesIndependentStepBudgetAndDoesNotForwardChildCompletion() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(named("probe"));
        AtomicInteger requests = new AtomicInteger();
        ModelClient client = (request, definitions) -> {
            int current = requests.incrementAndGet();
            return new ModelResponse("", List.of(new ToolCall("call-" + current, "probe", Map.of("round", current))));
        };
        ArrayList<SessionEvent> events = new ArrayList<>();
        SpawnAgentTool tool = new SpawnAgentTool(client, tools, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            ApprovalBroker.denyAll(), new AgentLoop.Config(50, 0, 50, "sys"), List::of, events::add, () -> false);

        String result = tool.execute(Map.of("task", "bounded exploration"));

        assertTrue(result.startsWith("ERROR: 子代理未完成：MAX_STEPS"));
        assertEquals(SpawnAgentTool.DEFAULT_MAX_SUBAGENT_STEPS + 1, requests.get(),
            "默认 18 次工作请求后仅允许 AgentLoop 的一次无工具收尾请求");
        assertTrue(events.stream().noneMatch(RunCompleted.class::isInstance), "子 run 的完成事件不能流入父任务状态机");
        assertTrue(events.stream().anyMatch(event -> event instanceof SubagentFinished finished && !finished.ok()
            && !finished.partial() && "MAX_STEPS".equals(finished.stopReason())));
    }

    @Test
    void preservesClosingReportWhenSubagentHitsMaxSteps() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(named("web_fetch"));
        AtomicInteger requests = new AtomicInteger();
        ModelClient client = (request, definitions) -> {
            int current = requests.incrementAndGet();
            if (definitions.isEmpty()) {
                return new ModelResponse("已定位 packages/client/ui-attachment/src/AttachmentRail.tsx:42，使用 64px 横向滚动条。",
                    List.of());
            }
            return new ModelResponse("",
                List.of(new ToolCall("call-" + current, "web_fetch", Map.of("round", current))));
        };
        ArrayList<SessionEvent> events = new ArrayList<>();
        SpawnAgentTool tool = new SpawnAgentTool(client, tools, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            ApprovalBroker.denyAll(), new AgentLoop.Config(50, 0, 50, "sys"), List::of, events::add, () -> false,
            SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY, new SpawnAgentTool.Budget(4, 4, 20));

        String result = tool.execute(Map.of("task", "查找附件输入框实现"));

        assertEquals(5, requests.get(), "4 次探索请求 + 1 次无工具收尾总结");
        assertFalse(result.startsWith("ERROR:"), "带回有效阶段总结时不能以 ERROR 丢弃结论");
        assertTrue(result.contains("[子代理阶段结算："), result);
        assertTrue(result.contains("AttachmentRail.tsx:42"), result);
        assertTrue(result.contains("<subagent_result>"), result);
        SubagentFinished finished = events.stream().filter(SubagentFinished.class::isInstance)
            .map(SubagentFinished.class::cast).findFirst().orElseThrow();
        assertFalse(finished.ok());
        assertTrue(finished.partial(), "阶段交付必须标成 partial 供前端区分");
        assertEquals("MAX_STEPS", finished.stopReason());
        assertTrue(finished.summary().contains("AttachmentRail.tsx:42"));
    }

    @Test
    void returnsStructuredManifestWithoutForwardingChildRunCompleted() {
        ArrayList<SessionEvent> events = new ArrayList<>();
        SpawnAgentTool tool = new SpawnAgentTool((request, definitions) -> new ModelResponse("done", List.of()),
            new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY), ApprovalBroker.denyAll(),
            new AgentLoop.Config(20, 0, 10, "sys"), List::of, events::add, () -> false);

        String result = tool.execute(Map.of("task", "answer"));

        assertTrue(result.contains("<subagent_result>"));
        assertTrue(result.contains("changed_files: []"));
        assertTrue(events.stream().noneMatch(RunCompleted.class::isInstance));
    }

    @Test
    void failedChildStillReturnsStructuredChangesAndChecks() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(new Tool() {
            @Override
            public String name() {
                return "child_work";
            }

            @Override
            public String description() {
                return "child work";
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
                return "changed";
            }

            @Override
            public ToolResult executeResult(Map<String, Object> args) {
                return new ToolResult("changed", List.of("src/Child.java"), List.of("mvn -q test → exit 0"));
            }
        });
        tools.register(named("probe"));
        AtomicInteger requests = new AtomicInteger();
        ModelClient client = (request, definitions) -> {
            int current = requests.incrementAndGet();
            String name = current == 1 ? "child_work" : "probe";
            return new ModelResponse("", List.of(new ToolCall("call-" + current, name, Map.of("round", current))));
        };
        SpawnAgentTool tool = new SpawnAgentTool(client, tools, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            ApprovalBroker.denyAll(), new AgentLoop.Config(50, 0, 50, "sys"), List::of, event -> {
            }, () -> false);

        ToolResult result = tool.executeResult(Map.of("task", "change then exhaust budget"));

        assertTrue(result.text().startsWith("ERROR: 子代理未完成：MAX_STEPS"));
        assertTrue(result.text().contains("changed_files: [src/Child.java]"));
        assertEquals(List.of("src/Child.java"), result.changedPaths());
        assertEquals(List.of("mvn -q test → exit 0"), result.checks());
    }

    @Test
    void capsTotalSpawnsAcrossOneParentRun() {
        AtomicInteger modelCalls = new AtomicInteger();
        ModelClient client = (request, definitions) -> {
            modelCalls.incrementAndGet();
            return new ModelResponse("done", List.of());
        };
        SpawnAgentTool tool =
            new SpawnAgentTool(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(20, 0, 10, "sys"), List::of, event -> {
                }, () -> false);

        for (int index = 0; index < SpawnAgentTool.DEFAULT_MAX_SPAWNS_PER_RUN; index++) {
            assertFalse(tool.execute(Map.of("task", "child-" + index)).startsWith("ERROR"));
        }
        String denied = tool.execute(Map.of("task", "child-over-limit"));

        assertTrue(denied.contains("派生次数已达到 " + SpawnAgentTool.DEFAULT_MAX_SPAWNS_PER_RUN + " 次"), denied);
        assertEquals(SpawnAgentTool.DEFAULT_MAX_SPAWNS_PER_RUN, modelCalls.get(), "被 run 级池拒绝的子任务不能继续调用模型");
    }

    @Test
    void capsTotalChildRequestsAcrossDifferentSpawns() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(named("probe"));
        AtomicInteger actualCalls = new AtomicInteger();
        ModelClient client = (request, definitions) -> {
            int call = actualCalls.incrementAndGet();
            return new ModelResponse("", List.of(new ToolCall("call-" + call, "probe", Map.of())));
        };
        SpawnAgentTool tool = new SpawnAgentTool(client, tools, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            ApprovalBroker.denyAll(), new AgentLoop.Config(50, 0, 50, "sys"), List::of, event -> {
            }, () -> false);

        tool.execute(Map.of("task", "first bounded child"));
        tool.execute(Map.of("task", "second bounded child"));
        String third = tool.execute(Map.of("task", "third bounded child"));

        assertEquals(SpawnAgentTool.DEFAULT_MAX_SUBAGENT_REQUESTS_PER_RUN, actualCalls.get(),
            "所有 spawn 必须共享同一个父 run 请求池");
        assertTrue(third.startsWith("ERROR: 子代理未完成：MAX_STEPS"), third);
    }

    @Test
    void reportsEveryChildRequestUsageToParentSink() {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger reports = new AtomicInteger();
        AtomicLong inputTokens = new AtomicLong();
        SpawnAgentTool.UsageSink usage = new SpawnAgentTool.UsageSink() {
            @Override
            public void beforeRequest() {
                requests.incrementAndGet();
            }

            @Override
            public void afterRequest(long activeMillis, ModelUsage modelUsage) {
                reports.incrementAndGet();
                inputTokens.addAndGet(modelUsage.inputTokens());
            }
        };
        ModelClient client =
            (request, definitions) -> new ModelResponse("done", List.of(), new ModelUsage(321, 12, 3, true));
        SpawnAgentTool tool =
            new SpawnAgentTool(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(20, 0, 10, "sys"), List::of, event -> {
                }, () -> false, usage);

        tool.execute(Map.of("task", "metered child"));

        assertEquals(1, requests.get());
        assertEquals(1, reports.get());
        assertEquals(321, inputTokens.get());
    }

    @Test
    void resumesReadOnlyAgentWithPriorConclusion() {
        List<List<Message>> seen = new ArrayList<>();
        ModelClient client = (messages, definitions) -> {
            seen.add(List.copyOf(messages));
            boolean followUp = messages.stream().anyMatch(message -> message.content().contains("第一问结论"));
            return new ModelResponse(followUp ? "第二问结论" : "第一问结论", List.of());
        };
        ArrayList<SessionEvent> events = new ArrayList<>();
        SpawnAgentTool tool =
            new SpawnAgentTool(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(5, 3, "你是测试代理"), List::of, events::add, () -> false);

        String first = tool.execute(Map.of("task", "先看入口"));
        String agentId = events.stream().filter(SubagentStarted.class::isInstance).map(SubagentStarted.class::cast)
            .findFirst().orElseThrow().agentId();
        String second = tool.execute(Map.of("task", "再看调用方", "resumeAgentId", agentId));

        assertTrue(first.contains("第一问结论"), first);
        assertTrue(second.contains("第二问结论"), second);
        assertTrue(seen.get(1).stream().anyMatch(message -> message.content().contains("第一问结论")));
        assertTrue(tool.execute(Map.of("task", "没有", "resumeAgentId", "agent_missing")).contains("没有找到"));
        assertTrue(tool.execute(Map.of("task", "写", "resumeAgentId", agentId, "mode", "write")).contains("只支持只读"));
    }

    @Test
    void usesConfiguredModelOrParentModel() {
        ModelClient parent = (messages, definitions) -> new ModelResponse("parent-model", List.of());
        ModelClient fast = (messages, definitions) -> new ModelResponse("fast-model", List.of());
        SpawnAgentTool tool =
            new SpawnAgentTool(parent, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(5, 3, "你是测试代理"), List::of, event -> {
                }, () -> false).withModels(Map.of("flash", fast));

        assertTrue(tool.execute(Map.of("task", "默认")).contains("parent-model"));
        assertTrue(tool.execute(Map.of("task", "快", "model", "flash")).contains("fast-model"));
        assertTrue(tool.execute(Map.of("task", "没有", "model", "haiku")).contains("未配置"));
    }

    @Test
    void childRouteIsUsedUntilTheCallNamesAModel() {
        ModelClient parent = (messages, definitions) -> new ModelResponse("parent-model", List.of());
        ModelClient child = (messages, definitions) -> new ModelResponse("child-route", List.of());
        ModelClient once = (messages, definitions) -> new ModelResponse("call-model", List.of());
        AtomicReference<String> route = new AtomicReference<>("");
        SpawnAgentTool tool =
            new SpawnAgentTool(parent, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(5, 3, "你是测试代理"), List::of, event -> {
                }, () -> false).withModels(Map.of("flash", once)).withChildRoute(route::get, name -> {
                    if ("child-model".equals(name)) {
                        return child;
                    }
                    return "flash".equals(name) ? once : null;
                });

        assertTrue(tool.execute(Map.of("task", "继承")).contains("parent-model"));
        route.set("child-model");
        assertTrue(tool.execute(Map.of("task", "子路由")).contains("child-route"));
        assertTrue(tool.execute(Map.of("task", "本次", "model", "flash")).contains("call-model"));
    }

    @Test
    void routedChildModelStaysOnTheSubagentMeteringBoundary() {
        ModelSettings settings =
            new ModelSettings(new ModelProperties("key", "https://example.test/v1", "main-model", List.of()),
                new InMemorySettingsStore());
        List<RequestReport> reports = new CopyOnWriteArrayList<>();
        List<List<Message>> seen = new CopyOnWriteArrayList<>();
        List<List<ToolDefinition>> seenTools = new CopyOnWriteArrayList<>();
        List<String> groups = new CopyOnWriteArrayList<>();
        List<String> purposes = new CopyOnWriteArrayList<>();
        AtomicInteger chats = new AtomicInteger();
        AtomicBoolean rejectCacheOnce = new AtomicBoolean(true);
        AtomicBoolean downgraded = new AtomicBoolean();
        ModelClientProvider provider = new ModelClientProvider(settings, snapshot -> new ModelClient() {
            @Override
            public ModelProfile profile() {
                return ModelProfile.resolve(null, snapshot.model(), ModelProfile.AUTO, ModelProfile.AUTO, "", null,
                    null, null, null);
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                seen.add(List.copyOf(messages));
                seenTools.add(tools == null ? List.of() : List.copyOf(tools));
                groups.add(ModelRequestScope.current().cacheGroup());
                purposes.add(ModelRequestScope.current().purpose());
                chats.incrementAndGet();
                if (rejectCacheOnce.getAndSet(false)) {
                    throw new IllegalStateException("prompt_cache_key 不被支持");
                }
                return new ModelResponse("child answer", List.of(), new ModelUsage(11, 2, 0, true));
            }

            @Override
            public boolean disableRejectedCache(Throwable failure) {
                downgraded.set(true);
                return true;
            }
        });
        SpawnAgentTool tool = new SpawnAgentTool((messages, tools) -> new ModelResponse("main answer", List.of()),
            new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY), ApprovalBroker.denyAll(),
            new AgentLoop.Config(5, 3, "你是测试代理"), List::of, event -> {
            }, () -> false).withChildRoute(() -> "child-model",
                AgentRunPreparation.meteredChildRoute(provider, "ses_m", "run_m", reports::add));

        assertTrue(tool.execute(Map.of("task", "走子路由")).contains("child answer"));
        assertTrue(tool.execute(Map.of("task", "指定模型", "model", "fast-model")).contains("child answer"));

        assertEquals(List.of("ses_m:subagent:child-model", "ses_m:subagent:child-model", "ses_m:subagent:fast-model"),
            groups, "切换模型后仍按子模型隔离缓存组，不能落回主会话组");
        assertEquals(List.of("subagent", "subagent", "subagent"), purposes);
        assertTrue(downgraded.get(), "缓存参数被拒后必须走降级重试");
        assertEquals(3, chats.get(), "第一次拒绝后重试一次，指定模型再请求一次");
        assertEquals(3, reports.size(), "每次尝试都要上报，包括失败的缓存拒绝尝试");
        assertTrue(reports.stream().allMatch(report -> "subagent".equals(report.purpose())), "子代理用途不能被记成主请求");
        assertTrue(reports.stream().anyMatch(report -> "failed".equals(report.status())), "被拒的尝试也要留痕");
        for (int index = 0; index < reports.size(); index++) {
            assertEquals(ContextComposition.estimate(seen.get(index), seenTools.get(index), List.of()).totalTokens(),
                reports.get(index).context().totalTokens(), "子代理来源估算不能混入主会话提示词");
        }
    }

    @Test
    void limitsReadOnlySubagentsToSixAtOnceAndDecouplesFromWriteSlots() throws Exception {
        AtomicInteger readInflight = new AtomicInteger();
        AtomicInteger readPeak = new AtomicInteger();
        CountDownLatch readsEntered = new CountDownLatch(SpawnAgentTool.MAX_PARALLEL_READ_SUBAGENTS);
        CountDownLatch releaseReads = new CountDownLatch(1);
        ModelClient readClient = (messages, definitions) -> {
            int now = readInflight.incrementAndGet();
            readPeak.accumulateAndGet(now, Math::max);
            readsEntered.countDown();
            try {
                assertTrue(releaseReads.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                readInflight.decrementAndGet();
            }
            return new ModelResponse("ok", List.of());
        };
        SpawnAgentTool readTool =
            new SpawnAgentTool(readClient, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(5, 3, "你是测试代理"), List::of, event -> {
                }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY, SpawnAgentTool.Budget.GOAL);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<String>> runs = new ArrayList<>();
            for (int index = 0; index < SpawnAgentTool.MAX_PARALLEL_READ_SUBAGENTS + 1; index++) {
                int id = index;
                runs.add(pool.submit(() -> readTool.execute(Map.of("task", "查目录 " + id))));
            }
            assertTrue(readsEntered.await(5, TimeUnit.SECONDS));
            Thread.sleep(150);
            assertEquals(6, readPeak.get(), "只读子代理应支持 6 路并发");
            assertEquals(6, readInflight.get());
            releaseReads.countDown();
            for (Future<String> run : runs) {
                assertTrue(run.get(5, TimeUnit.SECONDS).contains("ok"));
            }
        } finally {
            releaseReads.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void upgradesGoalBudgetAndReportsResumableAgentIdOnMaxStepsFailure() {
        assertEquals(new SpawnAgentTool.Budget(28, 12, 180), SpawnAgentTool.Budget.GOAL);

        ToolRegistry tools = new ToolRegistry();
        tools.register(named("probe"));
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, definitions) -> {
            int n = calls.incrementAndGet();
            if (messages.stream().anyMatch(m -> m.content().contains("继续未完成部分"))) {
                return new ModelResponse("断点续跑完成收尾", List.of());
            }
            return new ModelResponse("", List.of(new ToolCall("c-" + n, "probe", Map.of("step", n))));
        };
        SpawnAgentTool tool = new SpawnAgentTool(client, tools, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            ApprovalBroker.denyAll(), new AgentLoop.Config(50, 0, 50, "sys"), List::of, event -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY,
            new SpawnAgentTool.Budget(2, 6, 20));

        String failed = tool.execute(Map.of("task", "盘点所有模块"));
        assertTrue(failed.startsWith("ERROR: 子代理未完成：MAX_STEPS"), failed);
        assertTrue(failed.contains("<subagent_recovery>"), failed);
        assertTrue(failed.contains("resumeAgentId: agent_"), failed);
        assertTrue(failed.contains("已执行 2 步工具调用"), failed);

        String resumeId = failed.lines().filter(l -> l.startsWith("resumeAgentId: "))
            .map(l -> l.substring("resumeAgentId: ".length()).strip()).findFirst().orElseThrow();
        String resumed = tool.execute(Map.of("task", "继续未完成部分", "resumeAgentId", resumeId));
        assertTrue(resumed.contains("断点续跑完成收尾"), resumed);
    }

    @Test
    void enforcesProfileScopeExcludesAskUserAndReleasesCheckoutWhenMaxSpawnsExceeded(
        @org.junit.jupiter.api.io.TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("scoped.md"), """
            ---
            name: scoped
            description: 受限代理
            tools: [read_file, ask_user]
            files: [src/**]
            deny-files: [src/secret.txt]
            writable: false
            ---
            只看 src
            """);
        var catalog = AgentProfileCatalog.scan(List.of(tempDir));
        ToolRegistry parent = new ToolRegistry();
        parent.register(named("read_file"));
        parent.register(named("ask_user"));

        List<String> toolOutputs = new ArrayList<>();
        AtomicInteger step = new AtomicInteger();
        ModelClient client = (request, definitions) -> {
            assertFalse(definitions.stream().anyMatch(d -> "ask_user".equals(d.name())), "子代理不得暴露 ask_user");
            int n = step.incrementAndGet();
            if (n == 1) {
                return new ModelResponse("",
                    List.of(new ToolCall("c1", "read_file", Map.of("path", "src/secret.txt"))));
            }
            request.stream().filter(m -> "tool".equals(m.role())).map(Message::content).forEach(toolOutputs::add);
            return new ModelResponse("done", List.of());
        };

        Path fakeCheckout = Path.of("tmp-checkout");
        SubagentCheckouts checkouts = new SubagentCheckouts(ws -> new SubagentCheckouts.Opened(fakeCheckout, "", ""));
        SpawnAgentTool tool = new SpawnAgentTool(client, parent, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), new AgentLoop.Config(6, 0, 4, "sys"), List::of, event -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), catalog, new SpawnAgentTool.Budget(6, 1, 12))
            .withCheckouts(Path.of("."), checkouts);

        // 1) profile denyFiles 拦截 src/secret.txt
        String first = tool.execute(Map.of("task", "检查", "agent", "scoped"));
        assertTrue(first.contains("done"), first);
        assertTrue(toolOutputs.stream().anyMatch(out -> out.contains("不在代理 scoped 允许范围内")), toolOutputs.toString());

        // 2) readonly profile 禁止以 mode=write 运行
        String deniedWrite = tool.execute(Map.of("task", "修改", "agent", "scoped", "mode", "write"));
        assertTrue(deniedWrite.startsWith("ERROR:") && deniedWrite.contains("writable=false"), deniedWrite);

        // 3) 超过 maxSpawnsPerRun 时已创建的 worktree 检出仍必须被 release
        String overBudget = tool.execute(Map.of("task", "第二次写派生", "mode", "write", "isolation", "worktree"));
        assertTrue(overBudget.startsWith("ERROR:") && overBudget.contains("派生次数已达到"), overBudget);
        assertEquals(0, checkouts.openCount(), "超限返回时必须释放已获取的 worktree 检出");
    }

    private static Tool writing(String name) {
        return new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return name;
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public String execute(Map<String, Object> args) {
                return "wrote";
            }
        };
    }

    private static Tool named(String name) {
        return new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return name;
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
    }
}
