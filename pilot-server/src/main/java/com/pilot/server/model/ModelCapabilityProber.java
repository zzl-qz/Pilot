package com.pilot.server.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.NativeToolRejectedException;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 服务端原生能力探测执行器：负责协议端点改写、有界 HTTP 探测请求发送以及结构化工具执行结果的核验。
 */
class ModelCapabilityProber {

    private static final int MAX_BODY_BYTES = 1_048_576; // 单次探测响应体上限（1MB）
    private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https"); // 允许探测的协议头
    private static final Pattern TRAILING_SLASHES = Pattern.compile("/+$"); // 端点末尾冗余斜杠
    private static final Pattern PROTOCOL_SUFFIX =
        Pattern.compile("/(?:chat/completions|responses|messages|models)$"); // 显式协议路径后缀

    private final HttpClient http; // 禁止重定向的探测 HTTP 客户端
    private final ObjectMapper mapper; // JSON 序列化与解析器
    private final Duration timeout; // 单次探测请求及完整响应体读取超时

    ModelCapabilityProber(HttpClient http, ObjectMapper mapper, Duration timeout) {
        this.http = Checks.isNotNull(http, "http 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.timeout = Checks.isNotNull(timeout, "timeout 不能为空");
    }

    /** 针对指定模型配置执行一轮协议与原生工具能力探测，不携带任何用户会话内容 */
    ProbeOutcome probe(ModelSettings.Snapshot target, String hint) throws Exception {
        URI base = URI.create(target.endpoint());
        if (base.getHost() == null || base.getUserInfo() != null || !ALLOWED_SCHEMES.contains(base.getScheme())) {
            return new ProbeOutcome(ModelCapabilityDiscovery.Report.UNKNOWN, "", Set.of(),
                "端点不适合自动验证，当前使用 Pilot 工具", 0, 0, 0);
        }

        // 1. 识别 Google Gemini GenerateContent 原生协议，直接确认
        String path = base.getPath() == null ? "" : base.getPath();
        if (ModelProtocols.GEMINI_GENERATE_CONTENT.equals(hint)
            || ModelProfile.HOST_GEMINI.equalsIgnoreCase(base.getHost()) || path.contains(":generateContent")
            || path.contains(":streamGenerateContent")) {
            return new ProbeOutcome(ModelCapabilityDiscovery.Report.VERIFIED, ModelProtocols.GEMINI_GENERATE_CONTENT,
                Set.of(), "已识别 Google Gemini GenerateContent 原生协议", 0, 0, 0);
        }

        // 2. 读取模型元数据并确定待探测协议顺序
        JsonNode metadata = metadata(target);
        List<String> protocols = resolveProtocolOrder(hint, path, metadata);

        // 3. 逐协议发送最小结构化工具调用请求，核验服务端真实执行能力
        ProbeStats stats = new ProbeStats();
        for (String protocol : protocols) {
            ProbeOutcome outcome = probeProtocol(target, metadata, protocol, stats);
            if (outcome != null) return outcome;
        }

        return new ProbeOutcome(
            stats.allRejected ? ModelCapabilityDiscovery.Report.UNSUPPORTED : ModelCapabilityDiscovery.Report.UNKNOWN,
            "", Set.of(),
            stats.allRejected ? "当前接口未接受已适配的原生工具，自动使用 Pilot 工具" : "接口未返回可验证的工具执行结果，自动使用 Pilot 工具",
            stats.requests, stats.input, stats.output);
    }

    /** 按当前协议逐项试用服务端工具，账号受限时不能就此认定模型不支持。 */
    private ProbeOutcome probeProtocol(ModelSettings.Snapshot target, JsonNode metadata, String protocol,
        ProbeStats stats) throws Exception {
        Set<NativeCapability> verified = EnumSet.noneOf(NativeCapability.class);
        List<NativeCapability> candidates = ModelProtocols.ANTHROPIC_MESSAGES.equals(protocol)
            ? List.of(NativeCapability.WEB_SEARCH, NativeCapability.WEB_FETCH)
            : List.of(NativeCapability.WEB_SEARCH);
        for (NativeCapability capability : candidates) {
            if (isWebSearchExplicitlyUnsupported(metadata, protocol, capability)) continue;
            HttpResponse<byte[]> response =
                send(target, protocol, buildProbePayload(target.model(), protocol, capability));
            stats.requests++;
            JsonNode body = read(response);
            int code = response.statusCode();
            if (isAbortStatus(code)) {
                return new ProbeOutcome(ModelCapabilityDiscovery.Report.UNKNOWN, "", Set.of(),
                    "服务端验证暂不可用或受账号限制，当前使用 Pilot 工具", stats.requests, stats.input, stats.output);
            }
            stats.input += body.path("usage").path("input_tokens").asLong(0);
            stats.output += body.path("usage").path("output_tokens").asLong(0);
            recordCapabilityResult(protocol, capability, code, body, verified, stats);
            // 没有该协议路由时无需再探测同一协议的另一个原生工具
            if (code == 404 || code == 405) break;
        }
        if (verified.isEmpty()) return null;
        return new ProbeOutcome(ModelCapabilityDiscovery.Report.VERIFIED, protocol, verified,
            "已通过结构化工具执行结果自动验证，优先使用服务端能力", stats.requests, stats.input, stats.output);
    }

    /** 请求成功还得看到工具真的执行了，才能把这项能力标成已验证。 */
    private static void recordCapabilityResult(String protocol, NativeCapability capability, int code, JsonNode body,
        Set<NativeCapability> verified, ProbeStats stats) {
        if (code >= 200 && code < 300) {
            stats.allRejected = false;
            if (executed(body, protocol, capability)) verified.add(capability);
            return;
        }
        if (!NativeToolRejectedException.rejected(code, body.toString())) stats.allRejected = false;
    }

    private static class ProbeStats {
        int requests;
        long input;
        long output;
        boolean allRejected = true;
    }

    /** 将配置端点改写为目标协议对应的实际路径，保留原有显式前缀与查询参数 */
    static URI endpoint(String value, String protocol) {
        URI original = URI.create(value);
        String rawPath = original.getRawPath();
        String path = rawPath == null ? "" : TRAILING_SLASHES.matcher(rawPath).replaceAll("");
        // 保留用户配置的路径前缀，只去掉已有的协议后缀。
        boolean explicitProtocol = PROTOCOL_SUFFIX.matcher(path).find();
        path = PROTOCOL_SUFFIX.matcher(path).replaceFirst("");
        if (ModelProtocols.ANTHROPIC_MESSAGES.equals(protocol) && path.endsWith("/anthropic") && !explicitProtocol) {
            path += "/v1";
        } else if (path.isEmpty() && !explicitProtocol) {
            path = "/v1";
        }
        // 换成要检查的接口路径，原地址带的查询串继续保留。
        String tail = switch (protocol) {
            case ModelProtocols.MODELS -> "models";
            case ModelProtocols.ANTHROPIC_MESSAGES -> "messages";
            case ModelProtocols.CHAT_COMPLETIONS -> "chat/completions";
            default -> "responses";
        };
        return URI.create(original.getScheme() + "://" + original.getRawAuthority() + path + "/" + tail
            + (original.getRawQuery() == null ? "" : "?" + original.getRawQuery()));
    }

    /** 校验探测响应中是否包含匹配的工具调用与结构化执行结果，排除纯文本伪装 */
    static boolean executed(JsonNode body, String protocol, NativeCapability capability) {
        if (ModelProtocols.OPENAI_RESPONSES.equals(protocol)) return openAiResponsesExecuted(body);
        String name = capability == NativeCapability.WEB_SEARCH ? "web_search" : "web_fetch";
        Set<String> calls = new HashSet<>();
        // 先记下服务端对指定工具发起过哪些调用，不能把别的工具结果也算进来。
        for (JsonNode block : body.path("content")) {
            if ("server_tool_use".equals(block.path("type").asString()) && name.equals(block.path("name").asString())
                && !block.path("id").asString().isBlank()) {
                calls.add(block.path("id").asString());
            }
        }
        // 再按调用编号对上结果，光有调用请求还不能证明工具可用。
        for (JsonNode block : body.path("content")) {
            if (!(name + "_tool_result").equals(block.path("type").asString())
                || !calls.contains(block.path("tool_use_id").asString())) {
                continue;
            }
            JsonNode result = block.path("content");
            if (capability == NativeCapability.WEB_SEARCH && result.isArray()) return true;
            if (capability == NativeCapability.WEB_FETCH
                && "web_fetch_result".equals(result.path("type").asString())) {
                return true;
            }
        }
        return false;
    }

    /** 回复整体出错时，即便中间带了搜索消息也不能记成验证成功。 */
    private static boolean openAiResponsesExecuted(JsonNode body) {
        if ("failed".equals(body.path("status").asString()) || body.hasNonNull("error")) return false;
        for (JsonNode item : body.path("output")) {
            if ("web_search_call".equals(item.path("type").asString())
                && "completed".equals(item.path("status").asString())) {
                return true;
            }
        }
        return false;
    }

    /** 指定了协议就只试这一种，自动选择时参考地址和服务声明的能力。 */
    private static List<String> resolveProtocolOrder(String hint, String path, JsonNode metadata) {
        if (!ModelProtocols.AUTO.equals(hint)) {
            return List.of(hint);
        }
        boolean messagesFirst = path.endsWith("/messages") || metadata.path("capabilities").has("server_tools");
        return messagesFirst ? List.of(ModelProtocols.ANTHROPIC_MESSAGES, ModelProtocols.OPENAI_RESPONSES)
            : List.of(ModelProtocols.OPENAI_RESPONSES, ModelProtocols.ANTHROPIC_MESSAGES);
    }

    /** 只有服务明确给出不支持的标记才据此排除搜索能力，字段缺失时还要继续判断。 */
    private static boolean isWebSearchExplicitlyUnsupported(JsonNode metadata, String protocol,
        NativeCapability capability) {
        if (capability != NativeCapability.WEB_SEARCH || !ModelProtocols.ANTHROPIC_MESSAGES.equals(protocol)) {
            return false;
        }
        JsonNode webSearch = metadata.path("capabilities").path("server_tools").path("web_search");
        return webSearch.has("supported") && !webSearch.path("supported").asBoolean();
    }

    private static boolean isAbortStatus(int code) {
        return code == 401 || code == 402 || code == 403 || code == 408 || code == 429 || code >= 500;
    }

    /** 只取目标模型的能力说明，没查到时留给实际调用判断。 */
    private JsonNode metadata(ModelSettings.Snapshot target) throws Exception {
        HttpResponse<byte[]> response = send(target, ModelProtocols.MODELS, null);
        JsonNode body = read(response);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            return mapper.createObjectNode();
        }
        JsonNode items = body.path("data").isArray() ? body.path("data") : body.path("models");
        for (JsonNode item : items) {
            if (target.model().equals(item.path("id").asString())) {
                return item;
            }
        }
        return mapper.createObjectNode();
    }

    /** 查模型列表用 GET，实际试用工具才发带内容的请求。 */
    private HttpResponse<byte[]> send(ModelSettings.Snapshot target, String protocol, Map<String, Object> body)
        throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint(target.endpoint(), protocol)).timeout(timeout)
            .header("Accept", "application/json");
        applyAuthHeaders(builder, target, protocol);
        builder.header("anthropic-version", "2023-06-01");
        if (body == null) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        }
        // 限制返回内容大小，超时或中断还要取消没结束的网络请求。
        var pending = http.sendAsync(builder.build(), ignored -> new LimitedBody());
        try {
            return pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException | TimeoutException failure) {
            pending.cancel(true);
            throw failure;
        }
    }

    /** 根据接口补齐认证头，没配置密钥时不传空凭据。 */
    private static void applyAuthHeaders(HttpRequest.Builder builder, ModelSettings.Snapshot target, String protocol) {
        if (!target.hasApiKey()) return;
        builder.header("Authorization", "Bearer " + target.apiKey());
        // 仅发送到同一用户配置站点，不跟随重定向、不使用元数据给出的第三方 URL
        if (ModelProtocols.ANTHROPIC_MESSAGES.equals(protocol) || ModelProtocols.MODELS.equals(protocol)) {
            builder.header("x-api-key", target.apiKey());
        }
    }

    private JsonNode read(HttpResponse<byte[]> response) {
        try {
            return mapper.readTree(new String(response.body(), StandardCharsets.UTF_8));
        } catch (RuntimeException ignored) {
            return mapper.createObjectNode();
        }
    }

    /** 用固定的公开示例做一次简短请求，不把用户的对话送去试工具。 */
    private static Map<String, Object> buildProbePayload(String model, String protocol, NativeCapability capability) {
        String prompt = capability == NativeCapability.WEB_SEARCH
            ? "Use web search once to find the IANA example domains page. Give its title and URL briefly."
            : "Use web fetch once to read https://example.com and give the page title briefly.";
        // 两种协议指定工具的方式不同，都要限制调用次数和回复长度。
        if (!ModelProtocols.ANTHROPIC_MESSAGES.equals(protocol)) {
            return Map.of("model", model, "input", prompt, "tools",
                List.of(Map.of("type", "web_search", "search_context_size", "low")), "tool_choice", "required",
                "max_output_tokens", 128, "max_tool_calls", 1, "store", false);
        }
        // Messages 需要同时给出工具名和对应的版本号。
        String name = capability == NativeCapability.WEB_SEARCH ? "web_search" : "web_fetch";
        String version = capability == NativeCapability.WEB_SEARCH ? "web_search_20250305" : "web_fetch_20250910";
        return Map.of("model", model, "messages", List.of(Map.of("role", "user", "content", prompt)), "tools",
            List.of(Map.of("type", version, "name", name, "max_uses", 1)), "tool_choice",
            Map.of("type", "tool", "name", name), "max_tokens", 128);
    }

    /** 单轮能力探测结果摘要，交由 ModelCapabilityDiscovery 补齐时间戳与 TTL 生成对外 Report */
    @Getter
    static class ProbeOutcome {

        private final String state; // 探测状态（verified/unsupported/unknown）
        private final String protocol; // 探测通过的协议名称
        private final Set<NativeCapability> capabilities; // 实测通过的服务端原生能力
        private final String message; // 面向界面的中文状态说明
        private final int probeRequests; // 本轮发出的探测请求次数
        private final long inputTokens; // 本轮探测消耗的输入 token 数
        private final long outputTokens; // 本轮探测消耗的输出 token 数

        ProbeOutcome(String state, String protocol, Set<NativeCapability> capabilities, String message,
            int probeRequests, long inputTokens, long outputTokens) {
            this.state = state;
            this.protocol = protocol;
            this.capabilities = Copies.set(capabilities);
            this.message = message;
            this.probeRequests = probeRequests;
            this.inputTokens = inputTokens;
            this.outputTokens = outputTokens;
        }
    }

    /** 在接收过程中限制响应体体积，防止慢速大流占满探测槽位 */
    private static class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {

        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray(); // 底层字节数组接收器
        private Flow.Subscription subscription; // 上游流订阅句柄
        private long received; // 已接收字节数

        @Override
        public CompletionStage<byte[]> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            delegate.onSubscribe(value);
        }

        /** 响应分批到达，按累计字节数判断是否超限。 */
        @Override
        public void onNext(List<ByteBuffer> buffers) {
            received += buffers.stream().mapToLong(ByteBuffer::remaining).sum();
            if (received > MAX_BODY_BYTES) {
                subscription.cancel();
                delegate.onError(new IllegalArgumentException("能力响应过大"));
            } else {
                delegate.onNext(buffers);
            }
        }

        @Override
        public void onError(Throwable failure) {
            delegate.onError(failure);
        }

        @Override
        public void onComplete() {
            delegate.onComplete();
        }
    }
}
