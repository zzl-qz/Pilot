package com.pilot.kit.wire;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * JSON-RPC 2.0 响应信封（P5）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RpcResponse(String jsonrpc, Object id, Object result, RpcError error) {
    public static RpcResponse ok(Object id, Object result) {
        return new RpcResponse(RpcRequest.VERSION, id, result, null);
    }

    public static RpcResponse fail(Object id, int code, String message) {
        return new RpcResponse(RpcRequest.VERSION, id, null, RpcError.of(code, message));
    }

    public static RpcResponse fail(Object id, RpcError error) {
        return new RpcResponse(RpcRequest.VERSION, id, null, error);
    }

    @JsonIgnore
    public boolean isError() {
        return error != null;
    }
}
