package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.loop.CompactionStateSnapshot;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.repository.memory.InMemoryPlanRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.workspace.RunSnapshotService;

/** 验证服务端 {@link CompactionStateCollector} 实时采集活跃受管服务、任务目标/非目标、计划与修改文件。 */
class CompactionStateCollectorTest {

    @TempDir
    Path tempDir;

    @Test
    void collectsLiveManagedServicesTaskContractPlanAndModifiedFilesAndDropsStoppedServices() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("workspace"));
        Path edited = workspace.resolve("src/App.java");
        Files.createDirectories(edited.getParent());
        Files.writeString(edited, "class App {}\n");

        var mapper = Jsons.mapper();
        PilotDataDir dataDir = new PilotDataDir(tempDir.resolve("data").toString());
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        InMemoryPlanRepository plans = new InMemoryPlanRepository();
        RunSnapshotService snapshots = new RunSnapshotService(mapper, dataDir);

        String sessionId = "sess-compact-1";
        String runId = "run-compact-1";
        taskControls.start(sessionId, "构建前后端联调环境，详见 docs/stage2-plan.md", List.of("禁止修改认证模块", "保持端口向后兼容"), List.of());
        plans.save(sessionId, List.of(new PlanItem("启动本地服务", "completed"), new PlanItem("验证联调接口", "in_progress")));
        snapshots.bind(runId, workspace);
        snapshots.beforeWrite(edited);
        Files.writeString(edited, "class App { int v = 2; }\n");
        snapshots.afterWrite(edited);

        try (CommandTaskManager tasks = new CommandTaskManager(tempDir.resolve("cmd"), mapper);
            ServiceHarness harness = new ServiceHarness(tasks)) {
            String javaBin =
                Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java").toString();
            // 启动一个轻量本地回环 HTTP 探活服务（跨平台仅依赖当前 JDK，不依赖 python/node）
            Path serverSrc = workspace.resolve("MiniServer.java");
            Files.writeString(serverSrc, """
                import com.sun.net.httpserver.HttpServer;
                import java.net.InetSocketAddress;
                public class MiniServer {
                    public static void main(String[] args) throws Exception {
                        int port = Integer.parseInt(System.getenv("PORT"));
                        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                        s.createContext("/health", ex -> {
                            byte[] ok = "ok".getBytes();
                            ex.sendResponseHeaders(200, ok.length);
                            ex.getResponseBody().write(ok);
                            ex.close();
                        });
                        s.start();
                        Thread.sleep(30_000L);
                    }
                }
                """);

            ServiceHarness.ServiceOutcome started = harness.start(new ServiceHarness.StartRequest(sessionId, runId,
                "mini-api", "\"" + javaBin + "\" MiniServer.java", new PathValidator(workspace), ".", null, true,
                "PORT", Map.of(), "http://127.0.0.1:${PORT}/health", null, null, 20, () -> false, null));
            assertTrue(started.ok(), started.message() + "\n" + started.logTail());

            CompactionStateCollector collector =
                new CompactionStateCollector(() -> harness, taskControls, plans, snapshots);
            CompactionStateSnapshot snapshot = collector.collect(sessionId, runId);
            String xml = snapshot.renderXml();

            assertTrue(xml.contains("objective: 构建前后端联调环境，详见 docs/stage2-plan.md"), xml);
            assertTrue(xml.contains("plan_path: docs/stage2-plan.md"), xml);
            assertTrue(xml.contains("禁止修改认证模块"), xml);
            assertTrue(xml.contains("- src/App.java"), xml);
            assertEquals(1, snapshot.activeServices().size(), xml);
            CompactionStateSnapshot.ActiveService svc = snapshot.activeServices().getFirst();
            assertEquals("mini-api", svc.name());
            assertEquals("READY", svc.status());
            assertTrue(svc.pid() != null && svc.pid() > 0L, xml);
            assertTrue(svc.port() != null && svc.port() > 0, xml);
            assertTrue(xml.contains("name=mini-api status=READY pid=" + svc.pid() + " port=" + svc.port()
                + " url=http://127.0.0.1:" + svc.port() + "/health"), xml);

            // 停止服务后，再次采集应立即反映活跃服务为空
            assertTrue(harness.stop(sessionId, "mini-api").ok());
            CompactionStateSnapshot afterStop = collector.collect(sessionId, runId);
            assertTrue(afterStop.activeServices().isEmpty());
            assertFalse(afterStop.renderXml().contains("name=mini-api"));
            assertTrue(afterStop.renderXml().contains("active_services: none"));
        }
    }

    @Test
    void preservesUpToSixVerbatimOpenPlanStepsInStateSnapshot() {
        InMemoryPlanRepository plans = new InMemoryPlanRepository();
        String sessionId = "sess-open-steps";
        plans.save(sessionId,
            List.of(new PlanItem("已完成步骤一", "completed"), new PlanItem("实现登录校验接口", "in_progress"),
                new PlanItem("补齐刷新令牌单测", "pending"), new PlanItem("接入限流中间件", "pending"),
                new PlanItem("验证跨端 Cookie 行为", "pending"), new PlanItem("补充审计日志字段", "pending"),
                new PlanItem("运行全量回归测试", "pending"), new PlanItem("超出六条上限的第七步", "pending")));

        CompactionStateCollector collector = new CompactionStateCollector(null, null, plans, null);
        CompactionStateSnapshot snapshot = collector.collect(sessionId, null);
        String xml = snapshot.renderXml();

        assertTrue(xml.contains("session-plan (1/8 completed)"), xml);
        assertTrue(xml.contains("[plan/in_progress] 实现登录校验接口"), xml);
        assertTrue(xml.contains("[plan/pending] 补齐刷新令牌单测"), xml);
        assertTrue(xml.contains("[plan/pending] 运行全量回归测试"), xml);
        assertFalse(xml.contains("已完成步骤一"), "已完成步骤不应占用未完成槽位：" + xml);
        assertFalse(xml.contains("超出六条上限的第七步"), "未完成步骤应封顶 6 条：" + xml);
    }
}
