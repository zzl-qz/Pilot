package com.pilot.kit.wire;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * JSON-RPC 2.0 标准错误对象（P5）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RpcError(int code, String message, Object data) {
    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;
    public static final int CONFLICT = -32001;
    public static final int FORBIDDEN = -32003;
    public static final int NOT_FOUND = -32004;

    public RpcError {
        message = message == null || message.isBlank() ? "请求失败" : message;
    }

    public static RpcError of(int code, String message) {
        return new RpcError(code, message, null);
    }
}
