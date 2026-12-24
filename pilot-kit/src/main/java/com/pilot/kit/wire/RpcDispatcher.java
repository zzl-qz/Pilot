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
 * JSON-RPC 2.0 请求路由器：负责注册方法（支持原始 Map 或强类型 record）、解析单条或批量请求并路由执行，
 * 统一把常见 Java 异常翻译成标准错误码，并默认内置 rpc.discover 方法表自省接口
 */
public class RpcDispatcher {

    /** 接收原始 Map 参数的 RPC 处理回调 */
    @FunctionalInterface
    public interface RawHandler {
        Object handle(Map<String, Object> params);
    }

    /** 接收已绑定强类型 record 参数的 RPC 处理回调 */
    @FunctionalInterface
    public interface TypedHandler<P> {
        Object handle(P params);
    }

    /** 单条已注册方法的元信息和实际调用入口 */
    @Getter
    private static class RegisteredMethod {
        private final String method; // RPC 方法名
        private final String description; // 方法说明（用于 rpc.discover 展示）
        private final Map<String, Object> paramsSchema; // 入参 JSON Schema
        private final RawHandler invoker; // 实际执行器

        RegisteredMethod(String method, String description, Map<String, Object> paramsSchema, RawHandler invoker) {
            this.method = method;
            this.description = description;
            this.paramsSchema = paramsSchema;
            this.invoker = invoker;
        }
    }

    private final Map<String, RegisteredMethod> handlers = new ConcurrentHashMap<>(); // 方法名 -> 注册条目

    /**
     * 创建路由器并自动注册内置的 rpc.discover 自省接口，方便调用方查询当前有哪些方法可用
     */
    public RpcDispatcher() {
        register("rpc.discover", "列出当前服务端已注册的全部 JSON-RPC 方法及参数 Schema",
                Map.of("type", "object", "properties", Map.of()), ignored -> describeMethods());
    }

    /**
     * 注册原始 Map 参数的处理方法；未提供 paramsSchema 时兜底成空对象 Schema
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
     * 注册强类型 record 参数的处理方法：自动用 SchemaGen 生成入参 Schema，调用时先走 ArgsBinder 绑定再执行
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
     * 按方法名字典序导出所有已注册方法的说明和参数 Schema，保证 rpc.discover 输出顺序稳定
     */
    public Map<String, Object> describeMethods() {
        // 先排好序再按顺序塞进 LinkedHashMap，避免 ConcurrentHashMap 遍历顺序飘忽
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
     * 分发单条已解析好的 JSON-RPC 请求：校验协议头 -> 查方法 -> 执行并把各类异常映射成标准错误码
     */
    public RpcResponse dispatch(RpcRequest request) {
        // 1. 核对 jsonrpc="2.0" 和非空 method，不合规直接回 INVALID_REQUEST
        if (request == null || !request.isValidProtocol()) {
            Object requestId = request == null ? null : request.getId();
            return RpcResponse.fail(requestId, RpcError.INVALID_REQUEST,
                    "无效的 JSON-RPC 2.0 请求：需提供 jsonrpc=\"2.0\" 与非空 method");
        }

        // 2. 按方法名找处理器，找不到回 METHOD_NOT_FOUND
        RegisteredMethod registered = handlers.get(request.getMethod());
        if (registered == null) {
            return RpcResponse.fail(request.getId(), RpcError.METHOD_NOT_FOUND, "未知方法：" + request.getMethod());
        }

        // 3. 调用实际处理器，把常见业务异常翻成受控错误码；未预料异常统一回通用文案，不对外泄内部堆栈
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
     * 解析原始 JSON 文本并分发执行：支持单条请求对象或批量请求数组，返回 RpcResponse、List<RpcResponse> 或 null（通知成功时）
     */
    public Object dispatchJson(ObjectMapper mapper, String rawJson) {
        // 1. 拦截空请求体并解析 JSON 语法，语法有错回 PARSE_ERROR
        if (rawJson == null || rawJson.isBlank()) {
            return RpcResponse.fail(null, RpcError.PARSE_ERROR, "请求体不能为空");
        }

        JsonNode root;
        try {
            root = mapper.readTree(rawJson);
        } catch (RuntimeException e) {
            return RpcResponse.fail(null, RpcError.PARSE_ERROR, "JSON 解析失败");
        }

        // 2. 顶层必须是对象或数组，数组走批量分发，对象走单条分发
        if (root == null || (!root.isObject() && !root.isArray())) {
            return RpcResponse.fail(null, RpcError.INVALID_REQUEST, "JSON-RPC 请求必须为对象或数组");
        }

        if (root.isArray()) return dispatchBatch(mapper, root);
        return dispatchNode(mapper, root);
    }

    /**
     * 逐条执行批量请求数组；空数组按规范回 INVALID_REQUEST，通知类请求成功时返回 null 不放进结果列表
     */
    private Object dispatchBatch(ObjectMapper mapper, JsonNode arrayNode) {
        if (arrayNode.isEmpty()) {
            return RpcResponse.fail(null, RpcError.INVALID_REQUEST, "批量请求数组不能为空");
        }
        List<RpcResponse> responses = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            RpcResponse res = dispatchNode(mapper, item);
            if (res == null) continue;
            responses.add(res);
        }
        return responses;
    }

    /**
     * 把单条 JSON 节点拆成 RpcRequest 并分发；如果是没带 id 的通知且执行成功，按 JSON-RPC 规范返回 null 不回包
     */
    private RpcResponse dispatchNode(ObjectMapper mapper, JsonNode node) {
        // 1. 先检查条目必须是 JSON 对象，再提取版本、id 和方法名
        if (node == null || !node.isObject()) {
            return RpcResponse.fail(null, RpcError.INVALID_REQUEST, "JSON-RPC 请求条目必须为对象");
        }

        String version = node.path("jsonrpc").asString("");
        Object id = extractId(node.get("id"));
        String method = node.path("method").asString("");

        // 2. 校验并把 params 节点转换成保序 Map（只接受对象或省略/null）
        JsonNode paramsNode = node.get("params");
        if (paramsNode != null && !paramsNode.isNull() && !paramsNode.isObject()) {
            return RpcResponse.fail(id, RpcError.INVALID_PARAMS, "params 必须为 JSON 对象");
        }

        Map<String, Object> params = (paramsNode == null || paramsNode.isNull())
                ? Map.of()
                : mapper.convertValue(paramsNode,
                        mapper.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));

        // 3. 路由执行；无 id 的通知请求成功时静默返回 null，出错仍返回错误响应方便排查
        RpcRequest request = new RpcRequest(version, id, method, params);
        RpcResponse response = dispatch(request);
        return request.isNotification() && !response.isError() ? null : response;
    }

    /**
     * 提取请求 id 并尽量保留原始字符串或整数类型，避免响应里的 id 类型跟请求对不上
     */
    private static Object extractId(JsonNode idNode) {
        if (idNode == null || idNode.isNull() || idNode.isMissingNode()) return null;
        if (idNode.isString()) return idNode.asString();
        if (idNode.isIntegralNumber()) return idNode.asLong();
        return idNode.toString();
    }
}
