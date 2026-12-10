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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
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
    void foregroundAllowsInteractiveApprovalWhileBackgroundAutoDeniesAndNotifiesParent() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Files.writeString(workspace.resolve("a.txt"), "hello");
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService subagents = newSubagentService(workspace, sessions, conversations, "pilot.db");

        String parentSessionId = sessions.createSession("主会话", workspace.toString()).id();
        AtomicInteger approvalPrompts = new AtomicInteger();
        ApprovalBroker interactiveBroker = (callId, toolName, summary, args) -> {
            approvalPrompts.incrementAndGet();
            return CompletableFuture.completedFuture(true);
        };

        // ASK 模式下写工具需要审批：前台子代理阻塞并弹窗审批通过；后台子代理自动拒绝且完成后通知父代理
        AtomicInteger fgTurns = new AtomicInteger();
        ModelClient fgModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            if (fgTurns.incrementAndGet() == 1) {
                return new ModelResponse("修改文件",
                    List.of(new ToolCall("fg1", ToolNames.CREATE_FILE, Map.of("path", "fg.txt", "content", "ok"))));
            }
            return new ModelResponse("前台写入已批准完成", List.of());
        };
        SubagentService.RunContext fgCtx =
            new SubagentService.RunContext(parentSessionId, "run_fg", workspace.toString(), List.of(), false, fgModel,
                Map.of(), () -> "", name -> null, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.ASK),
                interactiveBroker, new AgentLoop.Config(6, 0, 3, "sys"), List::of, ignored -> {
                }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY,
                SpawnAgentTool.Budget.DEFAULT, null, SubagentService.Nesting.ROOT);

        ToolResult fgResult = subagents.spawn(fgCtx,
            new SubagentService.SpawnRequest("创建 fg.txt", "", "fg-worker", "write", "none", false, "none", "", ""));
        assertTrue(approvalPrompts.get() >= 1, "前台子代理必须走交互式逐个审批");
        assertTrue(Files.exists(workspace.resolve("fg.txt")));
        assertTrue(fgResult.text().contains("depth: 1"), fgResult.text());
        assertTrue(fgResult.text().contains("background: false"), fgResult.text());

        // 后台模式：未预审批的写工具应被自动拒绝且不触达 interactiveBroker，完成后主动通知父代理
        approvalPrompts.set(0);
        CountDownLatch notified = new CountDownLatch(1);
        List<String> notifications = new CopyOnWriteArrayList<>();
        AtomicInteger bgTurns = new AtomicInteger();
        ModelClient bgModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            if (bgTurns.incrementAndGet() == 1) {
                return new ModelResponse("尝试后台写文件",
                    List.of(new ToolCall("bg1", ToolNames.CREATE_FILE, Map.of("path", "bg.txt", "content", "nope"))));
            }
            String lastTool =
                msgs.stream().filter(m -> "tool".equals(m.role())).map(Message::content).reduce("", (a, b) -> b);
            assertTrue(lastTool.contains("自动拒绝"), "后台未预审批工具应立即自动拒绝：" + lastTool);
            return new ModelResponse("后台检测到写权限未预审批，已安全汇报阻塞。", List.of());
        };
        SubagentService.RunContext bgCtx =
            new SubagentService.RunContext(parentSessionId, "run_bg", workspace.toString(), List.of(), false, bgModel,
                Map.of(), () -> "", name -> null, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.ASK),
                interactiveBroker, new AgentLoop.Config(6, 0, 3, "sys"), List::of, ignored -> {
                }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY,
                SpawnAgentTool.Budget.DEFAULT, null, SubagentService.Nesting.root(notice -> {
                    notifications.add(notice);
                    notified.countDown();
                }));

        ToolResult bgHandle = subagents.spawn(bgCtx,
            new SubagentService.SpawnRequest("后台创建 bg.txt", "", "bg-worker", "write", "none", true, "none", "", ""));
        assertTrue(bgHandle.text().contains("子代理已在后台启动"), bgHandle.text());
        assertTrue(notified.await(10, TimeUnit.SECONDS), "后台子代理完成后必须通知父代理");
        assertEquals(0, approvalPrompts.get(), "后台子代理不得弹出交互式审批");
        assertFalse(Files.exists(workspace.resolve("bg.txt")), "后台未预审批写文件不得落盘");
        assertTrue(notifications.getFirst().contains("[后台子代理完成通知]") && notifications.getFirst().contains("已安全汇报阻塞"),
            notifications.getFirst());
    }

    @Test
    void enforcesThreeLayerNestingLimitWithoutDeadlockAndReturnsStructuredSummaryOnly() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-depth"));
        Files.writeString(workspace.resolve("info.txt"), "RAW_SECRET_TOOL_OUTPUT_LINE");
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService subagents = newSubagentService(workspace, sessions, conversations, "depth.db");

        String rootSessionId = sessions.createSession("根会话", workspace.toString()).id();
        ModelClient nestedModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            boolean hasSpawn = defs.stream().anyMatch(d -> ToolNames.SPAWN_AGENT.equals(d.name()));
            boolean alreadyCalledTool = msgs.stream().anyMatch(m -> "tool".equals(m.role()));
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

        SubagentService.RunContext rootCtx = new SubagentService.RunContext(rootSessionId, "run_depth",
            workspace.toString(), List.of(), false, nestedModel, Map.of(), () -> "", name -> null, new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(6, 0, 3, "sys"), List::of, ignored -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY, SpawnAgentTool.Budget.DEFAULT,
            null, SubagentService.Nesting.ROOT);

        // 0 -> 1 -> 2 -> 3 三层嵌套全部走通且不死锁，且第 3 层不再持有 spawn_agent 工具
        ToolResult res = subagents.spawn(rootCtx,
            new SubagentService.SpawnRequest("第 1 层任务", "", "depth-1", "read", "none", false, "none", "", ""));
        assertTrue(res.text().contains("已汇总下层子代理结论"), res.text());
        assertTrue(res.text().contains("depth: 1"), res.text());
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
}
