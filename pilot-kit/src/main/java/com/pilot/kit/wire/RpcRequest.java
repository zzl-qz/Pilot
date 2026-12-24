package com.pilot.kit.wire;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/**
 * JSON-RPC 2.0 请求信封
 */
@Getter
@Setter
public class RpcRequest {

    public static final String VERSION = "2.0"; // JSON-RPC 协议固定版本号

    private String jsonrpc; // 协议版本号，固定为 2.0
    private Object id; // 请求标识，为 null 表示通知类请求
    private String method; // 目标方法名
    private Map<String, Object> params = Map.of(); // 方法入参

    public RpcRequest() {
    }

    public RpcRequest(String jsonrpc, Object id, String method, Map<String, Object> params) {
        this.jsonrpc = jsonrpc;
        this.id = id;
        this.method = method;
        this.params = params == null ? Map.of() : params;
    }

    public static RpcRequest call(Object id, String method, Map<String, Object> params) {
        return new RpcRequest(VERSION, id, method, params == null ? Map.of() : params);
    }

    /**
     * 校验请求是否满足 JSON-RPC 2.0 基本要求（版本号为 2.0 且方法名非空）
     */
    @JsonIgnore
    public boolean isValidProtocol() {
        return VERSION.equals(jsonrpc) && method != null && !method.isBlank();
    }

    /**
     * 判断是不是单向通知请求（JSON-RPC 规范中不带 id 表示调用方不要求回包）
     */
    @JsonIgnore
    public boolean isNotification() {
        return id == null;
    }
}
