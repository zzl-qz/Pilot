package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator.WriteGuard;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class SubagentDualModeAndDepthTest {
    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private SubagentService newSubagentService(Path workspace, SessionService sessions,
        InMemoryConversationRepository conversations, String dbName) {
        SqliteStore sqlite = new SqliteStore(tempDir.resolve(dbName));
        JdbcSubagentStore store = new JdbcSubagentStore(sqlite, mapper);
        AgentProperties agentProps =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 2, 60_000, false);
        WorkspaceToolFactory factory = new WorkspaceToolFactory(agentProps, new WebSearchProperties(false, "", "", ""),
            SnapshotSink.none(), mapper);
        return new SubagentService(sessions, conversations, store, factory, (GitWorktrees)null);
    }

    @Test
    void foregroundAndBackgroundSupportInteractiveApprovalWhileHeadlessBackgroundAutoDenies() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Files.writeString(workspace.resolve("a.txt"), "hello");
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService subagents = newSubagentService(workspace, sessions, conversations, "pilot.db");

        String parentSessionId = sessions.createSession("主会话", workspace.toString()).id();
        AtomicInteger approvalPrompts = new AtomicInteger();
        List<SessionEvent> fgEvents = new CopyOnWriteArrayList<>();
        ApprovalBroker interactiveBroker = (callId, toolName, summary, args) -> {
            approvalPrompts.incrementAndGet();
            return CompletableFuture.completedFuture(true);
        };

        // 1) ASK 模式下前台子代理阻塞并弹窗审批通过，且 ApprovalRequired 携带 agentId / safetyTier / reversibilityNote
        AtomicInteger fgTurns = new AtomicInteger();
        ModelClient fgModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            if (fgTurns.incrementAndGet() == 1) {
                return new ModelResponse("修改文件",
                    List.of(new ToolCall("fg1", ToolNames.CREATE_FILE, Map.of("path", "fg.txt", "content", "ok"))));
            }
            return new ModelResponse("前台写入已批准完成", List.of());
        };
        SubagentService.RunContext fgCtx = new SubagentService.RunContext(parentSessionId, "run_fg",
            workspace.toString(), List.of(), false, fgModel, Map.of(), () -> "", name -> null, new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.ASK), interactiveBroker, new AgentLoop.Config(6, 0, 3, "sys"),
            List::of, fgEvents::add, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY,
            SpawnAgentTool.Budget.DEFAULT, null, SubagentService.Nesting.ROOT);

        ToolResult fgResult = subagents.spawn(fgCtx,
            new SubagentService.SpawnRequest("创建 fg.txt", "", "fg-worker", "write", "none", false, "none", "", ""));
        assertTrue(approvalPrompts.get() >= 1, "前台子代理必须走交互式逐个审批");
        assertTrue(Files.exists(workspace.resolve("fg.txt")));
        assertTrue(fgResult.text().contains("depth: 1"), fgResult.text());
        assertTrue(fgResult.text().contains("background: false"), fgResult.text());
        ApprovalRequired fgApproval = fgEvents.stream().filter(ApprovalRequired.class::isInstance)
            .map(ApprovalRequired.class::cast).findFirst().orElseThrow();
        assertTrue(fgApproval.agentId() != null && fgApproval.agentId().startsWith("agent_"),
            "子代理 ApprovalRequired 必须携带 agentId：" + fgApproval);
        assertTrue(fgApproval.safetyTier() != null && !fgApproval.safetyTier().isBlank(),
            "子代理 ApprovalRequired 必须携带 safetyTier：" + fgApproval);
        assertTrue(fgApproval.reversibilityNote() != null && !fgApproval.reversibilityNote().isBlank(),
            "子代理 ApprovalRequired 必须携带 reversibilityNote：" + fgApproval);

        // 2) 无 broker 的 headless 后台模式：未预审批写工具自动拒绝，完成后通知父代理
        CountDownLatch headlessNotified = new CountDownLatch(1);
        List<String> headlessNotifications = new CopyOnWriteArrayList<>();
        AtomicInteger headlessTurns = new AtomicInteger();
        ModelClient headlessModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            if (headlessTurns.incrementAndGet() == 1) {
                return new ModelResponse("尝试后台写文件",
                    List.of(new ToolCall("bg1", ToolNames.CREATE_FILE, Map.of("path", "bg.txt", "content", "nope"))));
            }
            String lastTool =
                msgs.stream().filter(m -> "tool".equals(m.role())).map(Message::content).reduce("", (a, b) -> b);
            assertTrue(lastTool.contains("自动拒绝"), "headless 后台未预审批工具应立即自动拒绝：" + lastTool);
            return new ModelResponse("后台检测到写权限未预审批，已安全汇报阻塞。", List.of());
        };
        SubagentService.RunContext headlessCtx = new SubagentService.RunContext(parentSessionId, "run_bg_headless",
            workspace.toString(), List.of(), false, headlessModel, Map.of(), () -> "", name -> null, new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.ASK), null, new AgentLoop.Config(6, 0, 3, "sys"), List::of,
            ignored -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY, SpawnAgentTool.Budget.DEFAULT,
            null, SubagentService.Nesting.root(notice -> {
                headlessNotifications.add(notice);
                headlessNotified.countDown();
            }));

        ToolResult headlessHandle = subagents.spawn(headlessCtx,
            new SubagentService.SpawnRequest("后台创建 bg.txt", "", "bg-headless", "write", "none", true, "none", "", ""));
        assertTrue(headlessHandle.text().contains("子代理已在后台启动"), headlessHandle.text());
        assertTrue(headlessNotified.await(10, TimeUnit.SECONDS), "headless 后台子代理完成后必须通知父代理");
        assertFalse(Files.exists(workspace.resolve("bg.txt")), "headless 后台未预审批写文件不得落盘");
        assertTrue(headlessNotifications.getFirst().contains("[后台子代理完成通知]")
            && headlessNotifications.getFirst().contains("已安全汇报阻塞"), headlessNotifications.getFirst());

        // 3) 存在主 ApprovalBroker 的后台模式：可挂起等待就地审批，批准后继续执行落盘并通知父代理
        InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(30));
        CountDownLatch approvalArrived = new CountDownLatch(1);
        CountDownLatch bgNotified = new CountDownLatch(1);
        AtomicReference<ApprovalRequired> capturedApproval = new AtomicReference<>();
        AtomicInteger bgTurns = new AtomicInteger();
        ModelClient bgModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            if (bgTurns.incrementAndGet() == 1) {
                return new ModelResponse("后台写入文件", List.of(
                    new ToolCall("bg_ok", ToolNames.CREATE_FILE, Map.of("path", "bg_approved.txt", "content", "yes"))));
            }
            return new ModelResponse("后台写入经就地批准后完成。", List.of());
        };
        SubagentService.RunContext bgCtx = new SubagentService.RunContext(parentSessionId, "run_bg_interactive",
            workspace.toString(), List.of(), false, bgModel, Map.of(), () -> "", name -> null, new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.ASK), broker, new AgentLoop.Config(6, 0, 3, "sys"), List::of,
            event -> {
                if (event instanceof ApprovalRequired req) {
                    capturedApproval.set(req);
                    approvalArrived.countDown();
                }
            }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY, SpawnAgentTool.Budget.DEFAULT,
            null, SubagentService.Nesting.root(notice -> bgNotified.countDown()));

        ToolResult bgHandle = subagents.spawn(bgCtx, new SubagentService.SpawnRequest("后台创建 bg_approved.txt", "",
            "bg-worker", "write", "none", true, "none", "", ""));
        assertTrue(bgHandle.text().contains("子代理已在后台启动"), bgHandle.text());
        assertTrue(approvalArrived.await(10, TimeUnit.SECONDS), "有 broker 时后台子代理必须发出可挂起审批事件");

        ApprovalRequired pendingReq = capturedApproval.get();
        String bgAgentId = pendingReq.agentId();
        assertTrue(bgAgentId != null && bgAgentId.startsWith("agent_"), "后台审批事件必须带 agentId");
        SubagentService.SubagentDetail duringWait = subagents.detail(parentSessionId, bgAgentId, true).orElseThrow();
        assertEquals(1, duringWait.pendingApprovalCount(), "挂起期间必须记入子代理 pendingApprovals");
        assertEquals(pendingReq.callId(), duringWait.pendingApprovals().getFirst().callId());

        SubagentService.ApprovalResolution resolved =
            subagents.resolveApproval(parentSessionId, bgAgentId, pendingReq.callId(), true, null);
        assertTrue(resolved.resolved());
        assertEquals(0, resolved.agent().pendingApprovalCount());
        assertTrue(bgNotified.await(10, TimeUnit.SECONDS), "就地批准后后台子代理必须继续完成并通知父代理");
        assertEquals("yes", Files.readString(workspace.resolve("bg_approved.txt")));
    }

    @Test
    void enforcesThreeLayerNestingLimitWithoutDeadlockAndReturnsStructuredSummaryOnly() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-depth"));
        Files.writeString(workspace.resolve("info.txt"), "RAW_SECRET_TOOL_OUTPUT_LINE");
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService subagents = newSubagentService(workspace, sessions, conversations, "depth.db");

        String rootSessionId = sessions.createSession("根会话", workspace.toString()).id();
        ToolRegistry parent = new ToolRegistry();
        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("list_dir", "web_fetch"), List.of());
        parent.withDeclarationDenials(() -> PermissionRuleStore.load(null, workspace).denyRules());
        List<List<String>> declarations = new CopyOnWriteArrayList<>();
        ModelClient nestedModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            boolean hasSpawn = defs.stream().anyMatch(d -> ToolNames.SPAWN_AGENT.equals(d.name()));
            boolean alreadyCalledTool = msgs.stream().anyMatch(m -> "tool".equals(m.role()));
            if (!alreadyCalledTool) {
                declarations.add(defs.stream().map(ToolDefinition::name).toList());
            }
            if (!alreadyCalledTool && hasSpawn) {
                return new ModelResponse("向下派发一层", List.of(new ToolCall("sp_" + msgs.size(), ToolNames.SPAWN_AGENT,
                    Map.of("task", "继续深入一层检查", "mode", "read"))));
            }
            if (!alreadyCalledTool) {
                return new ModelResponse("第 3 层叶子只读检查",
                    List.of(new ToolCall("rd_leaf", ToolNames.READ_FILE, Map.of("path", "info.txt"))));
            }
            return new ModelResponse(hasSpawn ? "已汇总下层子代理结论" : "第 3 层叶子检查完成（已达深度上限）", List.of());
        };

        SubagentService.RunContext rootCtx =
            new SubagentService.RunContext(rootSessionId, "run_depth", workspace.toString(), List.of(), false,
                nestedModel, Map.of(), () -> "", name -> null, parent, new PolicyPermissionGate(PermissionMode.AUTO),
                ApprovalBroker.denyAll(), new AgentLoop.Config(6, 0, 3, "sys"), List::of, ignored -> {
                }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY,
                SpawnAgentTool.Budget.DEFAULT, null, SubagentService.Nesting.ROOT);

        // 0 -> 1 -> 2 -> 3 三层嵌套全部走通且不死锁，且第 3 层不再持有 spawn_agent 工具
        ToolResult res = subagents.spawn(rootCtx,
            new SubagentService.SpawnRequest("第 1 层任务", "", "depth-1", "read", "none", false, "none", "", ""));
        assertTrue(res.text().contains("已汇总下层子代理结论"), res.text());
        assertTrue(res.text().contains("depth: 1"), res.text());
        assertEquals(3, declarations.size(), declarations.toString());
        for (var names : declarations) {
            assertTrue(names.contains("read_file"));
            assertFalse(names.contains("list_dir") || names.contains("web_fetch"), names.toString());
        }
        assertFalse(res.text().contains("RAW_SECRET_TOOL_OUTPUT_LINE"), "父代理只收结构化摘要，绝不透传子代理原始工具输出");

        // 直接在深度 3 尝试再次派生第 4 层，必须被硬拦截
        SubagentService.RunContext depth3Ctx = new SubagentService.RunContext(rootSessionId, "run_depth_limit",
            workspace.toString(), List.of(), false, nestedModel, Map.of(), () -> "", name -> null, new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(6, 0, 3, "sys"), List::of, ignored -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY, SpawnAgentTool.Budget.DEFAULT,
            null, new SubagentService.Nesting(3, 3, null));
        ToolResult blocked = subagents.spawn(depth3Ctx,
            new SubagentService.SpawnRequest("第 4 层任务", "", "depth-4", "read", "none", false, "none", "", ""));
        assertTrue(blocked.text().startsWith("ERROR:") && blocked.text().contains("最大派生深度上限（3 层）"), blocked.text());
    }

    @Test
    void nestedCommandSandboxTracksRootSessionOverridesDuringTheRun() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-sandbox"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        String root = sessions.createSession("主会话", workspace.toString()).id();
        String middle = sessions.createSession("中间子代理", workspace.toString()).id();
        var permissions = new EffectivePermissionResolver(mock(PermissionSettings.class), null, sessions, null);
        permissions.setSessionOverride(root, null, true);
        AtomicReference<BooleanSupplier> sandbox = new AtomicReference<>();
        AgentProperties properties =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 2, 60_000, false);
        try (var sqlite = new SqliteStore(tempDir.resolve("sandbox.db"));
            var factory = new WorkspaceToolFactory(properties, new WebSearchProperties(false, "", "", ""),
                SnapshotSink.none(), mapper) {
                @Override
                public ToolRegistry scopedLocalRegistryFor(String path, AgentScope scope, List<Path> extraRoots,
                    boolean isolated, WriteGuard guard, BooleanSupplier enabled) {
                    sandbox.set(enabled);
                    return super.scopedLocalRegistryFor(path, scope, extraRoots, isolated, guard, enabled);
                }
            }) {
            var service = new SubagentService(sessions, new InMemoryConversationRepository(),
                new JdbcSubagentStore(sqlite, mapper), factory, (GitWorktrees)null);
            service.setEffectivePermissions(permissions);
            ModelClient model = (messages, tools) -> {
                assertTrue(tools.stream().anyMatch(tool -> ToolNames.RUN_COMMAND.equals(tool.name())));
                assertTrue(sandbox.get().getAsBoolean(), "二级子代理应继承根会话启用的命令沙箱");
                permissions.setSessionOverride(middle, null, true);
                permissions.setSessionOverride(root, null, false);
                assertFalse(sandbox.get().getAsBoolean(), "运行期间切换根会话设置后，命令应立即使用新值");
                return new ModelResponse("已核对沙箱设置", List.of());
            };
            var context =
                new SubagentService.RunContext(middle, "run_sandbox", workspace.toString(), List.of(), false, model,
                    Map.of(), () -> "", name -> null, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO),
                    ApprovalBroker.denyAll(), new AgentLoop.Config(4, 0, 2, "sys"), List::of, ignored -> {
                    }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY,
                    SpawnAgentTool.Budget.DEFAULT, null, SubagentService.Nesting.ROOT.child(null, root));
            try {
                var result = service.spawn(context,
                    new SubagentService.SpawnRequest("检查二级命令沙箱", "", "nested", "write", "none", false, "none", "", ""));
                assertTrue(result.text().contains("已核对沙箱设置"), result.text());
            } finally {
                service.shutdown();
            }
        }
    }

    @Test
    void interruptsDepthSlotWaitWhenParentCancelledWithoutInterrupt() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-slot-wait"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService subagents = newSubagentService(workspace, sessions, conversations, "slot-wait.db");
        String sessionId = sessions.createSession("槽位取消", workspace.toString()).id();

        CountDownLatch slotsFull = new CountDownLatch(SpawnAgentTool.MAX_PARALLEL_READ_SUBAGENTS);
        CountDownLatch releaseHolders = new CountDownLatch(1);
        ModelClient blockingModel = (msgs, defs) -> {
            slotsFull.countDown();
            try {
                releaseHolders.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("done", List.of());
        };
        SubagentService.RunContext holdCtx = new SubagentService.RunContext(sessionId, "run_slot_hold",
            workspace.toString(), List.of(), false, blockingModel, Map.of(), () -> "", name -> null, new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(4, 0, 2, "sys"), List::of, ignored -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY,
            new SpawnAgentTool.Budget(24, 12, 60), null, SubagentService.Nesting.ROOT);

        for (int i = 0; i < SpawnAgentTool.MAX_PARALLEL_READ_SUBAGENTS; i++) {
            subagents.spawn(holdCtx,
                new SubagentService.SpawnRequest("占槽 " + i, "", "slot-" + i, "read", "none", true, "none", "", ""));
        }
        assertTrue(slotsFull.await(5, TimeUnit.SECONDS));

        AtomicBoolean waiterCancelled = new AtomicBoolean(false);
        SubagentService.RunContext waiterCtx = new SubagentService.RunContext(sessionId, "run_slot_hold",
            workspace.toString(), List.of(), false, blockingModel, Map.of(), () -> "", name -> null, new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(4, 0, 2, "sys"), List::of, ignored -> {
            }, waiterCancelled::get, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY,
            new SpawnAgentTool.Budget(24, 12, 60), null, SubagentService.Nesting.ROOT);
        CompletableFuture<ToolResult> waiting = CompletableFuture.supplyAsync(() -> subagents.spawn(waiterCtx,
            new SubagentService.SpawnRequest("等待槽位", "", "waiter", "read", "none", false, "none", "", "")));
        Thread.sleep(250);
        waiterCancelled.set(true);
        ToolResult cancelledRes = waiting.get(5, TimeUnit.SECONDS);
        subagents.cancelRunAgents("run_slot_hold");
        releaseHolders.countDown();
        subagents.shutdown();
        assertTrue(cancelledRes.text().contains("已取消"), cancelledRes.text());
    }

    @Test
    void cancelsPipelineRunAgentsWhenMainRunCancels() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-pipe-cancel"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService subagents = newSubagentService(workspace, sessions, conversations, "pipe-cancel.db");
        String sessionId = sessions.createSession("流水线取消", workspace.toString()).id();

        AtomicBoolean bgStarted = new AtomicBoolean();
        CountDownLatch bgGate = new CountDownLatch(1);
        ModelClient bgModel = (msgs, defs) -> {
            bgStarted.set(true);
            try {
                bgGate.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("never", List.of());
        };
        SubagentService.RunContext bgPipeCtx = new SubagentService.RunContext(sessionId, "run_cancel_root:pipeline",
            workspace.toString(), List.of(), false, bgModel, Map.of(), () -> "", name -> null, new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(4, 0, 2, "sys"), List::of, ignored -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY,
            new SpawnAgentTool.Budget(24, 12, 60), null, SubagentService.Nesting.ROOT);
        subagents.spawn(bgPipeCtx,
            new SubagentService.SpawnRequest("后台流水线子代理", "", "bg-pipe", "read", "none", true, "none", "", ""));
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (!bgStarted.get() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(bgStarted.get());
        subagents.cancelRunAgents("run_cancel_root");
        bgGate.countDown();
        subagents.shutdown();
        List<SubagentService.SubagentSummary> listed = subagents.list(sessionId);
        assertTrue(listed.stream().anyMatch(s -> "bg-pipe".equals(s.name()) && !"running".equals(s.status())),
            listed.toString());
    }

    @Test
    void routesSwarmCoordinatorAndAllMentionsWithoutSelfEcho() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-coord"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService subagents = newSubagentService(workspace, sessions, conversations, "coord.db");
        SwarmBoardService board = new SwarmBoardService();
        subagents.setSwarmBoard(board);
        String rootSessionId = sessions.createSession("协调路由", workspace.toString()).id();

        CopyOnWriteArrayList<String> coordInbox = new CopyOnWriteArrayList<>();
        subagents.registerCoordinator(rootSessionId, "run_coord", coordInbox::add);

        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicReference<String> childIdRef = new AtomicReference<>();
        ModelClient workerModel = (msgs, defs) -> {
            workerEntered.countDown();
            try {
                releaseWorker.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("done", List.of());
        };
        SubagentService.RunContext rootCtx = new SubagentService.RunContext(rootSessionId, "run_coord",
            workspace.toString(), List.of(), false, workerModel, Map.of(), () -> "", name -> null, new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(4, 0, 2, "sys"), List::of, ignored -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY, SpawnAgentTool.Budget.DEFAULT,
            null, SubagentService.Nesting.root(coordInbox::add, rootSessionId, () -> true, true));

        String handle =
            subagents
                .spawn(rootCtx,
                    new SubagentService.SpawnRequest("协作子代理", "", "worker-1", "read", "none", true, "none", "", ""))
                .text();
        String agentId = handle.lines().filter(l -> l.startsWith("agent_id: "))
            .map(l -> l.substring("agent_id: ".length()).strip()).findFirst().orElseThrow();
        childIdRef.set(agentId);
        assertTrue(workerEntered.await(5, TimeUnit.SECONDS));

        // 协调者自己发 @all 不得自回显给自己，但子代理触发 @coordinator 与 @all 必须触达协调者
        board.post(rootSessionId, "coordinator", "decision", "@all 开始联调");
        assertTrue(coordInbox.isEmpty(), "coordinator 发送 @all 时不应自回显: " + coordInbox);

        board.post(rootSessionId, agentId, "blocker", "@coordinator 请求核对接口签名");
        board.post(rootSessionId, agentId, "update", "@all 我已更新接口文档");
        assertEquals(2, coordInbox.size(), coordInbox.toString());
        assertTrue(coordInbox.get(0).contains("@" + agentId) && coordInbox.get(0).contains("请求核对接口签名"));
        assertTrue(coordInbox.get(1).contains("@" + agentId) && coordInbox.get(1).contains("已更新接口文档"));

        subagents.cancelRunAgents("run_coord");
        releaseWorker.countDown();
        subagents.shutdown();
        assertEquals(0, subagents.notifySwarmMentions(rootSessionId, agentId, List.of("coordinator"), "结束后忽略"));
    }
}
