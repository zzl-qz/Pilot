package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.multi.BrowserSubagentTool;
import com.pilot.server.multi.SpawnAgentTool;

import tools.jackson.databind.ObjectMapper;

class BrowserSubagentToolTest {
    @TempDir
    Path temp;

    @Test
    void isolatesToolsBlocksEvaluateAttachesScreenshotAndHostFacts() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        BrowserEvidenceService evidence = new BrowserEvidenceService(temp.resolve("evidence"), new ObjectMapper());
        FakeBackend backend = new FakeBackend();
        List<SessionEvent> events = new ArrayList<>();
        AtomicInteger turn = new AtomicInteger();

        ModelClient client = (request, definitions) -> {
            assertEquals(1, definitions.size(), "浏览器子代理只能看到 browser 一个工具");
            assertEquals("browser", definitions.getFirst().name());
            int step = turn.getAndIncrement();
            if (step == 0) {
                return new ModelResponse("",
                    List.of(new ToolCall("c1", "browser", Map.of("action", "evaluate", "expression", "1+1"))));
            }
            if (step == 1) {
                return new ModelResponse("", List.of(new ToolCall("c2", "browser", Map.of("action", "screenshot"))));
            }
            return new ModelResponse("已完成移动端验收，页面渲染正常。", List.of());
        };

        BrowserSubagentTool subagent = new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(backend, "ses_main",
            "run_1", new PathValidator(workspace), client, new PolicyPermissionGate(PermissionMode.ASK),
            ApprovalBroker.denyAll(), new AgentLoop.Config(10, 4, "parent"), events::add, () -> false,
            SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), evidence));

        ToolResult result = subagent.executeResult(Map.of("task", "检查首页并截图", "url", "http://127.0.0.1:5173/",
            "background", "当前测试账号为 demo@pilot.local", "label", "首页巡检"));

        assertTrue(result.text().contains("已完成移动端验收"), result.text());
        assertTrue(result.text().contains("<browser_host_facts>"), result.text());
        assertTrue(result.text().contains("visited_origins: [http://127.0.0.1:5173]"), result.text());
        assertTrue(result.text().contains("screenshots_saved_in_evidence: 1"), result.text());
        assertTrue(result.text().contains("latest_screenshot_evidence: ev_"), result.text());
        assertTrue(result.text().contains("run=run_1 tab=tab-1"), result.text());
        assertTrue(result.text().contains("recent_steps: [tab-1/screenshot=ok]"), result.text());
        String latestScreenshotLine =
            result.text().lines().filter(l -> l.startsWith("latest_screenshot_path: ")).findFirst().orElse("");
        assertTrue(!latestScreenshotLine.isBlank(), result.text());
        Path latestShot = Path.of(latestScreenshotLine.substring("latest_screenshot_path: ".length()).strip());
        assertTrue(latestShot.getFileName().toString().endsWith(".jpg"), latestShot.toString());
        assertTrue(Files.isRegularFile(latestShot), latestShot.toString());
        String summaryBeforeFacts = result.text().substring(0, result.text().indexOf("<browser_host_facts>"));
        assertTrue(summaryBeforeFacts.contains("截图证据: " + latestShot), result.text());
        assertTrue(result.images().isEmpty(), "主代理上下文不得混入原始页面截图附件（截图保存在证据面板中）");
        assertEquals(1, backend.commands.size(), "evaluate 被禁用后不得发往后端，只有 screenshot 到达后端");
        assertEquals("screenshot", backend.commands.getFirst().get("op"));
        assertTrue(backend.sessions.getFirst().startsWith("ses_main::browser::bagent_"));
        assertTrue(events.stream().anyMatch(SubagentStarted.class::isInstance));
        assertTrue(events.stream().anyMatch(e -> e instanceof ToolStarted ts && !ts.agentId().isBlank()));
        assertTrue(events.stream().anyMatch(e -> e instanceof SubagentFinished sf && sf.ok()));
        assertFalse(evidence.list("ses_main", "run_1", 10).isEmpty());
        assertTrue(Files.isRegularFile(Path.of(evidence.list("ses_main", "run_1", 10).getFirst().screenshotPath())));
    }

    @Test
    void separatesClickExecutionFromPageOutcomeAndKeepsScreenshotOnItsOwnTab() {
        FakeBackend backend = new FakeBackend();
        AtomicInteger turn = new AtomicInteger();
        ModelClient client = (request, definitions) -> switch (turn.getAndIncrement()) {
            case 0 -> new ModelResponse("", List
                .of(new ToolCall("s", "browser", Map.of("action", "screenshot", "outputPath", "shots/verified.png"))));
            case 1 -> new ModelResponse("",
                List.of(new ToolCall("c", "browser", Map.of("action", "click", "selector", "#save"))));
            default -> new ModelResponse("保存成功", List.of());
        };
        BrowserSubagentTool subagent = new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(backend,
            "ses_click", "run_click", new PathValidator(temp), client, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), new AgentLoop.Config(6, 4, "parent"), event -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), null));

        String output = subagent.execute(Map.of("task", "验证保存"));
        assertTrue(output.contains("recent_steps: [tab-1/screenshot=ok, tab-2/click=ok]"), output);
        assertTrue(output.contains("output_paths: [shots/verified.png]"), output);
        assertTrue(Files.isRegularFile(temp.resolve("shots/verified.png")));
        assertTrue(output.contains("run=run_click tab=tab-1"), output);
        assertTrue(output.contains("failed_requests: 1"), output);
        assertTrue(output.contains("动作已执行") && output.contains("业务结果"), output);
        assertFalse(output.contains("private-data"), output);
    }

    @Test
    void usesCleanContextRoutesLightBrowserModelStripsRawHtmlAndSupportsParallelRuns() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace-light"));
        FakeBackend backend = new FakeBackend();
        List<String> routedModelsUsed = new CopyOnWriteArrayList<>();
        List<Integer> historySizes = new CopyOnWriteArrayList<>();
        List<String> promptsSeen = new CopyOnWriteArrayList<>();

        ModelClient heavyMainClient = (request, definitions) -> {
            throw new AssertionError("配置了轻量浏览器模型时，不应回退调用主模型");
        };
        ModelClient lightBrowserClient = (request, definitions) -> {
            assertEquals("browser", ModelRequestScope.current().purpose());
            routedModelsUsed.add("gemini-2.5-flash");
            historySizes.add(request.size());
            promptsSeen.add(request.getLast().content());
            return new ModelResponse("注册流程可走通，但第 3 步提交后控制台出现 1 条 401 错误。\n<!DOCTYPE html><html><body>raw</body></html>",
                List.of());
        };

        BrowserSubagentTool subagent = new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(backend, "ses_par",
            "run_par", new PathValidator(workspace), heavyMainClient, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), new AgentLoop.Config(6, 4, "parent"), event -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), null)).withChildRoute(
                () -> "gemini-2.5-flash", name -> "gemini-2.5-flash".equals(name) ? lightBrowserClient : null);

        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> subagent
                .executeResult(Map.of("task", "验证注册流程", "background", "使用测试邮箱 test@example.com", "label", "注册验证")));
            var second = pool.submit(() -> subagent
                .executeResult(Map.of("task", "检查定价页控制台报错", "background", "关注 4xx/5xx 请求", "label", "定价巡检")));
            ToolResult r1 = first.get();
            ToolResult r2 = second.get();

            assertTrue(r1.images().isEmpty());
            assertTrue(r2.images().isEmpty());
            assertTrue(r1.text().contains("注册流程可走通"), r1.text());
            assertTrue(r1.text().contains("model: gemini-2.5-flash"), r1.text());
            assertTrue(r1.text().contains("本轮没有浏览器操作证据"), r1.text());
            assertFalse(r1.text().contains("<!DOCTYPE html>"), "原始 HTML 不得泄漏进主代理上下文");
            assertEquals(2, routedModelsUsed.size());
            assertTrue(historySizes.stream().allMatch(size -> size == 2),
                "每个新建浏览器子代理必须从干净上下文启动（仅 system + 本次任务），不得继承主对话历史");
            assertTrue(promptsSeen.stream().anyMatch(p -> p.contains("使用测试邮箱 test@example.com")));
            assertTrue(promptsSeen.stream().anyMatch(p -> p.contains("关注 4xx/5xx 请求")));
            String id1 = r1.text().lines().filter(l -> l.startsWith("agent_id: ")).findFirst().orElseThrow();
            String id2 = r2.text().lines().filter(l -> l.startsWith("agent_id: ")).findFirst().orElseThrow();
            assertFalse(id1.equals(id2), "并行派发的浏览器子代理必须拥有独立 agent_id 与浏览器上下文");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void supportsResumeAgentIdAndEnforcesMaxSpawnsPerRun() throws IOException {
        Path workspace = Files.createDirectories(temp.resolve("workspace-2"));
        FakeBackend backend = new FakeBackend();
        List<String> promptsSeen = new ArrayList<>();
        AtomicInteger step = new AtomicInteger();
        ModelClient client = (request, definitions) -> {
            promptsSeen.add(request.getLast().content());
            int current = step.getAndIncrement();
            if (current == 0 || current == 2) {
                return new ModelResponse("",
                    List.of(new ToolCall("nav_" + current, "browser", Map.of("action", "screenshot"))));
            }
            return new ModelResponse("第 " + promptsSeen.size() + " 次完成", List.of());
        };
        try {
            BrowserSubagentTool.Dependencies dependencies = new BrowserSubagentTool.Dependencies(backend, "ses_2",
                "run_2", new PathValidator(workspace), client, new PolicyPermissionGate(PermissionMode.READ_ONLY),
                ApprovalBroker.denyAll(), new AgentLoop.Config(6, 4, "sys"), event -> {
                }, () -> false, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), null);
            BrowserSubagentTool subagent =
                new BrowserSubagentTool(dependencies, new BrowserSubagentTool.Budget(8, 1, 2));

            String first = subagent.execute(Map.of("task", "打开登录页"));
            String agentId = extractAgentId(first);
            assertEquals(1, backend.sessions.size());
            String liveBrowserSessionId = backend.sessions.getFirst();
            assertTrue(backend.closedSessions.isEmpty(), "正常完成并留存续跑上下文时不得提前关闭活跃页面");
            assertEquals(List.of(liveBrowserSessionId), backend.releasedControlSessions, "完成后必须释放控制态");

            String resumed = subagent.execute(Map.of("task", "点击继续", "resume_agent_id", agentId));
            assertTrue(resumed.contains("agent_id: " + agentId), resumed);
            assertTrue(promptsSeen.get(2).contains("继续同一浏览器子代理任务"));
            assertEquals(List.of(liveBrowserSessionId, liveBrowserSessionId), backend.sessions,
                "resume_agent_id 必须复用同一个未关闭的活跃 browserSessionId");
            assertTrue(backend.closedSessions.isEmpty(), "续跑前后均不得提前关闭活跃页面与网络缓冲");
            assertEquals(2, backend.releasedControlSessions.size());

            String exceeded = subagent.execute(Map.of("task", "再开一个子代理"));
            assertTrue(exceeded.startsWith("ERROR: 本轮浏览器子代理创建次数已达上限"), exceeded);
        } finally {
            BrowserSubagentTool.clearSession("ses_2");
        }
        assertEquals(1, backend.closedSessions.size(), "父会话清理时必须关闭仍留存的活跃子代理浏览器会话");
    }

    @Test
    void recordsSubagentExecutionAndExposesReplayPathInHostFacts() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace-rec"));
        BrowserEvidenceService evidence = new BrowserEvidenceService(temp.resolve("evidence-rec"), new ObjectMapper());
        FakeBackend backend = new FakeBackend(true);
        AtomicInteger turn = new AtomicInteger();
        ModelClient client = (request, definitions) -> turn.getAndIncrement() == 0
            ? new ModelResponse("", List.of(new ToolCall("c1", "browser", Map.of("action", "screenshot"))))
            : new ModelResponse("已完成录制任务。", List.of());

        String prevArtifacts = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", temp.resolve("artifacts-rec").toString());
        try {
            BrowserSubagentTool subagent =
                new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(backend, "ses_rec", "run_rec",
                    new PathValidator(workspace), client, new PolicyPermissionGate(PermissionMode.ASK),
                    ApprovalBroker.denyAll(), new AgentLoop.Config(6, 4, "parent"), event -> {
                    }, () -> false, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), evidence));

            String output = subagent.execute(Map.of("task", "记录测试过程", "label", "自动录屏"));
            String recordingLine =
                output.lines().filter(l -> l.startsWith("recording_path:")).findFirst().orElseThrow();
            assertTrue(recordingLine.endsWith(".replay.json"), recordingLine);
            assertTrue(
                backend.commands.stream().anyMatch(c -> "record".equals(c.get("op")) && "start".equals(c.get("mode"))));
            assertTrue(
                backend.commands.stream().anyMatch(c -> "record".equals(c.get("op")) && "stop".equals(c.get("mode"))));
            assertTrue(evidence.list("ses_rec", "run_rec", 10).stream().anyMatch(
                rec -> "record".equals(rec.action()) && rec.recordingPath() != null && !rec.recordingPath().isBlank()));
        } finally {
            if (prevArtifacts == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", prevArtifacts);
            }
        }
    }

    @Test
    void skipsRecordingByDefaultWhenHeadlessWithoutMirrorAndTrimsHistoricalScreenshotsToLastTwo() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace-fast"));
        FakeBackend backend = new FakeBackend(true);
        AtomicInteger turn = new AtomicInteger();
        List<Long> seenImagesPerTurn = new ArrayList<>();
        List<Boolean> sawCollapsedPlaceholder = new ArrayList<>();
        ModelClient client = (request, definitions) -> {
            long imgCount = request.stream().flatMap(m -> m.attachments().stream()).filter(a -> a.image()).count();
            seenImagesPerTurn.add(imgCount);
            sawCollapsedPlaceholder.add(request.stream().anyMatch(m -> m.content().contains("[已省略历史截图:")));
            int step = turn.getAndIncrement();
            if (step < 4) {
                return new ModelResponse("",
                    List.of(new ToolCall("shot_" + step, "browser", Map.of("action", "screenshot"))));
            }
            return new ModelResponse("4 轮截图巡检完成。", List.of());
        };

        BrowserSubagentTool subagent = new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(backend, "ses_fast",
            "run_fast", new PathValidator(workspace), client, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), new AgentLoop.Config(8, 4, "parent"), event -> {
            }, () -> false, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), null));

        String output = subagent.execute(Map.of("task", "检查页面状态", "label", "快速巡检"));
        assertTrue(output.contains("4 轮截图巡检完成"), output);
        assertFalse(backend.commands.stream().anyMatch(c -> "record".equals(c.get("op"))),
            "无头且无 UI mirror / 显式录屏请求时默认不应启动逐帧录屏");
        assertTrue(seenImagesPerTurn.stream().allMatch(count -> count <= 2L),
            "历史截图滑窗应严格限制每轮发给模型的图像块不超过 2 张: " + seenImagesPerTurn);
        assertEquals(2L, seenImagesPerTurn.getLast(), "末轮应保留最近 2 张截图");
        assertTrue(sawCollapsedPlaceholder.getLast(), "更早截图应降级为轻量文字占位");
    }

    @Test
    void namespacesChildBrowserApprovalsToAvoidCollisionAndDeadlock() throws Exception {
        FakeBackend backend = new FakeBackend();
        InMemoryApprovalBroker sharedApprovals = new InMemoryApprovalBroker(Duration.ofSeconds(10));
        CopyOnWriteArrayList<ApprovalRequired> requiredEvents = new CopyOnWriteArrayList<>();
        CountDownLatch twoArrived = new CountDownLatch(2);

        ModelClient modelA = newModelEmittingDuplicateCallId("任务A完成");
        ModelClient modelB = newModelEmittingDuplicateCallId("任务B完成");

        BrowserSubagentTool toolA =
            createTool(backend, "ses_ns", "run_a", modelA, sharedApprovals, requiredEvents, twoArrived);
        BrowserSubagentTool toolB =
            createTool(backend, "ses_ns", "run_b", modelB, sharedApprovals, requiredEvents, twoArrived);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ToolResult> futureA = pool.submit(() -> toolA
                .executeResult(new BrowserSubagentTool.Args("点击提交A", null, null, null, null, null, "browserA")));
            Future<ToolResult> futureB = pool.submit(() -> toolB
                .executeResult(new BrowserSubagentTool.Args("点击提交B", null, null, null, null, null, "browserB")));

            assertTrue(twoArrived.await(5, TimeUnit.SECONDS), "两个并发浏览器子代理都应发出审批事件且不冲突");
            assertEquals(2, sharedApprovals.pending().size(), "共享 ApprovalBroker 中两个子代理同名 call_1 必须带独立命名空间共存");
            List<String> ids = requiredEvents.stream().map(ApprovalRequired::callId).toList();
            assertEquals(2, ids.stream().distinct().count(), ids.toString());
            assertTrue(ids.stream().allMatch(id -> id.startsWith("bagent_") && id.endsWith(":dup_call_1")),
                ids.toString());

            assertTrue(sharedApprovals.resolve(ids.get(0), true));
            assertEquals(1, sharedApprovals.pending().size(), "放行一个子代理不应错误消耗另一个子代理的审批");
            assertTrue(sharedApprovals.resolve(ids.get(1), true));

            ToolResult resA = futureA.get(5, TimeUnit.SECONDS);
            ToolResult resB = futureB.get(5, TimeUnit.SECONDS);
            assertTrue(resA.text().contains("任务A完成"), resA.text());
            assertTrue(resB.text().contains("任务B完成"), resB.text());
        }
    }

    @Test
    void keepsResumableSessionOpenAndClosesOnLruEvictionAndSessionCleanup() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace-close"));
        FakeBackend backend = new FakeBackend();
        ModelClient okClient = (request, definitions) -> new ModelResponse("检查完毕。", List.of());

        String sessionId = "ses_lifecycle_lru";
        try {
            BrowserSubagentTool subagent =
                new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(backend, sessionId, "run_close",
                    new PathValidator(workspace), okClient, new PolicyPermissionGate(PermissionMode.ASK),
                    ApprovalBroker.denyAll(), new AgentLoop.Config(6, 4, "parent"), event -> {
                    }, () -> false, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), null),
                    new BrowserSubagentTool.Budget(6, 6, 3));

            List<String> spawnedBrowserIds = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                String out = subagent.execute(Map.of("task", "任务 " + i));
                spawnedBrowserIds.add(sessionId + "::browser::" + extractAgentId(out));
            }
            assertTrue(backend.closedSessions.isEmpty(), "前 3 个可续跑子代理完成后应保留活跃页面不关闭");
            assertEquals(spawnedBrowserIds, backend.releasedControlSessions, "每次正常完成后都必须释放控制态");

            // 第 4 个子代理触发 LRU 淘汰第 1 个，立即关闭第 1 个的 browserSessionId
            String fourthOut = subagent.execute(Map.of("task", "任务 4"));
            spawnedBrowserIds.add(sessionId + "::browser::" + extractAgentId(fourthOut));
            assertEquals(List.of(spawnedBrowserIds.getFirst()), backend.closedSessions,
                "第 4 个子代理应仅淘汰并关闭第 1 个子代理的浏览器会话");

            // 父会话清理时关闭其余 3 个保留中的活跃子代理会话
            BrowserSubagentTool.clearSession(sessionId);
            assertEquals(4, backend.closedSessions.size(), "父会话清理后 4 个子代理会话必须全部关闭");
            assertTrue(backend.closedSessions.containsAll(spawnedBrowserIds), backend.closedSessions.toString());
        } finally {
            BrowserSubagentTool.clearSession(sessionId);
        }
    }

    @Test
    void closesBrowserSessionImmediatelyOnFailureOrCancellationWhileKeepingHandoffOpen() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace-close-err"));
        ModelClient okClient = (request, definitions) -> new ModelResponse("检查完毕。", List.of());

        // 失败（MODEL_ERROR）时立即关闭 browserSessionId 且不留存死上下文
        FakeBackend failBackend = new FakeBackend();
        ModelClient failClient = (request, definitions) -> {
            throw new IllegalStateException("模型调用失败");
        };
        String failSession = "ses_lifecycle_fail";
        try {
            BrowserSubagentTool failSubagent =
                new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(failBackend, failSession, "run_fail",
                    new PathValidator(workspace), failClient, new PolicyPermissionGate(PermissionMode.ASK),
                    ApprovalBroker.denyAll(), new AgentLoop.Config(6, 4, "parent"), event -> {
                    }, () -> false, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), null));
            String failOut = failSubagent.execute(Map.of("task", "触发模型失败"));
            String failAgentId = extractAgentId(failOut);
            assertEquals(1, failBackend.closedSessions.size(), "子代理失败时必须立即关闭浏览器会话");
            assertEquals(failSession + "::browser::" + failAgentId, failBackend.closedSessions.getFirst());
            String resumeFailed = failSubagent.execute(Map.of("task", "尝试续跑失败子代理", "resume_agent_id", failAgentId));
            assertTrue(resumeFailed.startsWith("ERROR: 没有找到浏览器子代理"), resumeFailed);
        } finally {
            BrowserSubagentTool.clearSession(failSession);
        }

        // 取消（cancelled=true）时立即关闭 browserSessionId
        FakeBackend cancelBackend = new FakeBackend();
        AtomicBoolean cancelled = new AtomicBoolean(true);
        String cancelSession = "ses_lifecycle_cancel";
        try {
            BrowserSubagentTool cancelSubagent =
                new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(cancelBackend, cancelSession, "run_cancel",
                    new PathValidator(workspace), okClient, new PolicyPermissionGate(PermissionMode.ASK),
                    ApprovalBroker.denyAll(), new AgentLoop.Config(6, 4, "parent"), event -> {
                    }, cancelled::get, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), null));
            String cancelOut = cancelSubagent.execute(Map.of("task", "已被取消的任务"));
            assertTrue(cancelOut.contains("已取消"), cancelOut);
            assertEquals(1, cancelBackend.closedSessions.size(), "子代理取消时必须立即关闭浏览器会话");
        } finally {
            BrowserSubagentTool.clearSession(cancelSession);
        }

        // 遇到 handoff（需用户接管登录）时保留浏览器页面，不提前关闭
        FakeBackend handoffBackend = new FakeBackend();
        AtomicInteger handoffTurn = new AtomicInteger();
        ModelClient handoffClient =
            (request,
                definitions) -> handoffTurn.getAndIncrement() == 0
                    ? new ModelResponse("",
                        List.of(new ToolCall("h1", "browser",
                            Map.of("action", "handoff", "kind", "auth", "reason", "请登录"))))
                    : new ModelResponse("等待用户登录。", List.of());
        String handoffSession = "ses_handoff";
        try {
            BrowserSubagentTool handoffSubagent = new BrowserSubagentTool(
                new BrowserSubagentTool.Dependencies(handoffBackend, handoffSession, "run_handoff",
                    new PathValidator(workspace), handoffClient, new PolicyPermissionGate(PermissionMode.ASK),
                    ApprovalBroker.denyAll(), new AgentLoop.Config(6, 4, "parent"), event -> {
                    }, () -> false, SpawnAgentTool.UsageSink.none(), null, null));

            handoffSubagent.execute(Map.of("task", "登录后台"));
            assertTrue(handoffBackend.closedSessions.isEmpty(), "等待用户 handoff 接管时应保留页面打开");
        } finally {
            BrowserSubagentTool.clearSession(handoffSession);
        }
    }

    @Test
    void surfacesSavedScreenshotPathsInReturnSummaryAndCapsToLatestThree() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace-shots"));
        BrowserEvidenceService evidence =
            new BrowserEvidenceService(temp.resolve("evidence-shots"), new ObjectMapper());
        FakeBackend backend = new FakeBackend();
        List<SessionEvent> events = new ArrayList<>();
        AtomicInteger turn = new AtomicInteger();
        ModelClient client = (request, definitions) -> {
            int step = turn.getAndIncrement();
            if (step < 4) {
                return new ModelResponse("",
                    List.of(new ToolCall("shot_" + step, "browser", Map.of("action", "screenshot"))));
            }
            return new ModelResponse("验证通过，控制台无错误。", List.of());
        };

        String prevArtifacts = System.getProperty("pilot.artifacts.dir");
        Path artifactsDir = temp.resolve("artifacts-shots");
        System.setProperty("pilot.artifacts.dir", artifactsDir.toString());
        try {
            BrowserSubagentTool subagent =
                new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(backend, "ses_shots", "run_shots",
                    new PathValidator(workspace), client, new PolicyPermissionGate(PermissionMode.ASK),
                    ApprovalBroker.denyAll(), new AgentLoop.Config(10, 4, "parent"), events::add, () -> false,
                    SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), evidence));

            ToolResult result = subagent.executeResult(Map.of("task", "完成验收并留截图"));
            String text = result.text();
            String beforeFacts = text.substring(0, text.indexOf("<browser_host_facts>"));
            String surfacedLine = beforeFacts.lines().filter(l -> l.startsWith("截图证据: ")).findFirst().orElse("");
            assertFalse(surfacedLine.isBlank(), text);

            String[] surfacedPaths = surfacedLine.substring("截图证据: ".length()).split(", ");
            assertEquals(3, surfacedPaths.length, surfacedLine);
            for (String rawPath : surfacedPaths) {
                Path shot = Path.of(rawPath);
                assertTrue(shot.isAbsolute(), rawPath);
                assertTrue(shot.startsWith(artifactsDir.toAbsolutePath().normalize()), rawPath);
                assertTrue(shot.getFileName().toString().startsWith("shot-"), rawPath);
                assertTrue(shot.getFileName().toString().endsWith(".jpg"), rawPath);
                assertTrue(Files.isRegularFile(shot), rawPath);
            }
            assertTrue(text.contains("screenshots_saved_in_evidence: 4"), text);
            assertTrue(text.contains("latest_screenshot_path: " + surfacedPaths[2]), text);
            assertTrue(text.contains("screenshot_paths: [" + String.join(", ", surfacedPaths) + "]"), text);
            assertTrue(events.stream()
                .anyMatch(e -> e instanceof SubagentFinished sf && sf.ok() && sf.summary().contains(surfacedLine)));
        } finally {
            if (prevArtifacts == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", prevArtifacts);
            }
        }
    }

    @Test
    void omitsScreenshotSummaryWhenNoneCapturedAndPreservesOnFailure() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace-shot-edges"));
        ModelClient noShotClient = (request, definitions) -> new ModelResponse("仅文字总结", List.of());
        BrowserSubagentTool noShotTool =
            new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(new FakeBackend(), "ses_noshots",
                "run_noshots", new PathValidator(workspace), noShotClient, new PolicyPermissionGate(PermissionMode.ASK),
                ApprovalBroker.denyAll(), new AgentLoop.Config(6, 4, "parent"), event -> {
                }, () -> false, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), null));
        String noShotOutput = noShotTool.execute(Map.of("task", "不截图直接结束"));
        assertFalse(noShotOutput.contains("截图证据:"), noShotOutput);

        // 截图后子代理失败（MODEL_ERROR）时，已落盘截图路径仍应回传
        AtomicInteger errTurn = new AtomicInteger();
        ModelClient errorAfterShotClient = (request, definitions) -> {
            if (errTurn.getAndIncrement() == 0) {
                return new ModelResponse("", List.of(new ToolCall("s0", "browser", Map.of("action", "screenshot"))));
            }
            throw new IllegalStateException("模拟中途异常");
        };
        BrowserSubagentTool errorTool = new BrowserSubagentTool(
            new BrowserSubagentTool.Dependencies(new FakeBackend(), "ses_errshot", "run_errshot",
                new PathValidator(workspace), errorAfterShotClient, new PolicyPermissionGate(PermissionMode.ASK),
                ApprovalBroker.denyAll(), new AgentLoop.Config(6, 4, "parent"), event -> {
                }, () -> false, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), null));
        String errorOutput = errorTool.execute(Map.of("task", "复现异常并截图"));
        assertTrue(errorOutput.startsWith("ERROR: 浏览器子代理未完成：MODEL_ERROR"), errorOutput);
        String errBeforeFacts = errorOutput.substring(0, errorOutput.indexOf("<browser_host_facts>"));
        String errShotLine = errBeforeFacts.lines().filter(l -> l.startsWith("截图证据: ")).findFirst().orElse("");
        assertFalse(errShotLine.isBlank(), errorOutput);
        assertTrue(Files.isRegularFile(Path.of(errShotLine.substring("截图证据: ".length()).strip())), errShotLine);
    }

    private BrowserSubagentTool createTool(FakeBackend backend, String sessionId, String runId, ModelClient model,
        ApprovalBroker approvals, List<ApprovalRequired> captured, CountDownLatch latch) {
        return new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(backend, sessionId, runId,
            new PathValidator(temp), model, new PolicyPermissionGate(PermissionMode.ASK), approvals,
            new AgentLoop.Config(6, 0, 3, "sys"), event -> {
                if (event instanceof ApprovalRequired req) {
                    captured.add(req);
                    latch.countDown();
                }
            }, () -> false, SpawnAgentTool.UsageSink.none(), new BrowserHandoffBroker(), record -> {
            }));
    }

    private static ModelClient newModelEmittingDuplicateCallId(String conclusion) {
        AtomicInteger turn = new AtomicInteger();
        return (messages, toolDefs) -> turn.incrementAndGet() == 1
            ? new ModelResponse("点击操作",
                List.of(new ToolCall("dup_call_1", "browser", Map.of("action", "click", "selector", "#go"))))
            : new ModelResponse(conclusion, List.of());
    }

    private static String extractAgentId(String output) {
        return output.lines().filter(l -> l.startsWith("agent_id: ")).findFirst().orElseThrow()
            .substring("agent_id: ".length()).strip();
    }

    private static final class FakeBackend implements BrowserBackend {
        private final List<Map<String, Object>> commands = new ArrayList<>();
        private final List<String> sessions = new ArrayList<>();
        private final List<String> closedSessions = new CopyOnWriteArrayList<>();
        private final List<String> releasedControlSessions = new CopyOnWriteArrayList<>();
        private final boolean recordSupported;

        private FakeBackend() {
            this(false);
        }

        private FakeBackend(boolean recordSupported) {
            this.recordSupported = recordSupported;
        }

        @Override
        public Availability availability() {
            return Availability.ready();
        }

        @Override
        public boolean supportsProcessRecording() {
            return recordSupported;
        }

        @Override
        public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
            commands.add(command);
            sessions.add(sessionId);
            if ("screenshot".equals(command.get("op"))) {
                try {
                    Path path = Path.of(String.valueOf(command.get("path")));
                    Files.createDirectories(path.getParent());
                    ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", path.toFile());
                    return new Reply("已截图", path.toString(),
                        Map.of("url", "http://127.0.0.1:5173/?q=private-data", "title", "Demo", "tabId", "tab-1"));
                } catch (IOException e) {
                    throw new BrowserException(e.getMessage());
                }
            }
            if ("click".equals(command.get("op"))) {
                return new Reply("已点击 #save", null,
                    Map.of("url", "http://127.0.0.1:5173/", "activeTabId", "tab-2", "failedRequests", 1));
            }
            if ("record".equals(command.get("op")) && "stop".equals(command.get("mode"))) {
                try {
                    Path path = Path.of(String.valueOf(command.get("path")));
                    Files.createDirectories(path.getParent());
                    Files.writeString(path, "{\"version\":1,\"frames\":[],\"actions\":[]}");
                    return new Reply("已保存录像", null,
                        Map.of("url", "http://127.0.0.1:5173/", "recording", Map.of("path", path.toString())));
                } catch (IOException e) {
                    throw new BrowserException(e.getMessage());
                }
            }
            return new Reply("ok", null, Map.of("url", "http://127.0.0.1:5173/"));
        }

        @Override
        public void releaseTurnControl(String sessionId) {
            releasedControlSessions.add(sessionId);
        }

        @Override
        public void closeSession(String sessionId) {
            closedSessions.add(sessionId);
        }
    }
}
