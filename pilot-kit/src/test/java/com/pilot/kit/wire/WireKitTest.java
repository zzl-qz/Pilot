package com.pilot.kit.wire;

import com.pilot.kit.schema.Param;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WireKitTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    record EchoParams(
            @Param(required = true, desc = "消息正文") String text,
            @Param(required = false, min = 1, max = 5) Integer repeat) {
    }

    @Test
    @SuppressWarnings("unchecked")
    void dispatchesTypedMethodsDiscoverAndBatches() {
        RpcDispatcher dispatcher = new RpcDispatcher()
                .register("demo.echo", "重复输出文本", EchoParams.class,
                        p -> p.text().repeat(p.repeat() == null ? 1 : p.repeat()))
                .register("demo.missing", "触发不存在错误", Map.of(), p -> {
                    throw new NoSuchElementException("会话不存在");
                });

        RpcRequest req = RpcRequest.call(1, "demo.echo", Map.of("text", "hi", "repeat", 2));
        String reqJson = Jsons.toJson(req);
        assertFalse(reqJson.contains("validProtocol"), "RpcRequest 序列化不得泄露辅助布尔字段: " + reqJson);
        assertFalse(reqJson.contains("notification"), "RpcRequest 序列化不得泄露辅助布尔字段: " + reqJson);

        RpcResponse ok = dispatcher.dispatch(req);
        assertFalse(ok.isError());
        assertEquals("hihi", ok.getResult());
        String okJson = Jsons.toJson(ok);
        assertFalse(okJson.contains("\"error\""), "JSON-RPC 2.0 成功响应不得序列化 error 字段: " + okJson);
        assertTrue(okJson.contains("\"result\":\"hihi\""), okJson);

        RpcResponse invalid = dispatcher.dispatch(RpcRequest.call(2, "demo.echo", Map.of("repeat", 99)));
        assertTrue(invalid.isError());
        assertEquals(RpcError.INVALID_PARAMS, invalid.getError().getCode());
        String errJson = Jsons.toJson(invalid);
        assertFalse(errJson.contains("\"result\""), "JSON-RPC 2.0 错误响应不得序列化 result 字段: " + errJson);
        assertTrue(errJson.contains("\"error\":{"), errJson);

        RpcResponse notFound = dispatcher.dispatch(RpcRequest.call(3, "demo.missing", Map.of()));
        assertEquals(RpcError.NOT_FOUND, notFound.getError().getCode());

        RpcResponse unknown = dispatcher.dispatch(RpcRequest.call(4, "no.such", Map.of()));
        assertEquals(RpcError.METHOD_NOT_FOUND, unknown.getError().getCode());

        RpcResponse discover = dispatcher.dispatch(RpcRequest.call("d1", "rpc.discover", Map.of()));
        Map<String, Object> methods = (Map<String, Object>) discover.getResult();
        assertTrue(methods.containsKey("demo.echo"));
        assertTrue(methods.containsKey("rpc.discover"));

        Object batch = dispatcher.dispatchJson(MAPPER,
                "[{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"demo.echo\",\"params\":{\"text\":\"a\"}},"
                        + "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"unknown\"}]");
        List<RpcResponse> batchList = assertInstanceOf(List.class, batch);
        assertEquals(2, batchList.size());
        assertEquals("a", batchList.get(0).getResult());
        assertEquals(RpcError.METHOD_NOT_FOUND, batchList.get(1).getError().getCode());

        RpcResponse badJson = assertInstanceOf(RpcResponse.class, dispatcher.dispatchJson(MAPPER, "{broken"));
        assertEquals(RpcError.PARSE_ERROR, badJson.getError().getCode());
    }

    @Test
    void pageResultSlicesSafelyAndSerializesCleanly() {
        PageResult<String> page = PageResult.slice(List.of("a", "b", "c", "d", "e"), 1, 2, 10);
        assertEquals(List.of("b", "c"), page.getItems());
        assertEquals(5, page.getTotal());
        assertTrue(page.isHasMore());

        String pageJson = Jsons.toJson(page);
        assertTrue(pageJson.contains("\"hasMore\":true"), pageJson);
        assertTrue(pageJson.contains("\"items\":[\"b\",\"c\"]"), pageJson);

        PageResult<String> tail = PageResult.slice(List.of("a", "b"), 5, 2, 10);
        assertTrue(tail.getItems().isEmpty());
        assertFalse(tail.isHasMore());
    }
}
