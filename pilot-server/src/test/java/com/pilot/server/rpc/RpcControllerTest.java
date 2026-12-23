package com.pilot.server.rpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.kit.test.FixedClock;
import com.pilot.kit.wire.PageResult;
import com.pilot.kit.wire.RpcError;
import com.pilot.kit.wire.RpcResponse;
import com.pilot.server.ext.ExternalPluginService;
import com.pilot.server.store.JdbcProjectRepository;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.store.StorageHealthService;

import tools.jackson.databind.ObjectMapper;

class RpcControllerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void dispatchesSessionsProjectsHealthAndErrorCodes(@TempDir Path dir) {
        SqliteStore store = new SqliteStore(dir.resolve("rpc.db"));
        var repo = new InMemorySessionRepository();
        Session created = repo.create("s-1", "测试会话", dir.toString(), Instant.parse("2026-12-01T00:00:00Z"), "", false);
        SessionService sessions = new SessionService(FixedClock.utc(Instant.parse("2026-12-01T00:00:00Z")), repo);
        RpcController controller =
            new RpcController(MAPPER, sessions, new JdbcProjectRepository(store), new StorageHealthService());

        // 1. rpc.discover
        Map<String, Object> methods = controller.discover();
        assertTrue(methods.containsKey("sessions.list"));
        assertTrue(methods.containsKey("sessions.get"));
        assertTrue(methods.containsKey("projects.list"));
        assertTrue(methods.containsKey("system.health"));
        assertTrue(methods.containsKey("plugins.list"));
        assertTrue(methods.containsKey("plugins.load"));
        assertTrue(methods.containsKey("plugins.unload"));
        assertTrue(controller.typeDeclarations().contains("export interface RpcSessionSummary"));

        // 2. sessions.list 分页调用
        RpcResponse listRes = assertInstanceOf(RpcResponse.class, controller
            .handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"sessions.list\",\"params\":{\"limit\":10}}").getBody());
        assertFalse(listRes.isError());
        PageResult<RpcController.SessionSummary> page = assertInstanceOf(PageResult.class, listRes.getResult());
        assertEquals(1, page.getTotal());
        assertEquals(created.id(), page.getItems().getFirst().sessionId());

        // 3. sessions.get 不存在返回 NOT_FOUND
        RpcResponse missing =
            assertInstanceOf(RpcResponse.class,
                controller.handle(
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"sessions.get\",\"params\":{\"sessionId\":\"none\"}}")
                    .getBody());
        assertTrue(missing.isError());
        assertEquals(RpcError.NOT_FOUND, missing.getError().getCode());

        // 4. 缺必填参数返回 INVALID_PARAMS
        RpcResponse badParams = assertInstanceOf(RpcResponse.class,
            controller.handle("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"sessions.get\",\"params\":{}}").getBody());
        assertEquals(RpcError.INVALID_PARAMS, badParams.getError().getCode());

        // 5. 批量请求
        List<RpcResponse> batch = assertInstanceOf(List.class,
            controller.handle("[{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"system.health\"},"
                + "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"projects.list\"}]").getBody());
        assertEquals(2, batch.size());
        assertFalse(batch.get(0).isError());
        assertFalse(batch.get(1).isError());
    }

    @Test
    void validatesRequiredDependenciesAndHandlesDisabledPluginsAndNotifications(@TempDir Path dir) {
        SqliteStore store = new SqliteStore(dir.resolve("rpc-edge.db"));
        var projects = new JdbcProjectRepository(store);
        var sessions =
            new SessionService(FixedClock.utc(Instant.parse("2026-12-01T00:00:00Z")), new InMemorySessionRepository());
        var health = new StorageHealthService();

        assertThrows(IllegalArgumentException.class, () -> new RpcController(null, sessions, projects, health));
        assertThrows(IllegalArgumentException.class, () -> new RpcController(MAPPER, null, projects, health));
        assertThrows(IllegalArgumentException.class, () -> new RpcController(MAPPER, sessions, null, health));
        assertThrows(IllegalArgumentException.class, () -> new RpcController(MAPPER, sessions, projects, null));

        RpcController controller = new RpcController(MAPPER, sessions, projects, health);
        assertTrue(controller.typeDeclarations().startsWith("// Auto-generated at runtime by com.pilot.kit.schema.TsEmitter"));

        // 通知请求（无 id）应返回 204 No Content
        var notifyRes = controller.handle("{\"jsonrpc\":\"2.0\",\"method\":\"system.health\"}");
        assertEquals(HttpStatus.NO_CONTENT, notifyRes.getStatusCode());
        assertNull(notifyRes.getBody());

        // 未启用外部插件宿主时：plugins.list 返回空快照，load / unload 返回 CONFLICT
        RpcResponse listRes = assertInstanceOf(RpcResponse.class,
            controller.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"plugins.list\",\"params\":{}}").getBody());
        assertFalse(listRes.isError());
        ExternalPluginService.Snapshot snapshot =
            assertInstanceOf(ExternalPluginService.Snapshot.class, listRes.getResult());
        assertTrue(snapshot.plugins().isEmpty());
        assertTrue(snapshot.errors().isEmpty());

        RpcResponse loadRes = assertInstanceOf(RpcResponse.class, controller
            .handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"plugins.load\",\"params\":{\"manifestPath\":\"/tmp/m.json\"}}")
            .getBody());
        assertTrue(loadRes.isError());
        assertEquals(RpcError.CONFLICT, loadRes.getError().getCode());

        RpcResponse unloadRes = assertInstanceOf(RpcResponse.class, controller
            .handle("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"plugins.unload\",\"params\":{\"pluginId\":\"demo\"}}")
            .getBody());
        assertTrue(unloadRes.isError());
        assertEquals(RpcError.CONFLICT, unloadRes.getError().getCode());
    }
}
