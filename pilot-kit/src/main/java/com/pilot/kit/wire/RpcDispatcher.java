package com.pilot.kit.wire;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import com.pilot.kit.schema.SchemaGen;
import com.pilot.kit.tool.ArgsBinder;
import com.pilot.kit.tool.ArgsBindingException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 零 Spring 依赖的 JSON-RPC 2.0 分发器（P5）：
 * 支持强类型 record 参数自动绑定与 Schema 自省（{@code rpc.discover}），并支持单条与批量调用。
 */
public final class RpcDispatcher {
    private record Handler(String method, String description, Map<String, Object> paramsSchema,
        Function<Map<String, Object>, Object> invoker) {
    }

    private final Map<String, Handler> handlers = new ConcurrentHashMap<>();

    public RpcDispatcher() {
        register("rpc.discover", "列出当前服务端已注册的全部 JSON-RPC 方法及参数 Schema",
            Map.of("type", "object", "properties", Map.of()), ignored -> describeMethods());
    }

    /** 注册原始 Map 参数处理方法。 */
    public RpcDispatcher register(String method, String description, Map<String, Object> paramsSchema,
        Function<Map<String, Object>, Object> handler) {
        Objects.requireNonNull(method, "method must not be null");
        Objects.requireNonNull(handler, "handler must not be null");
        handlers.put(method, new Handler(method, description == null ? "" : description,
            paramsSchema == null ? Map.of("type", "object", "properties", Map.of()) : paramsSchema, handler));
        return this;
    }

    /** 注册强类型 Java record 参数处理方法，自动绑定参数并生成 JSON Schema。 */
    public <P> RpcDispatcher register(String method, String description, Class<P> paramsType,
        Function<P, Object> handler) {
        Objects.requireNonNull(paramsType, "paramsType must not be null");
        Objects.requireNonNull(handler, "handler must not be null");
        Map<String, Object> schema = SchemaGen.of(paramsType);
        return register(method, description, schema, raw -> handler.apply(ArgsBinder.bind(paramsType, raw)));
    }

    public Set<String> methods() {
        return Collections.unmodifiableSet(handlers.keySet());
    }

    /** 导出全部已注册方法名、说明及参数 Schema，按方法名排序保证输出稳定。 */
    public Map<String, Object> describeMethods() {
        List<String> sorted = new ArrayList<>(handlers.keySet());
        Collections.sort(sorted);
        Map<String, Object> out = new LinkedHashMap<>();
        for (String name : sorted) {
            Handler handler = handlers.get(name);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("description", handler.description());
            entry.put("params", handler.paramsSchema());
            out.put(name, entry);
        }
        return out;
    }

    /** 分发单条已解析的 {@link RpcRequest}。 */
    public RpcResponse dispatch(RpcRequest request) {
        if (request == null || !request.isValidProtocol()) {
            return RpcResponse.fail(request == null ? null : request.id(), RpcError.INVALID_REQUEST,
                "无效的 JSON-RPC 2.0 请求：需提供 jsonrpc=\"2.0\" 与非空 method");
        }
        Handler handler = handlers.get(request.method());
        if (handler == null) {
            return RpcResponse.fail(request.id(), RpcError.METHOD_NOT_FOUND, "未知方法：" + request.method());
        }
        try {
            Object result = handler.invoker().apply(request.params());
            return RpcResponse.ok(request.id(), result);
        } catch (ArgsBindingException | IllegalArgumentException e) {
            return RpcResponse.fail(request.id(), RpcError.INVALID_PARAMS, e.getMessage());
        } catch (NoSuchElementException e) {
            return RpcResponse.fail(request.id(), RpcError.NOT_FOUND, e.getMessage());
        } catch (IllegalStateException e) {
            return RpcResponse.fail(request.id(), RpcError.CONFLICT, e.getMessage());
        } catch (SecurityException e) {
            return RpcResponse.fail(request.id(), RpcError.FORBIDDEN, e.getMessage());
        } catch (RuntimeException e) {
            return RpcResponse.fail(request.id(), RpcError.INTERNAL_ERROR, "服务端内部错误");
        }
    }

    /** 解析原始 JSON 字符串并分发（支持单条对象或 JSON-RPC 2.0 批量数组）。 */
    public Object dispatchJson(ObjectMapper mapper, String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return RpcResponse.fail(null, RpcError.PARSE_ERROR, "请求体不能为空");
        }
        JsonNode root;
        try {
            root = mapper.readTree(rawJson);
        } catch (RuntimeException e) {
            return RpcResponse.fail(null, RpcError.PARSE_ERROR, "JSON 解析失败");
        }
        if (root == null || (!root.isObject() && !root.isArray())) {
            return RpcResponse.fail(null, RpcError.INVALID_REQUEST, "JSON-RPC 请求必须为对象或数组");
        }
        if (root.isArray()) {
            if (root.isEmpty()) {
                return RpcResponse.fail(null, RpcError.INVALID_REQUEST, "批量请求数组不能为空");
            }
            List<RpcResponse> responses = new ArrayList<>();
            for (JsonNode item : root) {
                RpcResponse res = dispatchNode(mapper, item);
                if (res != null) {
                    responses.add(res);
                }
            }
            return responses;
        }
        return dispatchNode(mapper, root);
    }

    private RpcResponse dispatchNode(ObjectMapper mapper, JsonNode node) {
        if (node == null || !node.isObject()) {
            return RpcResponse.fail(null, RpcError.INVALID_REQUEST, "JSON-RPC 请求条目必须为对象");
        }
        String version = node.path("jsonrpc").asString("");
        Object id = extractId(node.get("id"));
        String method = node.path("method").asString("");
        JsonNode paramsNode = node.get("params");
        if (paramsNode != null && !paramsNode.isNull() && !paramsNode.isObject()) {
            return RpcResponse.fail(id, RpcError.INVALID_PARAMS, "params 必须为 JSON 对象");
        }
        Map<String, Object> params =
            paramsNode == null || paramsNode.isNull() ? Map.of() : mapper.convertValue(paramsNode,
                mapper.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));
        RpcRequest request = new RpcRequest(version, id, method, params);
        RpcResponse response = dispatch(request);
        return request.isNotification() && !response.isError() ? null : response;
    }

    private static Object extractId(JsonNode idNode) {
        if (idNode == null || idNode.isNull() || idNode.isMissingNode()) {
            return null;
        }
        if (idNode.isString()) {
            return idNode.asString();
        }
        if (idNode.isIntegralNumber()) {
            return idNode.asLong();
        }
        return idNode.toString();
    }
}
