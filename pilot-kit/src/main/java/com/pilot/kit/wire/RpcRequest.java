package com.pilot.kit.wire;

import java.util.Map;

/**
 * JSON-RPC 2.0 请求信封（P5）。
 */
public record RpcRequest(String jsonrpc, Object id, String method, Map<String, Object> params) {
    public static final String VERSION = "2.0";

    public RpcRequest {
        params = params == null ? Map.of() : params;
    }

    public static RpcRequest call(Object id, String method, Map<String, Object> params) {
        return new RpcRequest(VERSION, id, method, params == null ? Map.of() : params);
    }

    public boolean isValidProtocol() {
        return VERSION.equals(jsonrpc) && method != null && !method.isBlank();
    }

    public boolean isNotification() {
        return id == null;
    }
}
