package com.pilot.kit.wire;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.Setter;

/**
 * JSON-RPC 2.0 标准错误对象
 */
@Getter
@Setter
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RpcError {

    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;
    public static final int CONFLICT = -32001;
    public static final int FORBIDDEN = -32003;
    public static final int NOT_FOUND = -32004;

    private int code; // 错误码
    private String message; // 错误说明
    private Object data; // 可选附加错误明细

    public RpcError() {
    }

    public RpcError(int code, String message, Object data) {
        this.code = code;
        this.message = (message == null || message.isBlank()) ? "请求失败" : message;
        this.data = data;
    }

    public static RpcError of(int code, String message) {
        return new RpcError(code, message, null);
    }
}
