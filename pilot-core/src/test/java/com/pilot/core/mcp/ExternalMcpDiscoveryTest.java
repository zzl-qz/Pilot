package com.pilot.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.mcp.ExternalMcpDiscovery.DiscoveryReport;
import com.pilot.core.mcp.ExternalMcpDiscovery.ExternalMcpCandidate;

class ExternalMcpDiscoveryTest {

    @Test
    void discoversAllFourExternalSourcesWithSha256HashRedactedEnvAndReadOnlyGuarantee(@TempDir Path fakeHome)
        throws Exception {
        Map<Path, String> fixtures = writeAllExternalFixtures(fakeHome);

        DiscoveryReport report = ExternalMcpDiscovery.forUserHome(fakeHome).discover();
        assertTrue(report.warnings().isEmpty(), "合法外部配置不应产生告警: " + report.warnings());
        assertEquals(6, report.candidates().size());
        assertEquals(
            List.of("antigravity:context7", "claude:linear", "claude:postgres", "codex:filesystem", "codex:remote.docs",
                "cursor:github"),
            report.candidates().stream().map(candidate -> candidate.source() + ":" + candidate.name()).toList());

        assertUntrustedAndRedacted(report.candidates());
        assertCursorAndRemoteDetails(report.candidates());
        assertSourceFilesUnmodified(fixtures);
    }

    @Test
    void handlesMissingAndMalformedConfigsGracefully(@TempDir Path fakeHome) throws Exception {
        Path brokenCursor = fakeHome.resolve(".cursor").resolve("mcp.json");
        Files.createDirectories(brokenCursor.getParent());
        Files.writeString(brokenCursor, "{ not valid json", StandardCharsets.UTF_8);

        DiscoveryReport report = ExternalMcpDiscovery.forUserHome(fakeHome).discover();
        assertTrue(report.candidates().isEmpty());
        assertEquals(1, report.warnings().size());
        assertEquals(ExternalMcpDiscovery.SOURCE_CURSOR, report.warnings().getFirst().source());
    }

    private static Map<Path, String> writeAllExternalFixtures(Path fakeHome) throws IOException {
        Path cursorFile = fakeHome.resolve(".cursor").resolve("mcp.json");
        Path claudeFile = fakeHome.resolve(".claude.json");
        Path antigravityFile = fakeHome.resolve(".gemini").resolve("antigravity").resolve("mcp_config.json");
        Path codexFile = fakeHome.resolve(".codex").resolve("config.toml");

        String cursorJson = """
            {
              "mcpServers": {
                "github": {
                  "command": "npx",
                  "args": ["-y", "@modelcontextprotocol/server-github", "--token", "ghp_rawSecretToken123"],
                  "env": {
                    "GITHUB_PERSONAL_ACCESS_TOKEN": "ghp_envSecretValue999",
                    "LOG_LEVEL": "debug"
                  }
                }
              }
            }
            """;
        String claudeJson = """
            {
              "mcpServers": {
                "linear": {
                  "type": "http",
                  "url": "https://mcp.linear.app/sse?api_key=lin_secret_xyz",
                  "headers": { "Authorization": "Bearer lin_header_secret" }
                }
              },
              "projects": {
                "/workspace/demo": {
                  "mcpServers": {
                    "postgres": {
                      "command": "uvx",
                      "args": ["mcp-server-postgres"],
                      "env": {"DATABASE_URL": "postgresql://admin:pass123@db.local/app"}
                    }
                  }
                }
              }
            }
            """;
        String antigravityJson = """
            {
              "mcpServers": {
                "context7": {
                  "serverUrl": "https://raw_token_only@mcp.context7.com/mcp",
                  "headers": {"X-Api-Key": "ctx7_secret_value"}
                }
              }
            }
            """;
        String codexToml = """
            model = "gpt-5"

            [mcp_servers.filesystem]
            command = "npx"
            args = [
              "-y",
              "@modelcontextprotocol/server-filesystem",
              "/tmp/demo"
            ]
            env = { FS_SECRET = "codex_secret_123" }

            [mcp_servers."remote.docs"]
            url = "https://docs.example.com/mcp?token=abc123456"
            enabled = false

            [mcp_servers."remote.docs".http_headers]
            Authorization = "Bearer codex_remote_secret"
            """;

        Map<Path, String> fixtures = Map.of(cursorFile, cursorJson, claudeFile, claudeJson, antigravityFile,
            antigravityJson, codexFile, codexToml);
        for (Map.Entry<Path, String> entry : fixtures.entrySet()) {
            Files.createDirectories(entry.getKey().getParent());
            Files.writeString(entry.getKey(), entry.getValue(), StandardCharsets.UTF_8);
        }
        return fixtures;
    }

    private static void assertUntrustedAndRedacted(List<ExternalMcpCandidate> candidates) {
        for (ExternalMcpCandidate candidate : candidates) {
            assertFalse(candidate.isTrusted(), "外部候选严禁自动信任");
            assertTrue(candidate.configHash().startsWith("sha256:"), candidate.configHash());
            assertEquals(71, candidate.configHash().length());
            candidate.env().values().forEach(value -> assertEquals("***", value));
            candidate.headers().values().forEach(value -> assertEquals("***", value));
        }
    }

    private static void assertCursorAndRemoteDetails(List<ExternalMcpCandidate> candidates) {
        ExternalMcpCandidate github = findByName(candidates, "github");
        McpServerConfig expectedConfig = new McpServerConfig("github", "npx",
            List.of("-y", "@modelcontextprotocol/server-github", "--token", "ghp_rawSecretToken123"),
            Map.of("GITHUB_PERSONAL_ACCESS_TOKEN", "ghp_envSecretValue999", "LOG_LEVEL", "debug"), null);
        assertEquals(McpTrustStore.hash(expectedConfig), github.configHash());
        assertEquals(Map.of("GITHUB_PERSONAL_ACCESS_TOKEN", "***", "LOG_LEVEL", "***"), github.env());
        assertFalse(github.args().contains("ghp_rawSecretToken123"), github.args().toString());
        assertTrue(github.args().contains("***"));

        ExternalMcpCandidate linear = findByName(candidates, "linear");
        assertEquals(McpServerConfig.TRANSPORT_HTTP, linear.transport());
        assertEquals("https://mcp.linear.app/sse?***", linear.url());

        ExternalMcpCandidate context7 = findByName(candidates, "context7");
        assertEquals("https://***@mcp.context7.com/mcp", context7.url());
        assertFalse(context7.url().contains("raw_token_only"));

        ExternalMcpCandidate remoteDocs = findByName(candidates, "remote.docs");
        assertTrue(remoteDocs.isDisabled());
        assertEquals(Map.of("Authorization", "***"), remoteDocs.headers());
    }

    private static ExternalMcpCandidate findByName(List<ExternalMcpCandidate> candidates, String name) {
        return candidates.stream().filter(candidate -> name.equals(candidate.name())).findFirst().orElseThrow();
    }

    private static void assertSourceFilesUnmodified(Map<Path, String> fixtures) throws IOException {
        for (Map.Entry<Path, String> entry : fixtures.entrySet()) {
            assertEquals(entry.getValue(), Files.readString(entry.getKey(), StandardCharsets.UTF_8));
        }
    }
}
