package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.loop.AgentLoop;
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
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link SubagentService} 编排核心单元测试：
 * 1) 读写子代理并行槽位解耦（只读 6 路与写 4 路互不阻塞）；
 * 2) {@code waitAgents} 事件驱动唤醒（无 150ms 轮询延迟）与父取消信号立即唤醒；
 * 3) 子代理超步数/运行时失败时结构化回报 {@code resumeAgentId} 与已完成进度，并支持断点续跑。
 */
class SubagentServiceTest {
    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private SubagentService newService(Path workspace, SessionService sessions,
        InMemoryConversationRepository conversations, String dbName) {
        SqliteStore sqlite = new SqliteStore(tempDir.resolve(dbName));
        JdbcSubagentStore store = new JdbcSubagentStore(sqlite, mapper);
        AgentProperties agentProps =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 2, 60_000, false);
        WorkspaceToolFactory factory = new WorkspaceToolFactory(agentProps, new WebSearchProperties(false, "", "", ""),
            SnapshotSink.none(), mapper);
        return new SubagentService(sessions, conversations, store, factory, (GitWorktrees)null);
    }

    private static SubagentService.RunContext runCtx(String sessionId, String runId, Path workspace, ModelClient model,
        BooleanSupplier cancelled, SpawnAgentTool.Budget budget) {
        return new SubagentService.RunContext(sessionId, runId, workspace.toString(), List.of(), false, model, Map.of(),
            () -> "", name -> null, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), new AgentLoop.Config(30, 0, 15, "sys"), List::of, ignored -> {
            }, cancelled, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY, budget, null,
            SubagentService.Nesting.ROOT);
    }

    private interface BooleanSupplier extends java.util.function.BooleanSupplier {}

    @Test
    void decouplesReadSixSlotsFromWriteFourSlotsSoHeavyWritesNeverBlockExplorers() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-slots"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newService(workspace, sessions, new InMemoryConversationRepository(), "slots.db");
        String sessionId = sessions.createSession("槽位解耦", workspace.toString()).id();

        CountDownLatch writesRunning = new CountDownLatch(SpawnAgentTool.MAX_PARALLEL_WRITE_SUBAGENTS);
        CountDownLatch releaseWrites = new CountDownLatch(1);
        AtomicInteger writeInflight = new AtomicInteger();
        AtomicInteger writePeak = new AtomicInteger();
        ModelClient writeModel = (msgs, defs) -> {
            int now = writeInflight.incrementAndGet();
            writePeak.accumulateAndGet(now, Math::max);
            writesRunning.countDown();
            try {
                releaseWrites.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                writeInflight.decrementAndGet();
            }
            return new ModelResponse("write-done", List.of());
        };

        CountDownLatch readsRunning = new CountDownLatch(SpawnAgentTool.MAX_PARALLEL_READ_SUBAGENTS);
        CountDownLatch releaseReads = new CountDownLatch(1);
        AtomicInteger readInflight = new AtomicInteger();
        AtomicInteger readPeak = new AtomicInteger();
        ModelClient readModel = (msgs, defs) -> {
            int now = readInflight.incrementAndGet();
            readPeak.accumulateAndGet(now, Math::max);
            readsRunning.countDown();
            try {
                releaseReads.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                readInflight.decrementAndGet();
            }
            return new ModelResponse("read-done", List.of());
        };

        SpawnAgentTool.Budget wideBudget = new SpawnAgentTool.Budget(12, 16, 120);
        SubagentService.RunContext writeCtx =
            runCtx(sessionId, "run_decouple", workspace, writeModel, () -> false, wideBudget);
        SubagentService.RunContext readCtx =
            runCtx(sessionId, "run_decouple", workspace, readModel, () -> false, wideBudget);

        try {
            // 先占满全部 4 路写槽位（每个写代理声明互不重叠 owned_paths），再派生第 5 个写代理排队
            for (int i = 0; i < SpawnAgentTool.MAX_PARALLEL_WRITE_SUBAGENTS + 1; i++) {
                service.spawn(writeCtx, new SubagentService.SpawnRequest("写分片 " + i, "", "writer-" + i, "write", "none",
                    true, "none", "", "", List.of("src/shard" + i + "/**")));
            }
            assertTrue(writesRunning.await(5, TimeUnit.SECONDS), "4 路写子代理应并行进入执行");
            Thread.sleep(100);
            assertEquals(4, writePeak.get(), "写子代理并发上限应保持 4 路");

            // 写槽位全满期间，6 路只读子代理必须立即全部并发进入执行，且第 7 路只读排队
            for (int i = 0; i < SpawnAgentTool.MAX_PARALLEL_READ_SUBAGENTS + 1; i++) {
                service.spawn(readCtx, new SubagentService.SpawnRequest("只读探索 " + i, "", "explorer-" + i, "read",
                    "none", true, "none", "", ""));
            }
            assertTrue(readsRunning.await(5, TimeUnit.SECONDS), "写槽位全满时 6 路只读子代理不得被阻塞");
            Thread.sleep(100);
            assertEquals(6, readPeak.get(), "只读子代理并发上限应支持 6 路");
            assertEquals(6, readInflight.get());
            assertEquals(4, writeInflight.get());

            releaseReads.countDown();
            releaseWrites.countDown();
            ToolResult waited = service.waitAgents(readCtx, List.of(), 10, false);
            assertFalse(waited.text().contains("仍在运行"), waited.text());
        } finally {
            releaseReads.countDown();
            releaseWrites.countDown();
            service.shutdown();
        }
    }

    @Test
    void waitAgentsWakesEventDrivenOnCompletionAndCancelRunAgents() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-wait"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newService(workspace, sessions, new InMemoryConversationRepository(), "wait.db");
        String sessionId = sessions.createSession("事件唤醒", workspace.toString()).id();

        CountDownLatch fastReady = new CountDownLatch(1);
        CountDownLatch releaseFast = new CountDownLatch(1);
        CountDownLatch slowReady = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        SubagentService.RunContext fastCtx = runCtx(sessionId, "run_wait_event", workspace,
            latchedModel(fastReady, releaseFast, "fast-finished"), () -> false, SpawnAgentTool.Budget.GOAL);
        SubagentService.RunContext slowCtx = runCtx(sessionId, "run_wait_event", workspace,
            latchedModel(slowReady, releaseSlow, "slow-finished"), () -> false, SpawnAgentTool.Budget.GOAL);

        try {
            String fastId =
                extractLine(service
                    .spawn(fastCtx,
                        new SubagentService.SpawnRequest("快速探索", "", "fast", "read", "none", true, "none", "", ""))
                    .text(), "agent_id: ");
            String slowId =
                extractLine(service
                    .spawn(slowCtx,
                        new SubagentService.SpawnRequest("慢速探索", "", "slow", "read", "none", true, "none", "", ""))
                    .text(), "agent_id: ");
            assertTrue(fastReady.await(5, TimeUnit.SECONDS));
            assertTrue(slowReady.await(5, TimeUnit.SECONDS));

            // 1) waitAny=true：fast 完成瞬间即刻唤醒，无需等待 150ms 轮询或 slow 完成
            CompletableFuture<ToolResult> anyWait =
                CompletableFuture.supplyAsync(() -> service.waitAgents(fastCtx, List.of(fastId, slowId), 30, true));
            Thread.sleep(20);
            long releaseAt = System.nanoTime();
            releaseFast.countDown();
            ToolResult anyRes = anyWait.get(5, TimeUnit.SECONDS);
            long wakeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releaseAt);
            assertTrue(anyRes.text().contains("fast-finished"), anyRes.text());
            assertTrue(anyRes.text().contains("仍在运行"), anyRes.text());
            assertTrue(wakeMillis < 120, "wait_agents 应事件驱动立即唤醒而非 150ms 忙等，实际耗时=" + wakeMillis + "ms");

            // 2) cancelRunAgents 应立即唤醒仍在等待 slowId 的 waitAgents
            CompletableFuture<ToolResult> cancelWait =
                CompletableFuture.supplyAsync(() -> service.waitAgents(slowCtx, List.of(slowId), 30, false));
            Thread.sleep(20);
            long cancelAt = System.nanoTime();
            service.cancelRunAgents("run_wait_event");
            ToolResult cancelledRes = cancelWait.get(5, TimeUnit.SECONDS);
            long cancelWakeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelAt);
            assertTrue(cancelWakeMillis < 500, "cancelRunAgents 应尽快唤醒 waitAgents，实际耗时=" + cancelWakeMillis + "ms");
            assertFalse(cancelledRes.text().isBlank());
        } finally {
            releaseFast.countDown();
            releaseSlow.countDown();
            service.shutdown();
        }
    }

    @Test
    void waitAgentsExitsWhenParentCancelledFlagFlipsWithoutInterrupt() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-wait-flag"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newService(workspace, sessions, new InMemoryConversationRepository(), "wait-flag.db");
        String sessionId = sessions.createSession("取消标志退出", workspace.toString()).id();

        AtomicBoolean cancelled = new AtomicBoolean(false);
        CountDownLatch blockReady = new CountDownLatch(1);
        CountDownLatch releaseBlock = new CountDownLatch(1);
        SubagentService.RunContext flagCtx = runCtx(sessionId, "run_wait_flag", workspace,
            latchedModel(blockReady, releaseBlock, "never"), cancelled::get, SpawnAgentTool.Budget.GOAL);
        try {
            String blockedId = extractLine(service
                .spawn(flagCtx,
                    new SubagentService.SpawnRequest("阻塞任务", "", "blocked", "read", "none", true, "none", "", ""))
                .text(), "agent_id: ");
            assertTrue(blockReady.await(5, TimeUnit.SECONDS));
            CompletableFuture<ToolResult> flagWait =
                CompletableFuture.supplyAsync(() -> service.waitAgents(flagCtx, List.of(blockedId), 30, false));
            Thread.sleep(30);
            cancelled.set(true);
            ToolResult flagRes = flagWait.get(3, TimeUnit.SECONDS);
            assertTrue(flagRes.text().contains("仍在运行"), flagRes.text());
            service.cancelRunAgents("run_wait_flag");
        } finally {
            releaseBlock.countDown();
            service.shutdown();
        }
    }

    private static ModelClient latchedModel(CountDownLatch ready, CountDownLatch release, String reply) {
        return (msgs, defs) -> {
            ready.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse(reply, List.of());
        };
    }

    @Test
    void failedAndMaxStepsSubagentsReportStructuredResumeAgentIdAndProgressAndSupportResume() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-recover"));
        Files.writeString(workspace.resolve("EntryA.java"), "class EntryA {}\n");
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService service = newService(workspace, sessions, conversations, "recover.db");
        String sessionId = sessions.createSession("断点续跑", workspace.toString()).id();

        // 1) MAX_STEPS 阶段结算与纯失败均结构化回报 resumeAgentId 与已完成工具步骤，且可直接续跑完成
        AtomicInteger step = new AtomicInteger();
        ModelClient maxStepsModel = (msgs, defs) -> {
            if (msgs.stream().anyMatch(m -> m.content().contains("继续核对剩余入口"))) {
                return new ModelResponse("续跑已补齐剩余入口 EntryB。", List.of());
            }
            int n = step.incrementAndGet();
            return new ModelResponse("",
                List.of(new ToolCall("r_" + n, ToolNames.READ_FILE, Map.of("path", "EntryA.java"))));
        };
        SubagentService.RunContext limitedCtx = runCtx(sessionId, "run_recover", workspace, maxStepsModel, () -> false,
            new SpawnAgentTool.Budget(2, 6, 30));

        try {
            ToolResult failed = service.spawn(limitedCtx,
                new SubagentService.SpawnRequest("盘点全部入口", "", "explorer-1", "read", "none", false, "none", "", ""));
            assertTrue(failed.text().startsWith("ERROR: 子代理未完成：MAX_STEPS"), failed.text());
            assertTrue(failed.text().contains("<subagent_recovery>"), failed.text());
            assertTrue(failed.text().contains("resumeAgentId: agent_"), failed.text());
            assertTrue(failed.text().contains("stop_reason: MAX_STEPS"), failed.text());
            assertTrue(failed.text().contains("已执行 2 步工具调用"), failed.text());
            assertTrue(failed.text().contains("EntryA.java"), failed.text());

            String resumeId = extractLine(failed.text(), "resumeAgentId: ");
            ToolResult resumed = service.spawn(limitedCtx,
                new SubagentService.SpawnRequest("继续核对剩余入口", "", "", "read", "none", false, "none", resumeId, ""));
            assertTrue(resumed.text().contains("续跑已补齐剩余入口 EntryB"), resumed.text());

            // 2) 模型调用失败（MODEL_ERROR）同样结构化回报 resumeAgentId 与已完成工具步骤，且恢复后可续跑
            AtomicInteger boomStep = new AtomicInteger();
            ModelClient boomModel = (msgs, defs) -> {
                if (msgs.stream().anyMatch(m -> m.content().contains("重试剩余分析"))) {
                    return new ModelResponse("故障恢复后续跑成功。", List.of());
                }
                if (boomStep.incrementAndGet() == 1) {
                    return new ModelResponse("",
                        List.of(new ToolCall("b_1", ToolNames.READ_FILE, Map.of("path", "EntryA.java"))));
                }
                throw new IllegalStateException("模拟上游 503");
            };
            SubagentService.RunContext boomCtx =
                runCtx(sessionId, "run_boom", workspace, boomModel, () -> false, SpawnAgentTool.Budget.GOAL);
            ToolResult boomRes = service.spawn(boomCtx,
                new SubagentService.SpawnRequest("读取后异常", "", "boom-1", "read", "none", false, "none", "", ""));
            assertTrue(boomRes.text().startsWith("ERROR: 子代理未完成：MODEL_ERROR"), boomRes.text());
            assertTrue(boomRes.text().contains("<subagent_recovery>"), boomRes.text());
            assertTrue(boomRes.text().contains("resumeAgentId: agent_"), boomRes.text());
            assertTrue(boomRes.text().contains("stop_reason: MODEL_ERROR"), boomRes.text());
            assertTrue(boomRes.text().contains("已执行 1 步工具调用"), boomRes.text());
            assertTrue(boomRes.text().contains("EntryA.java"), boomRes.text());
            String boomResumeId = extractLine(boomRes.text(), "resumeAgentId: ");
            ToolResult boomResumed = service.spawn(boomCtx,
                new SubagentService.SpawnRequest("重试剩余分析", "", "", "read", "none", false, "none", boomResumeId, ""));
            assertTrue(boomResumed.text().contains("故障恢复后续跑成功"), boomResumed.text());
        } finally {
            service.shutdown();
        }
    }

    private static String extractLine(String text, String prefix) {
        for (String line : text.lines().toList()) {
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).strip();
            }
        }
        throw new AssertionError("Missing prefix '" + prefix + "' in:\n" + text);
    }
}
