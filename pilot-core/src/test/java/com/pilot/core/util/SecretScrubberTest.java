package com.pilot.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.model.diagnostics.ModelRequestDumper;
import com.pilot.core.model.diagnostics.ModelRequestScope;

import tools.jackson.databind.ObjectMapper;

class SecretScrubberTest {
    @Test
    void scrubsCommonTokensPrivateKeysAndEmbeddedUrlCredentials() {
        String raw = """
            Authorization: Bearer tok_abcdef1234567890
            Authorization: Basic dXNlcjpzZWNyZXQ=
            {"apiKey": "sk-proj-1234567890abcdef", "token": "ghp_1234567890abcdef"}
            aws=AKIAIOSFODNN7EXAMPLE google=AIzaSyA1234567890abcdefghijk
            slack=xoxb-1234567890-abcdef123456 gitlab=glpat-abcdef1234567890 hf=hf_abcdef1234567890
            url=https://alice:supersecret@proxy.example.com/v1
            -----BEGIN RSA PRIVATE KEY-----
            MIIEowIBAAKCAQEAsecretbody
            -----END RSA PRIVATE KEY-----
            """;
        String scrubbed = SecretScrubber.scrub(raw);
        for (String leaked : List.of("tok_abcdef1234567890", "dXNlcjpzZWNyZXQ=", "sk-proj-1234567890abcdef",
            "ghp_1234567890abcdef", "AKIAIOSFODNN7EXAMPLE", "AIzaSyA1234567890abcdefghijk",
            "xoxb-1234567890-abcdef123456", "glpat-abcdef1234567890", "hf_abcdef1234567890", "supersecret",
            "MIIEowIBAAKCAQEAsecretbody")) {
            assertFalse(scrubbed.contains(leaked), "不应保留明文凭据 " + leaked + "：\n" + scrubbed);
        }
        assertTrue(scrubbed.contains("[REDACTED_PRIVATE_KEY]"), scrubbed);
        assertTrue(scrubbed.contains("https://alice:***@proxy.example.com/v1"), scrubbed);
    }

    @Test
    void leavesNormalDiagnosticTextIntact() {
        String text = "mvnw -pl pilot-core test → exit 0 (2294 tests passed)";
        assertEquals(text, SecretScrubber.scrub(text));
        assertFalse(SecretScrubber.containsSecretPattern(text));
    }

    @Test
    void scrubsDatabaseAndQueueUrlsQuotedCloudSecretsAndJwt() {
        String jwt = "eyJabcdefghijk.eyJabcdefghijk.signature";
        String raw = "postgres://user:pass1234@db/test mysql://u:p12345@db mongodb+srv://u:p12345@db "
            + "rediss://u:p12345@cache amqps://u:p12345@queue api_key='single-secret-value' "
            + "'secret': 'json-secret-value' \\\"api_key\\\":\\\"escaped-secret-value\\\" "
            + "AWS_SECRET_ACCESS_KEY=aws-secret-value AccountKey=azure-secret-value sig=sas-secret-value " + jwt;
        String scrubbed = SecretScrubber.scrub(raw);
        assertTrue(scrubbed.contains("***"), scrubbed);
        assertFalse(scrubbed.contains("escaped-secret-value"), scrubbed);

        for (String secret : List.of("pass1234", "p12345", "single-secret-value", "json-secret-value",
            "escaped-secret-value", "aws-secret-value", "azure-secret-value", "sas-secret-value", jwt)) {
            assertFalse(scrubbed.contains(secret), scrubbed);
        }
        assertTrue(SecretScrubber.containsSecretPattern(raw));
    }

    @Test
    void containsSecretPatternDoesNotFlagNormalJsonKeys() {
        assertFalse(SecretScrubber.containsSecretPattern("key: \"explorer\""));
        assertFalse(SecretScrubber.containsSecretPattern("process exited with sig=SIGTERM"));
        assertEquals("process exited with sig=SIGTERM", SecretScrubber.scrub("process exited with sig=SIGTERM"));
    }

    @Test
    void escapedJsonScrubbingPreservesUnrelatedEscapedQuotes() {
        String text = "note=\\\"keep\\\" \\\"api_key\\\":\\\"escaped-secret-value\\\"";
        String scrubbed = SecretScrubber.scrub(text);
        assertTrue(scrubbed.contains("note=\\\"keep\\\""), scrubbed);
        assertFalse(scrubbed.contains("escaped-secret-value"), scrubbed);
    }

    @Test
    void modelRequestDumperScrubsSecretsInsideBodyTextAndEndpoint(@TempDir Path tempDir) throws Exception {
        ModelRequestDumper.configure(true, tempDir);
        try {
            ModelRequestScope.within("test", "", false, "ses_sec", "run_sec", () -> {
                ModelRequestDumper.recordIfEnabled(
                    URI.create("https://user:pass@api.example.com/v1/chat?api_key=sk-query123456"), new ObjectMapper(),
                    Map.of("api_key", "sk-field12345678", "messages", List.of(Map.of("role", "user", "content",
                        "Authorization: Bearer sk-inline12345678 and ghp_inline12345678"))));
                return null;
            });
        } finally {
            ModelRequestDumper.configure(false, null);
        }
        Path dumped = tempDir.resolve("debug-requests/ses_sec/run_sec/req-1.json");
        assertTrue(Files.isRegularFile(dumped));
        String content = Files.readString(dumped);
        assertFalse(content.contains("sk-query123456"), content);
        assertFalse(content.contains("sk-field12345678"), content);
        assertFalse(content.contains("sk-inline12345678"), content);
        assertFalse(content.contains("ghp_inline12345678"), content);
        assertFalse(content.contains("user:pass"), content);
        assertTrue(content.contains("[REDACTED]"), content);
    }

    @Test
    void scrubsCliFlagSecretsAndStaysIdempotent() {
        String raw =
            "curl --token my-secret-token --password=superpass --api-key=ak_123456 -secret hidden https://example.com";
        String scrubbed = SecretScrubber.scrub(raw);
        for (String leaked : List.of("my-secret-token", "superpass", "ak_123456", "hidden")) {
            assertFalse(scrubbed.contains(leaked), scrubbed);
        }
        assertTrue(scrubbed.contains("--token ***"), scrubbed);
        assertTrue(scrubbed.contains("--password=***"), scrubbed);
        assertTrue(scrubbed.contains("--api-key=***"), scrubbed);
        assertTrue(SecretScrubber.containsSecretPattern(raw));
        assertFalse(SecretScrubber.containsSecretPattern(scrubbed), "已脱敏文本不应重复触发敏感模式: " + scrubbed);
    }

    @Test
    void cliFlagScrubbingPreservesValidJsonAndDoesNotCrossNewlines() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String[] jsonCases = {"{\"cmd\":\"mysql --password=secret\"}",
            "{\"cmd\":\"curl --token mysecret\",\"ok\":true}", "{\"summary\":\"ran curl --token ***\",\"ok\":true}",
            "{\"cmd\":\"curl --token \\\"my secret\\\"\",\"ok\":true}",
            "{\"cmd\":\"curl --token=\",\"other\":\"value\"}", "{\"cmd\":\"curl --token \",\"other\":\"value\"}"};
        for (String json : jsonCases) {
            String scrubbed = SecretScrubber.scrub(json);
            mapper.readTree(scrubbed);
            assertEquals(scrubbed, SecretScrubber.scrub(scrubbed), "二次脱敏应幂等: " + scrubbed);
            assertFalse(SecretScrubber.containsSecretPattern(scrubbed), "脱敏后不应继续命中敏感模式: " + scrubbed);
        }
        assertFalse(SecretScrubber.scrub(jsonCases[0]).contains("secret"));
        assertFalse(SecretScrubber.scrub(jsonCases[1]).contains("mysecret"));
        assertEquals(jsonCases[2], SecretScrubber.scrub(jsonCases[2]));
        assertFalse(SecretScrubber.scrub(jsonCases[3]).contains("my secret"));

        String multiline = "Missing --token\nPlease pass one";
        assertEquals(multiline, SecretScrubber.scrub(multiline));
        assertFalse(SecretScrubber.containsSecretPattern(multiline));
        assertFalse(SecretScrubber.containsSecretPattern("app --token-limit 100"));

        String punctuated = SecretScrubber.scrub("curl --token \"abc\", done");
        assertEquals("curl --token ***, done", punctuated);
        assertEquals(punctuated, SecretScrubber.scrub(punctuated));
        assertFalse(SecretScrubber.containsSecretPattern(punctuated));
    }

    @Test
    void scrubsChineseCloudKeysAndImWebhooksWithoutFalsePositivesOnCodeShaOrUuid() {
        String raw =
            """
                ali=LTAI5tAbCdEfGhIjKlMnOpQr
                tencent=AKIDz8krbsJ5yKBZQpn74WFkmLPx3EXAMPLE
                volc=AKLTYjI3M2RmZTMtNGI5OS00
                feishu=https://open.feishu.cn/open-apis/bot/v2/hook/9f8e7d6c-5b4a-3210-fedc-ba9876543210
                lark=https://open.larksuite.com/open-apis/bot/v2/hook/abc12345-def6-7890
                dingtalk=https://oapi.dingtalk.com/robot/send?timestamp=1700000&access_token=dingtok1234567890&sign=dingsig1234567890
                wecom=https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=693axxx6-7aoc-4bc4-97a0-0ec2sifa5aaa
                slack=https://hooks.slack.com/services/T00000000/B00000000/AbCdEfGhIjKlMnOp1234
                """;
        String scrubbed = SecretScrubber.scrub(raw);
        for (String leaked : List.of("LTAI5tAbCdEfGhIjKlMnOpQr", "AKIDz8krbsJ5yKBZQpn74WFkmLPx3EXAMPLE",
            "AKLTYjI3M2RmZTMtNGI5OS00", "9f8e7d6c-5b4a-3210-fedc-ba9876543210", "abc12345-def6-7890",
            "dingtok1234567890", "dingsig1234567890", "693axxx6-7aoc-4bc4-97a0-0ec2sifa5aaa", "AbCdEfGhIjKlMnOp1234")) {
            assertFalse(scrubbed.contains(leaked), "不应保留明文凭据 " + leaked + "：\n" + scrubbed);
        }
        assertTrue(scrubbed.contains("https://open.feishu.cn/open-apis/bot/v2/hook/***"), scrubbed);
        assertTrue(scrubbed.contains("access_token=***&sign=***"), scrubbed);
        assertTrue(scrubbed.contains("webhook/send?key=***"), scrubbed);
        assertEquals(scrubbed, SecretScrubber.scrub(scrubbed), "二次脱敏必须幂等");
        assertFalse(SecretScrubber.containsSecretPattern(scrubbed), "已脱敏结果不应再次触发凭据检测: " + scrubbed);

        // 防误杀：Git SHA、UUID、正常代码标识符与常见源码赋值
        String safeCode = """
            commit=95b316e54a1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e
            requestId=550e8400-e29b-41d4-a716-446655440000
            class LTAIConfigurationManager {}
            class AKIDAuthenticationProvider {}
            class AKLTProviderConfiguration {}
            String password = req.getPassword();
            this.token = token;
            boolean secret = false;
            const apiKey = process.env.API_KEY;
            """;
        SecretScrubber.OutboundScanResult outboundSafe = SecretScrubber.scrubForOutbound(safeCode);
        assertEquals(0, outboundSafe.hitCount(), "正常代码/Git SHA/UUID 不得触发出站 DLP 误杀: " + outboundSafe);
        assertEquals(safeCode, outboundSafe.text());
        assertFalse(SecretScrubber.containsSecretPattern("95b316e54a1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e"));
        assertFalse(SecretScrubber.containsSecretPattern("550e8400-e29b-41d4-a716-446655440000"));
        assertFalse(SecretScrubber.containsSecretPattern("class LTAIConfigurationManager {}"));
        assertFalse(SecretScrubber.containsSecretPattern("class AKIDAuthenticationProvider {}"));
    }

    @Test
    void scrubForOutboundPreservesNormalBasicAndBearerPhrasesWhileRedactingRealAuthCredentials() {
        String normalProse = """
            Use basic authentication or basic config for local development.
            Run basic validation on basic example payloads and check the bearer header.
            Supports Basic Authentication and Bearer Header documentation notes.
            Avoid flagging basic base64 or basic oauth2 descriptions.
            """;
        SecretScrubber.OutboundScanResult safeResult = SecretScrubber.scrubForOutbound(normalProse);
        assertEquals(0, safeResult.hitCount(), "正常英文词组不得触发出站 AUTH_SCHEME 误杀: " + safeResult);
        assertEquals(normalProse, safeResult.text());

        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc123def456";
        String realAuth = """
            Authorization: Bearer %s
            Authorization: Basic dXNlcjpwYXNz
            Authorization: Basic dXNlcjpzZWNyZXQ=
            Authorization: Bearer tok_abcdef1234567890
            standalone=Basic dXNlcjpwYXNz
            """.formatted(jwt);
        SecretScrubber.OutboundScanResult scrubbed = SecretScrubber.scrubForOutbound(realAuth);
        assertEquals(5, scrubbed.hitCount(), "真实 Bearer/Basic 凭据必须全部命中脱敏: " + scrubbed);
        assertFalse(scrubbed.text().contains(jwt), scrubbed.text());
        assertFalse(scrubbed.text().contains("dXNlcjpwYXNz"), scrubbed.text());
        assertFalse(scrubbed.text().contains("dXNlcjpzZWNyZXQ="), scrubbed.text());
        assertFalse(scrubbed.text().contains("tok_abcdef1234567890"), scrubbed.text());
        assertTrue(scrubbed.text().contains("Authorization: Bearer ***"), scrubbed.text());
        assertTrue(scrubbed.text().contains("Authorization: Basic ***"), scrubbed.text());
    }

    @Test
    void scrubForOutboundAllowsBenignAuthTestFixturesWhileStrictlyRedactingRealSecrets() {
        String benignFixtures = """
            mockMvc.perform(get("/api/me").header("Authorization", "Bearer sso-secret-token"));
            Authorization: Bearer sso-secret-token
            Authorization: Bearer test-token
            Authorization: Bearer fake-jwt-token
            Authorization: Bearer dummy-auth-123
            Authorization: Bearer example-token
            Authorization: Bearer mock-jwt-123
            Authorization: Bearer valid-jwt-token
            Authorization: Bearer my-test-token
            Authorization: Bearer <token>
            Authorization: Bearer xxx
            {"Authorization": "Bearer sso-secret-token"}
            """;
        SecretScrubber.OutboundScanResult safe = SecretScrubber.scrubForOutbound(benignFixtures);
        assertEquals(0, safe.hitCount(), "鉴权测试夹具与占位令牌不得触发出站 DLP 误杀: " + safe);
        assertEquals(benignFixtures, safe.text());

        String realJwt = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJ1c2VyXzQyIn0.sig9876543210abcdef";
        String realOpaque = "a8f9c2e1b4d7093f6e2a1c8b";
        String realMixed = "Ab3dEf9gHi2jKl5mNo8pQrSt";
        String realSecrets = """
            Authorization: Bearer %s
            Authorization: Bearer sk-proj-1234567890abcdef
            Authorization: Bearer ghp_1234567890abcdef
            Authorization: Bearer gho_abcdef1234567890
            Authorization: Bearer AKIAIOSFODNN7EXAMPLE
            Authorization: Bearer AIzaSyA1234567890abcdefghijk
            Authorization: Bearer xoxb-1234567890-abcdef123456
            Authorization: Bearer xoxp-1234567890-abcdef123456
            Authorization: Bearer %s
            Authorization: Bearer %s
            -----BEGIN PRIVATE KEY-----
            MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSj
            -----END PRIVATE KEY-----
            """.formatted(realJwt, realOpaque, realMixed);
        SecretScrubber.OutboundScanResult redacted = SecretScrubber.scrubForOutbound(realSecrets);
        assertTrue(redacted.hitCount() >= 11, "所有真实密钥与高熵 Bearer 凭据都必须严格脱敏: " + redacted);
        for (String secret : List.of(realJwt, "sk-proj-1234567890abcdef", "ghp_1234567890abcdef",
            "gho_abcdef1234567890", "AKIAIOSFODNN7EXAMPLE", "AIzaSyA1234567890abcdefghijk",
            "xoxb-1234567890-abcdef123456", "xoxp-1234567890-abcdef123456", realOpaque, realMixed,
            "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSj")) {
            assertFalse(redacted.text().contains(secret), "不得泄露真实凭据 " + secret + ":\n" + redacted.text());
        }
    }
}
