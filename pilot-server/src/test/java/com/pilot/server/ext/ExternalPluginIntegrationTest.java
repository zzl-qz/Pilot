package com.pilot.server.ext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.kit.test.FixedClock;
import com.pilot.kit.wire.RpcResponse;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.rpc.RpcController;
import com.pilot.server.store.JdbcProjectRepository;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.store.StorageHealthService;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.ObjectMapper;

/** 验证 pilot-kit 的 ext（PluginHost）与 schema（TsEmitter）均已在生产链路上打通。 */
class ExternalPluginIntegrationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Path repoRoot() {
        Path current = Path.of(System.getProperty("basedir", ".")).toAbsolutePath().normalize();
        return Files.isDirectory(current.resolve("examples")) ? current : current.getParent();
    }

    @Test
    void loadsCallsUnloadsExternalPluginThroughRpcAndWorkspaceToolFactory(@TempDir Path dir) throws Exception {
        Path root = repoRoot();
        Path tsManifest = root.resolve("examples/plugins/hello-ts/manifest.json");
        assertTrue(Files.isRegularFile(tsManifest), "示例插件清单应存在：" + tsManifest);

        SqliteStore store = new SqliteStore(dir.resolve("ext.db"));
        SessionService sessions =
            new SessionService(FixedClock.utc(Instant.parse("2026-12-01T00:00:00Z")), new InMemorySessionRepository());
        try (ExternalPluginService plugins =
            new ExternalPluginService(dir.resolve("plugins"), MAPPER, Set.of("read_only"))) {
            RpcController rpc = new RpcController(MAPPER, sessions, new JdbcProjectRepository(store),
                new StorageHealthService(), plugins);

            // 1. TsEmitter 实时生成 RPC TypeScript 声明
            String dts = rpc.typeDeclarations();
            assertTrue(dts.contains("export interface RpcSessionListParams"), dts);
            assertTrue(dts.contains("export interface RpcPluginSummary"), dts);
            assertTrue(dts.contains("export interface RpcPluginSnapshot"), dts);

            // 2. 通过 RPC 动态加载跨进程 Node 插件（无需重启）
            String loadJson = MAPPER.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "plugins.load",
                "params", Map.of("manifestPath", tsManifest.toString(), "workdir", root.toString())));
            RpcResponse loadRes = assertInstanceOf(RpcResponse.class, rpc.handle(loadJson).getBody());
            assertFalse(loadRes.isError(), String.valueOf(loadRes.error()));
            ExternalPluginService.PluginSummary summary =
                assertInstanceOf(ExternalPluginService.PluginSummary.class, loadRes.result());
            assertEquals("hello-ts", summary.id());
            assertTrue(summary.alive());
            assertEquals(2, summary.tools().size());

            // 3. WorkspaceToolFactory.sessionExtras 自动暴露外部插件工具，可直接执行
            WorkspaceToolFactory factory = new WorkspaceToolFactory(
                new AgentProperties(dir.toString(), PermissionMode.AUTO, 6, 3, 20, 60, 0, null, null),
                new WebSearchProperties(false, "", "", ""), SnapshotSink.none(), MAPPER);
            factory.setExternalPlugins(plugins);
            List<Tool> extras = factory.sessionExtras("s1", dir.toString());
            Tool greet = extras.stream().filter(t -> "ext_hello_ts_hello_greet".equals(t.name())).findFirst()
                .orElseThrow(() -> new AssertionError("未从 WorkspaceToolFactory 导出外部插件工具"));
            assertTrue(greet.readOnly());
            assertTrue(greet.execute(Map.of("name", "Pilot")).contains("你好，Pilot"));

            // 4. plugins.list 可观测，plugins.unload 动态卸载并移除工具
            RpcResponse listRes = assertInstanceOf(RpcResponse.class,
                rpc.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"plugins.list\",\"params\":{}}").getBody());
            ExternalPluginService.Snapshot snap =
                assertInstanceOf(ExternalPluginService.Snapshot.class, listRes.result());
            assertEquals(1, snap.plugins().size());

            RpcResponse unloadRes = assertInstanceOf(RpcResponse.class, rpc.handle(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"plugins.unload\",\"params\":{\"pluginId\":\"hello-ts\"}}")
                .getBody());
            assertFalse(unloadRes.isError());
            assertTrue(factory.sessionExtras("s1", dir.toString()).stream()
                .noneMatch(t -> "ext_hello_ts_hello_greet".equals(t.name())));
        }
    }
}
