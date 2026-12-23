package com.pilot.kit.wire;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.Setter;

/**
 * JSON-RPC 2.0 响应信封
 */
@Getter
@Setter
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonAutoDetect(isGetterVisibility = JsonAutoDetect.Visibility.NONE)
public class RpcResponse {

    private String jsonrpc; // 协议版本号
    private Object id; // 对应请求标识
    private Object result; // 成功返回结果
    private RpcError error; // 失败错误对象

    public RpcResponse() {
    }

    public RpcResponse(String jsonrpc, Object id, Object result, RpcError error) {
        this.jsonrpc = jsonrpc;
        this.id = id;
        this.result = result;
        this.error = error;
    }

    public static RpcResponse ok(Object id, Object result) {
        return new RpcResponse(RpcRequest.VERSION, id, result, null);
    }

    public static RpcResponse fail(Object id, int code, String message) {
        return new RpcResponse(RpcRequest.VERSION, id, null, RpcError.of(code, message));
    }

    public static RpcResponse fail(Object id, RpcError error) {
        return new RpcResponse(RpcRequest.VERSION, id, null, error);
    }

    public boolean isError() {
        return error != null;
    }
}
