package com.pilot.server.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class RedactionTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void scrubsCookiesAuthorizationSchemesQuotedPasswordsPairingAndExtraPrefixes() {
        String sample =
            String.join("\n", "Cookie: PILOT_LOCAL_GUARD=localCookieSecret999; JSESSIONID=jsessionSecret888",
                "Set-Cookie: sid=sessionSecret777; HttpOnly; SameSite=Strict",
                "Authorization: Token customTokenSecret666", "Authorization: ApiKey apiKeySecret555",
                "Authorization: Bearer bearerSecret444", "Authorization: Basic dXNlcjpwYXNzMTIzNA==",
                "-----BEGIN PRIVATE KEY-----\nabc123secretKey\n-----END PRIVATE KEY-----",
                "password=\"my multi word secret\"", "pair=pilot://pair/AbCdEfGhIjKlMnOpQrStUvWxYz",
                "url=https://ghp_singleToken123456@github.com/org/repo?controlToken=ctrlSecret333",
                "ws=wss://alice:wsSecret222@internal.local/socket",
                "keys sk-live-secret1234567890 AKIAIOSFODNN7EXAMPLE ASIAIOSFODNN7EXAMPLE "
                    + "xapp-1-A1234567890-secret npm_abcdef1234567890 whsec_abcdef1234567890",
                "normal command: mvn -q test -> exit 1");

        String scrubbed = Redaction.scrub(sample, "/srv/custom-home/dev");

        for (String secret : new String[] {"localCookieSecret999", "jsessionSecret888", "sessionSecret777",
            "customTokenSecret666", "apiKeySecret555", "bearerSecret444", "dXNlcjpwYXNzMTIzNA==", "abc123secretKey",
            "my multi word secret", "AbCdEfGhIjKlMnOpQrStUvWxYz", "ghp_singleToken123456", "ctrlSecret333",
            "wsSecret222", "sk-live-secret1234567890", "AKIAIOSFODNN7EXAMPLE", "ASIAIOSFODNN7EXAMPLE", "A1234567890",
            "npm_abcdef1234567890", "whsec_abcdef1234567890"}) {
            assertFalse(scrubbed.contains(secret), "脱敏结果不能保留敏感值: " + secret);
        }
        assertTrue(scrubbed.contains("mvn -q test -> exit 1"), "普通运维日志应保持可读");
        assertEquals(scrubbed, Redaction.scrub(scrubbed, "/srv/custom-home/dev"), "二次脱敏必须严格幂等");
    }

    @Test
    void scrubsCrossPlatformAndSpaceContainingUserHomePathsWhilePreservingPublicUrls() {
        String sample = "mac=/Users/alice/Desktop/pilot linux=/home/bob/.pilot win=C:\\Users\\John Doe\\AppData "
            + "otherWin=C:\\Users\\charlie\\proj url=https://example.com/home/docs";

        String scrubbed = Redaction.scrub(sample, "C:\\Users\\John Doe");

        assertFalse(scrubbed.contains("alice"));
        assertFalse(scrubbed.contains("bob"));
        assertFalse(scrubbed.contains("John"));
        assertFalse(scrubbed.contains("Doe"));
        assertFalse(scrubbed.contains("charlie"));
        assertTrue(scrubbed.contains("/Users/***/Desktop/pilot"));
        assertTrue(scrubbed.contains("/home/***/.pilot"));
        assertTrue(scrubbed.contains("~\\AppData"));
        assertTrue(scrubbed.contains("C:\\Users\\***\\proj"));
        assertTrue(scrubbed.contains("https://example.com/home/docs"), "普通网页路径 /home/docs 不应被误伤");
        assertEquals(scrubbed, Redaction.scrub(scrubbed, "C:\\Users\\John Doe"));
    }

    @Test
    void scrubbingSerializedJsonAndDoubleEscapedJsonPreservesValidJsonStructure() throws Exception {
        String rawJson = """
            {
              "cookie": "PILOT_LOCAL_GUARD=abc123456; sid=\\"quoted\\"",
              "x-pilot-token": "pilotSecretToken987654",
              "workspace": "C:\\\\Users\\\\John Doe\\\\proj",
              "message": "Cookie: sid=inlineCookie999 | Authorization: Token tok999 | password=\\"a b c\\"",
              "tailSlash": "Authorization: Token tailSecret88\\\\",
              "nested": "{\\"path\\":\\"/Users/alice\\",\\"url\\":\\"https://x/?controlToken=endCtrl99\\"}"
            }
            """;

        String scrubbed = Redaction.scrub(rawJson, "C:\\Users\\John Doe");
        JsonNode node = mapper.readTree(scrubbed);

        assertEquals("***", node.path("cookie").asString());
        assertEquals("***", node.path("x-pilot-token").asString());
        assertFalse(scrubbed.contains("John"));
        assertFalse(scrubbed.contains("Doe"));
        assertFalse(scrubbed.contains("quoted"));
        assertFalse(scrubbed.contains("inlineCookie999"));
        assertFalse(scrubbed.contains("tok999"));
        assertFalse(scrubbed.contains("a b c"));
        assertFalse(scrubbed.contains("tailSecret88"));
        assertFalse(scrubbed.contains("alice"));
        assertFalse(scrubbed.contains("endCtrl99"));
        assertEquals(scrubbed, Redaction.scrub(scrubbed, "C:\\Users\\John Doe"));

        // 线性时间与 O(1) 栈深检查：长串空白、超长密钥、大量转义与多词 Header 无 ReDoS 及 StackOverflowError
        String longSpaces = "Authorization: Token " + " ".repeat(20_000) + "end";
        assertTrue(Redaction.scrub(longSpaces, "").contains("***"));
        String hugeJsonToken = "{\"token\": \"" + "a".repeat(30_000) + "\"}";
        assertEquals("{\"token\": \"***\"}", Redaction.scrub(hugeJsonToken, ""));
        String hugeQuotedSecret = "password=\"" + "b".repeat(30_000) + "\"";
        assertEquals("password=\"***\"", Redaction.scrub(hugeQuotedSecret, ""));
        String hugeEscapedJson = "{\"token\": \"" + "\\\\".repeat(10_000) + "\"}";
        assertEquals("{\"token\": \"***\"}", Redaction.scrub(hugeEscapedJson, ""));
        String hugeEscapedQuoted = "password=\"" + "\\x".repeat(10_000) + "\"";
        assertEquals("password=\"***\"", Redaction.scrub(hugeEscapedQuoted, ""));
        String hugeMultiWordCookie = "Cookie: " + "a=1; ".repeat(6_000);
        assertEquals("Cookie: ***", Redaction.scrub(hugeMultiWordCookie, "").strip());
        String hugeAuthWords = "Authorization: Bearer " + "tok ".repeat(6_000);
        String scrubbedAuthWords = Redaction.scrub(hugeAuthWords, "").strip();
        assertFalse(scrubbedAuthWords.contains("tok"));
        assertTrue(scrubbedAuthWords.contains("***"));
    }

    @Test
    void truncatesOverlongOutputAndHandlesNullOrEmpty() {
        assertEquals("", Redaction.text(null));
        assertEquals("", Redaction.text(""));
        assertEquals("", Redaction.scrub(null));
        String truncated = Redaction.text("a".repeat(2_500));
        assertEquals(2_001, truncated.length());
        assertTrue(truncated.endsWith("…"));
    }
}
