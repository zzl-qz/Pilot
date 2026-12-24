package com.pilot.kit.wire;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.Setter;

/**
 * JSON-RPC 2.0 标准错误对象（包含协议标准错误码与本仓约定的业务错误码）
 */
@Getter
@Setter
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RpcError {

    public static final int PARSE_ERROR = -32700; // JSON 语法解析失败
    public static final int INVALID_REQUEST = -32600; // 请求信封不合 JSON-RPC 2.0 规范
    public static final int METHOD_NOT_FOUND = -32601; // 请求的方法未注册
    public static final int INVALID_PARAMS = -32602; // 入参缺失、类型不对或校验失败
    public static final int INTERNAL_ERROR = -32603; // 服务端未预期内部错误
    public static final int CONFLICT = -32001; // 业务状态冲突（对应 IllegalStateException）
    public static final int FORBIDDEN = -32003; // 无权限或安全拒绝（对应 SecurityException）
    public static final int NOT_FOUND = -32004; // 目标资源不存在（对应 NoSuchElementException）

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
