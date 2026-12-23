package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.pilot.kit.provider.model.WireMessage;
import com.pilot.kit.provider.model.WireRequest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class OutboundDlpGateTest {
    private static final URI REMOTE_OPENAI = URI.create("https://api.openai.com/v1/chat/completions");
    private static final URI REMOTE_ANTHROPIC = URI.create("https://api.anthropic.com/v1/messages");
    private static final URI REMOTE_GEMINI =
        URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:generateContent");
    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void resetMode() {
        OutboundDlpGate.setModeOverride(null);
        System.clearProperty(OutboundDlpGate.PROP_MODE);
    }

    @Test
    void bypassesLoopbackEndpointsEvenInBlockMode() {
        Map<String, Object> body = Map.of("model", "qwen", "messages",
            List.of(Map.of("role", "user", "content", "AK=LTAI5tAbCdEfGhIjKlMnOpQr key=sk-proj-1234567890abcdef")));

        for (String uri : List.of("http://127.0.0.1:11434/v1/chat/completions", "http://localhost:8080/v1/messages",
            "http://[::1]:11434/v1/chat/completions", "http://127.0.0.2:9000/v1",
            "http://ollama.localhost:11434/v1/chat/completions")) {
            URI endpoint = URI.create(uri);
            assertTrue(OutboundDlpGate.isLoopbackEndpoint(endpoint), uri);
            OutboundDlpGate.GateResult result = OutboundDlpGate.evaluate(endpoint, body, OutboundDlpGate.Mode.BLOCK);
            assertFalse(result.triggered(), "回环端点必须零干扰放行: " + uri);
            assertSame(body, result.payload());
        }
        assertFalse(OutboundDlpGate.isLoopbackEndpoint(REMOTE_OPENAI));
        assertFalse(OutboundDlpGate.isLoopbackEndpoint(URI.create("https://127.0.0.1.evil.test/v1")));
    }

    @Test
    void redactsSecretsDeterministicallyWhilePreservingValidJsonAndFrozenSystemPrefix() throws Exception {
        String frozenSystem = "System prompt example: sk-frozen-example-1234567890";
        String userText = """
            阿里云: LTAI5tAbCdEfGhIjKlMnOpQr
            腾讯云: AKIDz8krbsJ5yKBZQpn74WFkmLPx3EXAMPLE
            飞书: https://open.feishu.cn/open-apis/bot/v2/hook/9f8e7d6c-5b4a-3210-fedc-ba9876543210
            钉钉: https://oapi.dingtalk.com/robot/send?access_token=dingtok1234567890
            企微: https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=693axxx6-7aoc-4bc4-97a0-0ec2sifa5aaa
            DB_PASSWORD="SuperSecretPass_2026!"
            commit=95b316e54a1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e
            uuid=550e8400-e29b-41d4-a716-446655440000
            """;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", "gpt-5");
        body.put("tools", List.of(Map.of("type", "function", "function",
            Map.of("name", "read_file", "description", "example sk-tool-doc-1234567890"))));
        body.put("messages",
            List.of(Map.of("role", "system", "content", frozenSystem), Map.of("role", "user", "content", userText),
                Map.of("role", "assistant", "content", "ok", "signature", "sk-opaque-signature-1234567890")));

        OutboundDlpGate.GateResult first = OutboundDlpGate.evaluate(REMOTE_OPENAI, body, OutboundDlpGate.Mode.REDACT);
        OutboundDlpGate.GateResult second = OutboundDlpGate.evaluate(REMOTE_OPENAI, body, OutboundDlpGate.Mode.REDACT);

        assertTrue(first.triggered());
        assertTrue(first.hitCount() >= 6);
        String json1 = mapper.writeValueAsString(first.payload());
        String json2 = mapper.writeValueAsString(second.payload());
        assertEquals(json1, json2, "出站脱敏占位符必须完全确定性");

        // JSON 结构必须保持合法可解析
        JsonNode root = mapper.readTree(json1);
        assertEquals(frozenSystem, root.path("messages").path(0).path("content").asString(),
            "首条冻结 system 指令块不得被篡改（ADR-108 KV-Cache 前缀稳定性）");
        assertEquals("example sk-tool-doc-1234567890",
            root.path("tools").path(0).path("function").path("description").asString(), "冻结 tools 定义前缀不得被篡改");
        assertEquals("sk-opaque-signature-1234567890", root.path("messages").path(2).path("signature").asString(),
            "不透明回放 signature 不得被篡改");

        String cleanedUser = root.path("messages").path(1).path("content").asString();
        for (String leaked : List.of("LTAI5tAbCdEfGhIjKlMnOpQr", "AKIDz8krbsJ5yKBZQpn74WFkmLPx3EXAMPLE",
            "9f8e7d6c-5b4a-3210-fedc-ba9876543210", "dingtok1234567890", "693axxx6-7aoc-4bc4-97a0-0ec2sifa5aaa",
            "SuperSecretPass_2026!")) {
            assertFalse(cleanedUser.contains(leaked), "脱敏后不得保留明文凭据 " + leaked + "：\n" + cleanedUser);
        }
        assertTrue(cleanedUser.contains("95b316e54a1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e"), "Git SHA 不得误杀");
        assertTrue(cleanedUser.contains("550e8400-e29b-41d4-a716-446655440000"), "UUID 不得误杀");

        // 调用方原始请求体 Map 不得被原地修改
        assertTrue(mapper.writeValueAsString(body).contains("LTAI5tAbCdEfGhIjKlMnOpQr"));
    }

    @Test
    void anthropicTopLevelSystemIsPreservedWhileToolResultIsRedacted() throws Exception {
        Map<String, Object> body = Map.of("model", "claude-sonnet", "system",
            List.of(Map.of("type", "text", "text", "frozen system sk-frozen-1234567890")), "messages",
            List.of(Map.of("role", "user", "content", List.of(Map.of("type", "tool_result", "content",
                "output contains ghp_1234567890abcdef and -----BEGIN RSA PRIVATE KEY-----\nabc\n-----END RSA PRIVATE KEY-----")))));

        OutboundDlpGate.GateResult result =
            OutboundDlpGate.evaluate(REMOTE_ANTHROPIC, body, OutboundDlpGate.Mode.REDACT);
        assertTrue(result.triggered());
        JsonNode root = mapper.readTree(mapper.writeValueAsString(result.payload()));
        assertEquals("frozen system sk-frozen-1234567890", root.path("system").path(0).path("text").asString());
        String toolOut = root.path("messages").path(0).path("content").path(0).path("content").asString();
        assertFalse(toolOut.contains("ghp_1234567890abcdef"), toolOut);
        assertTrue(toolOut.contains("[REDACTED_PRIVATE_KEY]"), toolOut);
    }

    @Test
    void preservesAnthropicSignedThinkingBlockWithoutBreakingSignatureInMapAndJsonNode() throws Exception {
        String rawThinking =
            "Reviewing Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc123def456 and sk-thinking-12345678";
        String signature = "EqQBCgIYAhIMsignatureOpaque123";
        Map<String, Object> thinkingOnly =
            Map.of("model", "claude-sonnet", "messages", List.of(Map.of("role", "assistant", "content",
                List.of(Map.of("type", "thinking", "thinking", rawThinking, "signature", signature)))));

        OutboundDlpGate.GateResult mapRedact =
            OutboundDlpGate.evaluate(REMOTE_ANTHROPIC, thinkingOnly, OutboundDlpGate.Mode.REDACT);
        assertFalse(mapRedact.triggered(), "签名 thinking 块内容不得触发脱敏以防破坏 Anthropic 签名校验");
        assertSame(thinkingOnly, mapRedact.payload());
        OutboundDlpGate.GateResult mapBlock =
            OutboundDlpGate.evaluate(REMOTE_ANTHROPIC, thinkingOnly, OutboundDlpGate.Mode.BLOCK);
        assertFalse(mapBlock.triggered(), "block 模式下签名 thinking 块也不得被误判阻断");

        JsonNode jsonPayload = mapper.readTree("""
            {
              "model": "claude-sonnet",
              "messages": [
                {
                  "role": "assistant",
                  "content": [
                    {
                      "type": "thinking",
                      "thinking": "Authorization: Basic dXNlcjpwYXNz and sk-thinking-99999999",
                      "signature": "sig_json_opaque_456"
                    },
                    {
                      "type": "text",
                      "text": "visible secret sk-visible-88888888"
                    }
                  ]
                }
              ]
            }
            """);
        OutboundDlpGate.GateResult jsonRedact =
            OutboundDlpGate.evaluate(REMOTE_ANTHROPIC, jsonPayload, OutboundDlpGate.Mode.REDACT);
        assertTrue(jsonRedact.triggered());
        JsonNode cleaned = (JsonNode)jsonRedact.payload();
        JsonNode content = cleaned.path("messages").path(0).path("content");
        assertEquals("Authorization: Basic dXNlcjpwYXNz and sk-thinking-99999999",
            content.path(0).path("thinking").asString(), "JsonNode 中的签名 thinking 文本必须保持原样");
        assertEquals("sig_json_opaque_456", content.path(0).path("signature").asString());
        assertFalse(content.path(1).path("text").asString().contains("sk-visible-88888888"),
            "同消息中非 thinking 的可见文本仍应正常脱敏");
    }

    @Test
    void blockModeThrowsClearExceptionWithoutLeakingSecretAndOffModePassesThrough() {
        String secret = "sk-live-super-secret-99999999";
        Map<String, Object> body =
            Map.of("model", "gpt-5", "messages", List.of(Map.of("role", "user", "content", "token=" + secret)));

        ModelClientException blocked = assertThrows(ModelClientException.class,
            () -> OutboundDlpGate.evaluate(REMOTE_OPENAI, body, OutboundDlpGate.Mode.BLOCK));
        assertEquals(ModelFailureKind.PERMANENT, blocked.kind());
        assertTrue(blocked.getMessage().contains("出站 DLP 门禁已阻断"), blocked.getMessage());
        assertFalse(blocked.getMessage().contains(secret), "异常信息绝不得回显明文密钥");

        OutboundDlpGate.GateResult off = OutboundDlpGate.evaluate(REMOTE_OPENAI, body, OutboundDlpGate.Mode.OFF);
        assertFalse(off.triggered());
        assertSame(body, off.payload());
    }

    @Test
    void modelHttpJsonPostAppliesGateAndRespectsConfiguredMode() throws Exception {
        String secret = "LTAI5tAbCdEfGhIjKlMnOpQr";
        Map<String, Object> body =
            Map.of("model", "demo", "messages", List.of(Map.of("role", "user", "content", "use key " + secret)));

        // 默认 redact 模式脱敏远端请求
        System.setProperty(OutboundDlpGate.PROP_MODE, "redact");
        HttpRequest redactedReq = ModelHttp.jsonPost(REMOTE_OPENAI, Duration.ofSeconds(5), mapper, body).build();
        String redactedJson = readBody(redactedReq);
        mapper.readTree(redactedJson);
        assertFalse(redactedJson.contains(secret), redactedJson);
        assertTrue(redactedJson.contains("***"), redactedJson);

        // block 模式直接阻断远端请求
        System.setProperty(OutboundDlpGate.PROP_MODE, "block");
        assertThrows(ModelClientException.class,
            () -> ModelHttp.jsonPost(REMOTE_OPENAI, Duration.ofSeconds(5), mapper, body));

        // 本机回环服务在 block 模式下仍放行
        HttpRequest localReq = ModelHttp
            .jsonPost(URI.create("http://127.0.0.1:11434/v1/chat/completions"), Duration.ofSeconds(5), mapper, body)
            .build();
        assertTrue(readBody(localReq).contains(secret));

        // 非法配置按 fail-closed 回落 redact
        assertEquals(OutboundDlpGate.Mode.REDACT, OutboundDlpGate.parseMode("unknown-mode"));
        assertEquals(OutboundDlpGate.Mode.OFF, OutboundDlpGate.parseMode("off"));
    }

    @Test
    void guardsWireRequestForGeminiWhileKeepingLeadingSystemPrompt() {
        String secret = "AKIDz8krbsJ5yKBZQpn74WFkmLPx3EXAMPLE";
        WireRequest req = new WireRequest("gemini-2.5-pro",
            List.of(
                new WireMessage("system", "frozen system sk-keep-1234567890", List.of(), "", "", List.of()),
                new WireMessage("user", "credential " + secret, List.of(), "", "", List.of())),
            List.of(), Duration.ofSeconds(10), Duration.ofSeconds(10), Map.of());

        WireRequest redacted = OutboundDlpGate.guardWireRequest(REMOTE_GEMINI, req, OutboundDlpGate.Mode.REDACT);
        assertEquals("frozen system sk-keep-1234567890", redacted.getMessages().get(0).getContent());
        assertFalse(redacted.getMessages().get(1).getContent().contains(secret));
        assertTrue(redacted.getMessages().get(1).getContent().contains("***"));

        assertThrows(ModelClientException.class,
            () -> OutboundDlpGate.guardWireRequest(REMOTE_GEMINI, req, OutboundDlpGate.Mode.BLOCK));
        assertSame(req, OutboundDlpGate.guardWireRequest(URI.create("http://localhost:8080/v1beta"), req,
            OutboundDlpGate.Mode.BLOCK));
    }

    @Test
    void doesNotFalsePositiveOnBenignAuthTestFixturesWhileStillRedactingRealBearerSecrets() {
        String javaTestCode = """
            // AuthFilterAsyncCleanupTest.java
            mockMvc.perform(get("/api/srm/me").header("Authorization", "Bearer sso-secret-token"))
                .andExpect(status().isOk());
            HttpHeaders headers = new HttpHeaders();
            headers.set("Authorization", "Bearer test-token");
            headers.set("Authorization", "Bearer mock-jwt-123");
            // Authorization: Bearer sso-secret-token
            // Authorization: Bearer valid-jwt-token
            """;
        Map<String, Object> benignBody =
            Map.of("model", "gpt-5", "messages", List.of(Map.of("role", "user", "content", javaTestCode)));

        OutboundDlpGate.GateResult benignResult =
            OutboundDlpGate.evaluate(REMOTE_OPENAI, benignBody, OutboundDlpGate.Mode.REDACT);
        assertFalse(benignResult.triggered(), "良性鉴权测试夹具不得触发出站 DLP 误报: " + benignResult);
        assertEquals(0, benignResult.hitCount());
        assertSame(benignBody, benignResult.payload());

        String realBearer = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.realSig9876543210";
        String realOpaque = "9f8e7d6c5b4a3210fedcba98";
        Map<String, Object> secretBody = Map.of("model", "gpt-5", "messages", List.of(Map.of("role", "user", "content",
            "Authorization: Bearer " + realBearer + "\nAuthorization: Bearer " + realOpaque)));
        OutboundDlpGate.GateResult secretResult =
            OutboundDlpGate.evaluate(REMOTE_OPENAI, secretBody, OutboundDlpGate.Mode.REDACT);
        assertTrue(secretResult.triggered());
        assertEquals(2, secretResult.hitCount());
        assertTrue(secretResult.categories().contains("auth_header"));
        String serialized = secretResult.payload().toString();
        assertFalse(serialized.contains(realBearer), serialized);
        assertFalse(serialized.contains(realOpaque), serialized);
    }

    private static String readBody(HttpRequest request) throws Exception {
        HttpRequest.BodyPublisher publisher = request.bodyPublisher().orElseThrow();
        CompletableFuture<String> future = new CompletableFuture<>();
        List<byte[]> chunks = new ArrayList<>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                chunks.add(bytes);
            }

            @Override
            public void onError(Throwable throwable) {
                future.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                int total = chunks.stream().mapToInt(b -> b.length).sum();
                byte[] merged = new byte[total];
                int pos = 0;
                for (byte[] chunk : chunks) {
                    System.arraycopy(chunk, 0, merged, pos, chunk.length);
                    pos += chunk.length;
                }
                future.complete(new String(merged, StandardCharsets.UTF_8));
            }
        });
        return future.get();
    }
}
