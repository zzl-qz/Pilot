package com.pilot.kit.wire;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.junit.jupiter.api.Test;

import com.pilot.kit.schema.Param;

import tools.jackson.databind.ObjectMapper;

class WireKitTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    record EchoParams(@Param(required = true, desc = "消息正文") String text,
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

        RpcResponse ok = dispatcher.dispatch(RpcRequest.call(1, "demo.echo", Map.of("text", "hi", "repeat", 2)));
        assertFalse(ok.isError());
        assertEquals("hihi", ok.result());
        String okJson = Jsons.toJson(ok);
        assertFalse(okJson.contains("\"error\""), "JSON-RPC 2.0 成功响应不得序列化 error 字段: " + okJson);
        assertTrue(okJson.contains("\"result\":\"hihi\""), okJson);

        RpcResponse invalid = dispatcher.dispatch(RpcRequest.call(2, "demo.echo", Map.of("repeat", 99)));
        assertTrue(invalid.isError());
        assertEquals(RpcError.INVALID_PARAMS, invalid.error().code());
        String errJson = Jsons.toJson(invalid);
        assertFalse(errJson.contains("\"result\""), "JSON-RPC 2.0 错误响应不得序列化 result 字段: " + errJson);
        assertTrue(errJson.contains("\"error\":{"), errJson);

        RpcResponse notFound = dispatcher.dispatch(RpcRequest.call(3, "demo.missing", Map.of()));
        assertEquals(RpcError.NOT_FOUND, notFound.error().code());

        RpcResponse unknown = dispatcher.dispatch(RpcRequest.call(4, "no.such", Map.of()));
        assertEquals(RpcError.METHOD_NOT_FOUND, unknown.error().code());

        RpcResponse discover = dispatcher.dispatch(RpcRequest.call("d1", "rpc.discover", Map.of()));
        Map<String, Object> methods = (Map<String, Object>)discover.result();
        assertTrue(methods.containsKey("demo.echo"));
        assertTrue(methods.containsKey("rpc.discover"));

        Object batch = dispatcher.dispatchJson(MAPPER,
            "[{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"demo.echo\",\"params\":{\"text\":\"a\"}},"
                + "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"unknown\"}]");
        List<RpcResponse> batchList = assertInstanceOf(List.class, batch);
        assertEquals(2, batchList.size());
        assertEquals("a", batchList.get(0).result());
        assertEquals(RpcError.METHOD_NOT_FOUND, batchList.get(1).error().code());

        RpcResponse badJson = assertInstanceOf(RpcResponse.class, dispatcher.dispatchJson(MAPPER, "{broken"));
        assertEquals(RpcError.PARSE_ERROR, badJson.error().code());
    }

    @Test
    void pageResultSlicesSafely() {
        PageResult<String> page = PageResult.slice(List.of("a", "b", "c", "d", "e"), 1, 2, 10);
        assertEquals(List.of("b", "c"), page.items());
        assertEquals(5, page.total());
        assertTrue(page.hasMore());

        PageResult<String> tail = PageResult.slice(List.of("a", "b"), 5, 2, 10);
        assertTrue(tail.items().isEmpty());
        assertFalse(tail.hasMore());
    }
}
