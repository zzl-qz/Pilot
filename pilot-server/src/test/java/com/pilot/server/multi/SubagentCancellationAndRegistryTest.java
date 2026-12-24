package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.AgentScope;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 子代理取消级联、执行线程登记、嵌套清理与并发唤醒的确定性回归。
 *
 * <p>每个用例都用真实 {@link SubagentService} 与可控 ModelClient 复现缺陷场景，不依赖线上模型与网络。
 */
class SubagentCancellationAndRegistryTest {
    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private SubagentService newSubagentService(Path workspace, SessionService sessions, String dbName) {
        SqliteStore sqlite = new SqliteStore(tempDir.resolve(dbName));
        AgentProperties agentProps =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 2, 60_000, false);
        WorkspaceToolFactory factory = new WorkspaceToolFactory(agentProps, new WebSearchProperties(false, "", "", ""),
            SnapshotSink.none(), mapper);
        SubagentService service = new SubagentService(sessions, new InMemoryConversationRepository(),
            new JdbcSubagentStore(sqlite, mapper), factory, (GitWorktrees)null);
        return service;
    }

    private static SubagentService.RunContext context(String sessionId, String runId, Path workspace, ModelClient model,
        ToolRegistry tools, SubagentService.Nesting nesting) {
        return new SubagentService.RunContext(sessionId, runId, workspace.toString(), List.of(), false, model, Map.of(),
            () -> "", name -> null, tools, new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(6, 0, 3, "sys"), List::of, ignored -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY, SpawnAgentTool.Budget.DEFAULT,
            null, nesting);
    }

    private static Object privateField(Object target, String name) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException missing) {
                type = type.getSuperclass();
            } catch (IllegalAccessException denied) {
                throw new IllegalStateException("读取字段失败: " + name, denied);
            }
        }
        return null;
    }

    private static Map<?, ?> liveAgents(SubagentService service) {
        return (Map<?, ?>)privateField(service, "liveAgents");
    }

    /** liveAgents 以 agent_<hash> 为键登记，按子代理 displayName 找到当前在途的那一个。 */
    private static Object liveAgentNamed(SubagentService service, String displayName) {
        return liveAgents(service).values().stream()
            .filter(live -> displayName.equals(privateField(live, "displayName"))).findFirst().orElse(null);
    }

    private static String agentIdOf(SubagentService service, String parentSessionId) {
        return service.list(parentSessionId).stream().findFirst()
            .orElseThrow(() -> new IllegalStateException("子代理尚未登记: " + parentSessionId)).agentId();
    }

    @Test
    void foregroundSubagentOnVirtualThreadRegistersWorkerAndCancelInterruptsIt() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-thread"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newSubagentService(workspace, sessions, "thread.db");
        String sessionId = sessions.createSession("前台取消", workspace.toString()).id();

        AtomicBoolean entered = new AtomicBoolean();
        AtomicReference<Thread> worker = new AtomicReference<>();
        ModelClient blockingModel = (messages, tools) -> {
            worker.set(Thread.currentThread());
            entered.set(true);
            try {
                // 模拟阻塞在模型 HTTP 流上：只等被取消打断，不会自行返回。
                new CountDownLatch(1).await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("never", List.of());
        };
        SubagentService.RunContext ctx = context(sessionId, "run_fg_thread", workspace, blockingModel,
            new ToolRegistry(), SubagentService.Nesting.ROOT);

        Thread parentWorker = Thread.currentThread();
        // 前台子代理跑在独立虚拟线程上，等价于 ToolTurn 里执行 spawn_agent 的调用线程。
        CompletableFuture<ToolResult> result = CompletableFuture.supplyAsync(
            () -> service.spawn(ctx,
                new SubagentService.SpawnRequest("前台阻塞任务", "", "fg-blocker", "read", "none", false, "none", "", "")),
            Executors.newVirtualThreadPerTaskExecutor());
        assertTrue(waitUntil(entered::get, 10_000), "前台子代理必须真正进入模型调用");

        Object live = awaitLiveAgent(service, "fg-blocker");
        assertNotNull(live, "前台子代理也必须登记 liveAgents 才能被取消");
        assertSame(worker.get(), privateField(live, "workerThread"), "前台子代理在 ToolTurn 虚拟线程执行时同样要登记 workerThread");
        assertFalse(parentWorker == privateField(live, "workerThread"), "绝不能登记父运行线程，否则会打断父 AgentLoop");

        Method cancel = live.getClass().getDeclaredMethod("cancel");
        cancel.setAccessible(true);
        cancel.invoke(live);
        assertTrue(worker.get().isInterrupted(), "取消必须打断阻塞中的子代理线程");
        ToolResult done = result.get(20, TimeUnit.SECONDS);
        assertFalse(done.text().isBlank());
        service.shutdown();
    }

    @Test
    void parentRunCancelCascadesThroughBackgroundDescendants() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-cascade"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newSubagentService(workspace, sessions, "cascade.db");
        String rootSession = sessions.createSession("根会话", workspace.toString()).id();

        AtomicInteger turns = new AtomicInteger();
        ModelClient deepBlocking = (messages, tools) -> {
            turns.incrementAndGet();
            try {
                new CountDownLatch(1).await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("never", List.of());
        };
        SubagentService.RunContext ctx = context(rootSession, "run_cascade", workspace, deepBlocking,
            new ToolRegistry(), SubagentService.Nesting.ROOT);

        service.spawn(ctx,
            new SubagentService.SpawnRequest("后台长任务", "", "cascade-1", "read", "none", true, "none", "", ""));
        assertTrue(waitUntil(() -> turns.get() > 0, 10_000), "后台子代理必须真正开始执行");
        awaitLiveAgent(service, "cascade-1");

        service.cancelRunAgents("run_cascade");
        assertTrue(waitUntil(() -> liveAgents(service).isEmpty(), 10_000),
            "父 run 取消必须等待运行中的子代理真正退出：" + service.list(rootSession));
        assertTrue(service.list(rootSession).stream().noneMatch(s -> "running".equals(s.status())),
            service.list(rootSession).toString());
        service.shutdown();
    }

    @Test
    void cancellingDescendantsReachesEveryLevelButLeavesOtherBranchesAlone() {
        var registry = new SubagentServiceRegistry(new JdbcSubagentStore((SqliteStore)null, mapper),
            new ConcurrentHashMap<>());
        try {
            LiveAgent parent = registerAgent(registry, "root", "parent", "run");
            LiveAgent child = registerAgent(registry, "parent", "child", "child-run");
            LiveAgent grandchild = registerAgent(registry, "child", "grandchild", "nested-run");
            LiveAgent leaf = registerAgent(registry, "grandchild", "leaf", "leaf-run");
            LiveAgent sibling = registerAgent(registry, "root", "sibling", "run");
            LiveAgent finished = registerAgent(registry, "child", "finished", "finished-run");
            finished.completion.complete(null);

            registry.cancelDescendants("parent");

            assertTrue(child.cancelled.get());
            assertTrue(grandchild.cancelled.get(), "遍历第一层时不能提前把孙任务标为已访问");
            assertTrue(leaf.cancelled.get());
            assertFalse(parent.cancelled.get());
            assertFalse(sibling.cancelled.get());
            assertFalse(finished.cancelled.get());
        } finally {
            registry.shutdown();
        }
    }

    @Test
    void cancellingRunReachesNestedPipelineTasksWithTheirOwnRunIds() {
        var registry = new SubagentServiceRegistry(new JdbcSubagentStore((SqliteStore)null, mapper),
            new ConcurrentHashMap<>());
        try {
            LiveAgent direct = registerAgent(registry, "root", "direct", "run");
            LiveAgent pipeline = registerAgent(registry, "root", "pipeline", "run:pipeline");
            LiveAgent child = registerAgent(registry, "pipeline", "child", "child-run");
            LiveAgent leaf = registerAgent(registry, "child", "leaf", "leaf-run");
            LiveAgent unrelated = registerAgent(registry, "root", "other", "other-run");

            registry.cancelRunAgents("run");

            assertTrue(direct.cancelled.get());
            assertTrue(pipeline.cancelled.get());
            assertTrue(child.cancelled.get());
            assertTrue(leaf.cancelled.get(), "流水线下面的任务换了运行编号，也要沿父会话继续取消");
            assertFalse(unrelated.cancelled.get());
        } finally {
            registry.shutdown();
        }
    }

    private static LiveAgent registerAgent(SubagentServiceRegistry registry, String parent, String child, String run) {
        LiveAgent live = new LiveAgent("agent-" + child, parent, "root", run, child, child) {
            @Override
            void cancel() {
                super.cancel();
                // 模拟工作线程收到取消后立即退出，不让测试依赖线程调度或等待超时。
                completion.complete(null);
            }
        };
        registry.registerLive(live.agentId, live);
        return live;
    }

    @Test
    void sendMessageWakesOnlyTheCurrentRunOfSameAgentId() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-resume"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newSubagentService(workspace, sessions, "resume.db");
        String sessionId = sessions.createSession("续跑竞态", workspace.toString()).id();

        AtomicInteger turns = new AtomicInteger();
        CountDownLatch firstTurn = new CountDownLatch(1);
        CountDownLatch allowFirst = new CountDownLatch(1);
        ModelClient model = (messages, tools) -> {
            int turn = turns.incrementAndGet();
            if (turn == 1) {
                firstTurn.countDown();
                try {
                    allowFirst.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return new ModelResponse("第一轮结论", List.of());
            }
            return new ModelResponse("第二轮结论", List.of());
        };
        SubagentService.RunContext ctx =
            context(sessionId, "run_resume", workspace, model, new ToolRegistry(), SubagentService.Nesting.ROOT);
        service.spawn(ctx,
            new SubagentService.SpawnRequest("后台任务", "", "resume-worker", "read", "none", true, "none", "", ""));
        assertTrue(firstTurn.await(30, TimeUnit.SECONDS));
        Object live = awaitLiveAgent(service, "resume-worker");
        assertNotNull(live, "后台子代理必须已登记到 liveAgents");

        // 运行中纠偏（wait=false）必须立即把消息送进当前轮的纠偏队列，而不是被上一轮状态吞掉。
        ToolResult steering = service.sendMessage(ctx, agentIdOf(service, sessionId), "改用第二方案", false);
        assertTrue(steering.text().contains("实时纠偏"), steering.text());
        Queue<?> queue = (Queue<?>)privateField(live, "steeringQueue");
        assertEquals(1, queue.size(), "纠偏消息必须落进当前轮的纠偏队列");
        allowFirst.countDown();
        assertTrue(waitUntil(() -> liveAgents(service).isEmpty(), 20_000));
        service.shutdown();
    }

    @Test
    void steeringClosesAtomicallyWithLoopExit() {
        var live = new SubagentLiveState.LiveAgent("agent_atomic", "ses", "ses", "run", "child", "atomic");

        assertTrue(live.offerSteering(Message.user("纠偏一")), "循环还在接收时纠偏必须入队");
        assertFalse(live.claimCompletion(), "队列里还有没被 poll 到的纠偏时绝不能收口，否则这条消息永远没人消费");
        live.steeringQueue.poll();
        assertTrue(live.claimCompletion(), "队列清空后才允许收口");
        assertFalse(live.offerSteering(Message.user("迟到的纠偏")), "收口之后再投递必须返回 false，调用方才能改走持久化恢复分支而不是假装送达");
        assertTrue(live.drainSteering().isEmpty(), "收口后不应残留未消费纠偏");
    }

    @Test
    void sendMessageAtLoopExitIsNeverSwallowed() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-tail"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newSubagentService(workspace, sessions, "tail.db");
        String sessionId = sessions.createSession("收尾投递", workspace.toString()).id();

        AtomicInteger turns = new AtomicInteger();
        AtomicBoolean steeringSeenByModel = new AtomicBoolean();
        ModelClient model = (messages, tools) -> {
            if (turns.incrementAndGet() == 1) {
                return new ModelResponse("第一轮结论", List.of());
            }
            if (messages.stream().anyMatch(m -> "user".equals(m.role()) && m.content().contains("改用第二方案"))) {
                steeringSeenByModel.set(true);
            }
            return new ModelResponse("第二轮结论", List.of());
        };
        SubagentService.RunContext ctx =
            context(sessionId, "run_tail", workspace, model, new ToolRegistry(), SubagentService.Nesting.ROOT);
        service.spawn(ctx,
            new SubagentService.SpawnRequest("后台收尾任务", "", "tail-worker", "read", "none", true, "none", "", ""));
        assertTrue(waitUntil(() -> turns.get() >= 1, 20_000), "子代理必须已经跑出第一轮结论");

        // 循环刚给出结论、可能已经收口：无论走实时纠偏还是持久化恢复，消息都必须被模型真正执行。
        ToolResult sent = service.sendMessage(ctx, agentIdOf(service, sessionId), "改用第二方案", true);

        assertTrue(turns.get() >= 2, "这条消息必须触发一次真实的模型调用，实际轮次：" + turns.get());
        assertTrue(steeringSeenByModel.get(), "第二轮模型调用必须带上这条消息，不能被静默丢弃");
        assertTrue(sent.text().contains("第二轮结论"), sent.text());
        service.shutdown();
    }

    @Test
    void backgroundDescendantStillRunningWhenParentFinishesIsCancelledByFinally() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-nested"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newSubagentService(workspace, sessions, "nested.db");
        String sessionId = sessions.createSession("嵌套清理", workspace.toString()).id();

        AtomicBoolean descendantStarted = new AtomicBoolean();
        // 同一个模型在后台线程里就是嵌套子代理：它只认领「后台子代理自己的模型调用」并阻塞，父级直接收尾。
        ModelClient mixed = (messages, tools) -> {
            boolean descendant =
                messages.stream().anyMatch(m -> "user".equals(m.role()) && m.content().contains("后台子代理自己的模型调用"));
            if (!descendant) {
                return new ModelResponse("向下派发后台子代理", List.of(new ToolCall("sp_nested", ToolNames.SPAWN_AGENT,
                    Map.of("task", "后台子代理自己的模型调用", "mode", "read", "background", true))));
            }
            descendantStarted.set(true);
            try {
                new CountDownLatch(1).await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("never", List.of());
        };
        SubagentService.RunContext ctx =
            context(sessionId, "run_nested", workspace, mixed, new ToolRegistry(), SubagentService.Nesting.ROOT);

        service.spawn(ctx,
            new SubagentService.SpawnRequest("父级任务", "", "nested-parent", "read", "none", false, "none", "", ""));
        assertTrue(waitUntil(() -> descendantStarted.get(), 20_000), "嵌套子代理必须真正启动过");
        assertTrue(waitUntil(() -> liveAgents(service).size() <= 1, 20_000),
            "父级退出时其仍在运行的后代必须被 finally 里的递归清理收掉：" + service.list(sessionId));
        assertTrue(waitUntil(() -> liveAgents(service).isEmpty(), 20_000),
            "递归清理必须等到后代真正退出，不能把锁留给它：" + service.list(sessionId));
        service.shutdown();
    }

    @Test
    void subagentReadTrackerIsInvalidatedWhenContextShrinks() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-shrink"));
        Path file = workspace.resolve("big.txt");
        StringBuilder content = new StringBuilder();
        for (int i = 1; i <= 40; i++) {
            content.append("line ").append(i).append('\n');
        }
        Files.writeString(file, content.toString());

        ReadTracker tracker = new ReadTracker();
        tracker.observed(file);
        String stamp = tracker.observationStamp(file);
        tracker.recordDelivered(file, stamp, 1, 40, 40);
        assertTrue(tracker.isFullyDelivered(file, stamp), "首次整文件读取后应记为已交付");
        int before = tracker.viewEpoch();
        tracker.invalidateDeliveredViews();
        assertFalse(tracker.isFullyDelivered(file, stamp), "上下文压缩后必须失效已交付视图，允许重新读取");
        assertEquals(before + 1, tracker.viewEpoch());
        assertTrue(tracker.isObserved(file), "失效视图不能丢掉读过的观察记录");

        // 压缩监听取自子代理工具表里的读取守卫：拿不到守卫，接线就是断的，压缩后重读依旧被判重复。
        AgentProperties props =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 2, 60_000, false);
        WorkspaceToolFactory factory =
            new WorkspaceToolFactory(props, new WebSearchProperties(false, "", "", ""), SnapshotSink.none(), mapper);
        ToolRegistry scoped = factory.scopedLocalRegistryFor(workspace.toString(),
            AgentScope.readOnly(List.of(), List.of()), List.of(), true);
        try {
            ReadGuard wired = SubagentService.readGuardOf(scoped);
            assertNotNull(wired, "子代理工具表必须暴露 ReadTracker，上下文压缩监听才有可挂的守卫");
        } finally {
            scoped.close();
        }
    }

    @Test
    void nestedContextKeepsParentWorkerThread() {
        SubagentService.RunContext ctx =
            context("s", "r", tempDir, (messages, tools) -> null, new ToolRegistry(), SubagentService.Nesting.ROOT);
        assertEquals(Thread.currentThread(), ctx.parentWorkerThread(), "根上下文以构造线程作为父运行线程");
    }

    private static boolean waitUntil(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return condition.getAsBoolean();
    }

    private static Object awaitLiveAgent(SubagentService service, String displayName) throws InterruptedException {
        for (int i = 0; i < 250; i++) {
            Object live = liveAgentNamed(service, displayName);
            if (live != null) {
                return live;
            }
            Thread.sleep(20);
        }
        return null;
    }
}
