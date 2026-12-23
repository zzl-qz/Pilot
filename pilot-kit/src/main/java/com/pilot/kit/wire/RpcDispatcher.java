package com.pilot.kit.wire;

import com.pilot.kit.schema.SchemaGen;
import com.pilot.kit.tool.ArgsBinder;
import com.pilot.kit.tool.ArgsBindingException;
import com.pilot.kit.util.Checks;
import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * JSON-RPC 2.0 请求分发器（支持强类型参数绑定、方法表自省与批量调用）
 */
public class RpcDispatcher {

    @FunctionalInterface
    public interface RawHandler {
        Object handle(Map<String, Object> params);
    }

    @FunctionalInterface
    public interface TypedHandler<P> {
        Object handle(P params);
    }

    @Getter
    private static class RegisteredMethod {
        private final String method;
        private final String description;
        private final Map<String, Object> paramsSchema;
        private final RawHandler invoker;

        RegisteredMethod(String method, String description, Map<String, Object> paramsSchema, RawHandler invoker) {
            this.method = method;
            this.description = description;
            this.paramsSchema = paramsSchema;
            this.invoker = invoker;
        }
    }

    private final Map<String, RegisteredMethod> handlers = new ConcurrentHashMap<>();

    public RpcDispatcher() {
        register("rpc.discover", "列出当前服务端已注册的全部 JSON-RPC 方法及参数 Schema",
                Map.of("type", "object", "properties", Map.of()), ignored -> describeMethods());
    }

    /**
     * 注册原始 Map 参数处理方法
     */
    public RpcDispatcher register(String method, String description, Map<String, Object> paramsSchema,
                                  RawHandler handler) {
        Checks.isNotNull(method, "method 不能为空");
        Checks.isNotNull(handler, "handler 不能为空");

        String safeDesc = description == null ? "" : description;
        Map<String, Object> safeSchema = paramsSchema == null
                ? Map.of("type", "object", "properties", Map.of())
                : paramsSchema;
        handlers.put(method, new RegisteredMethod(method, safeDesc, safeSchema, handler));
        return this;
    }

    /**
     * 注册强类型参数处理方法，自动绑定入参并生成 JSON Schema
     */
    public <P> RpcDispatcher register(String method, String description, Class<P> paramsType,
                                      TypedHandler<P> handler) {
        Checks.isNotNull(paramsType, "paramsType 不能为空");
        Checks.isNotNull(handler, "handler 不能为空");

        Map<String, Object> schema = SchemaGen.of(paramsType);
        return register(method, description, schema, raw -> handler.handle(ArgsBinder.bind(paramsType, raw)));
    }

    public Set<String> methods() {
        return Collections.unmodifiableSet(handlers.keySet());
    }

    /**
     * 导出全部已注册方法名、说明及参数 Schema（按方法名排序保证输出稳定）
     */
    public Map<String, Object> describeMethods() {
        List<String> sortedNames = new ArrayList<>(handlers.keySet());
        Collections.sort(sortedNames);

        Map<String, Object> out = new LinkedHashMap<>();
        for (String name : sortedNames) {
            RegisteredMethod registered = handlers.get(name);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("description", registered.getDescription());
            entry.put("params", registered.getParamsSchema());
            out.put(name, entry);
        }
        return out;
    }

    /**
     * 分发单条已解析的 JSON-RPC 请求
     */
    public RpcResponse dispatch(RpcRequest request) {
        if (request == null || !request.isValidProtocol()) {
            Object requestId = request == null ? null : request.getId();
            return RpcResponse.fail(requestId, RpcError.INVALID_REQUEST,
                    "无效的 JSON-RPC 2.0 请求：需提供 jsonrpc=\"2.0\" 与非空 method");
        }

        RegisteredMethod registered = handlers.get(request.getMethod());
        if (registered == null) {
            return RpcResponse.fail(request.getId(), RpcError.METHOD_NOT_FOUND, "未知方法：" + request.getMethod());
        }

        try {
            Object result = registered.getInvoker().handle(request.getParams());
            return RpcResponse.ok(request.getId(), result);
        } catch (ArgsBindingException | IllegalArgumentException e) {
            return RpcResponse.fail(request.getId(), RpcError.INVALID_PARAMS, e.getMessage());
        } catch (NoSuchElementException e) {
            return RpcResponse.fail(request.getId(), RpcError.NOT_FOUND, e.getMessage());
        } catch (IllegalStateException e) {
            return RpcResponse.fail(request.getId(), RpcError.CONFLICT, e.getMessage());
        } catch (SecurityException e) {
            return RpcResponse.fail(request.getId(), RpcError.FORBIDDEN, e.getMessage());
        } catch (RuntimeException e) {
            return RpcResponse.fail(request.getId(), RpcError.INTERNAL_ERROR, "服务端内部错误");
        }
    }

    /**
     * 解析原始 JSON 字符串并分发（支持单条对象或批量数组）
     */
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
            return dispatchBatch(mapper, root);
        }
        return dispatchNode(mapper, root);
    }

    private Object dispatchBatch(ObjectMapper mapper, JsonNode arrayNode) {
        if (arrayNode.isEmpty()) {
            return RpcResponse.fail(null, RpcError.INVALID_REQUEST, "批量请求数组不能为空");
        }
        List<RpcResponse> responses = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            RpcResponse res = dispatchNode(mapper, item);
            if (res != null) {
                responses.add(res);
            }
        }
        return responses;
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

        Map<String, Object> params = (paramsNode == null || paramsNode.isNull())
                ? Map.of()
                : mapper.convertValue(paramsNode,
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
