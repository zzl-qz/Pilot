package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.PlaywrightBackend;

import tools.jackson.databind.ObjectMapper;

/**
 * {@link BrowserBackend} 共享契约测试（TCK）：同时验证 {@link PlaywrightBackend} 与 {@link EgoBrowserBackend}
 * 在可用性探测、导航与 {@code currentUrl} 跟踪、多会话隔离、错误语义及 {@code closeSession} 清理上的一致性。
 */
class BrowserBackendContractTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path temp;

    @Test
    void playwrightBackendSatisfiesSharedContract() throws Exception {
        Path node = BrowserProvisioner.findNode();
        Assumptions.assumeTrue(node != null, "当前环境缺少 Node.js，跳过 PlaywrightBackend 契约测试");
        Path home = Files.createDirectories(temp.resolve("pw-home"));
        Path script = temp.resolve("contract-sidecar.mjs");
        Files.writeString(script,
            """
                import readline from 'node:readline';
                process.stdout.write(JSON.stringify({ id: 0, ok: true }) + '\\n');
                const rl = readline.createInterface({ input: process.stdin });
                rl.on('line', (line) => {
                  if (!line.trim()) return;
                  const req = JSON.parse(line);
                  if (req.op === 'probe') {
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'ready', capabilities: ['mirror'] }) + '\\n');
                    return;
                  }
                  if (req.op === 'navigate') {
                    process.stdout.write(JSON.stringify({
                      id: req.id, ok: true, text: 'opened ' + req.url, url: req.url, title: 'Contract'
                    }) + '\\n');
                    return;
                  }
                  if (req.op === 'fail') {
                    process.stdout.write(JSON.stringify({ id: req.id, ok: false, error: 'boom-from-backend' }) + '\\n');
                    return;
                  }
                  process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'ok' }) + '\\n');
                });
                """,
            StandardCharsets.UTF_8);

        PlaywrightBackend backend = new PlaywrightBackend(node, script, home, MAPPER, 0L, Map.of());
        try {
            assertTrue(backend.probe().available());
            verifyContract(backend);
        } finally {
            backend.close();
        }
    }

    @Test
    void egoBackendSatisfiesSharedContract() throws Exception {
        Path fakeBin = temp.resolve("ego-browser");
        Files.writeString(fakeBin, "stub");
        fakeBin.toFile().setExecutable(true);

        EgoBrowserBackend.CommandRunner runner = (cmd, stdin, timeout) -> {
            if (cmd.contains("--version")) {
                return new EgoBrowserBackend.CommandOutput(0, "ego-browser 0.6.4\n", "");
            }
            if (stdin.contains("\"op\":\"fail\"")) {
                return new EgoBrowserBackend.CommandOutput(0,
                    EgoBrowserBackend.RESULT_MARKER + "{\"ok\":false,\"error\":\"boom-from-backend\"}\n", "");
            }
            if (stdin.contains("https://example.org/s2")) {
                return new EgoBrowserBackend.CommandOutput(0, EgoBrowserBackend.RESULT_MARKER
                    + "{\"ok\":true,\"text\":\"opened https://example.org/s2\",\"url\":\"https://example.org/s2\",\"title\":\"Contract\",\"spaceId\":2,\"activePageLabel\":\"p1\"}\n",
                    "");
            }
            if (stdin.contains("https://example.org/s1")) {
                return new EgoBrowserBackend.CommandOutput(0, EgoBrowserBackend.RESULT_MARKER
                    + "{\"ok\":true,\"text\":\"opened https://example.org/s1\",\"url\":\"https://example.org/s1\",\"title\":\"Contract\",\"spaceId\":1,\"activePageLabel\":\"p1\"}\n",
                    "");
            }
            return new EgoBrowserBackend.CommandOutput(0,
                EgoBrowserBackend.RESULT_MARKER + "{\"ok\":true,\"text\":\"ok\",\"spaceId\":1}\n", "");
        };

        EgoBrowserBackend backend = new EgoBrowserBackend(MAPPER, runner, fakeBin);
        assertTrue(backend.probe().ok());
        verifyContract(backend);
    }

    private static void verifyContract(BrowserBackend backend) {
        assertTrue(backend.availability().available());
        assertNull(backend.currentUrl("s1"));

        BrowserBackend.Reply r1 =
            backend.execute("s1", Map.of("op", "navigate", "url", "https://example.org/s1"), Duration.ofSeconds(5));
        assertTrue(r1.text().contains("https://example.org/s1"));
        assertEquals("https://example.org/s1", r1.metadata().get("url"));
        assertEquals("https://example.org/s1", backend.currentUrl("s1"));

        BrowserBackend.Reply r2 =
            backend.execute("s2", Map.of("op", "navigate", "url", "https://example.org/s2"), Duration.ofSeconds(5));
        assertEquals("https://example.org/s2", r2.metadata().get("url"));
        assertEquals("https://example.org/s1", backend.currentUrl("s1"), "会话 s1 的地址不应被 s2 污染");
        assertEquals("https://example.org/s2", backend.currentUrl("s2"));

        BrowserBackend.BrowserException error = assertThrows(BrowserBackend.BrowserException.class,
            () -> backend.execute("s1", Map.of("op", "fail"), Duration.ofSeconds(5)));
        assertTrue(error.getMessage().contains("boom-from-backend"));

        backend.closeSession("s1");
        assertNull(backend.currentUrl("s1"), "closeSession 后必须清除该会话的 currentUrl");
        assertEquals("https://example.org/s2", backend.currentUrl("s2"), "关闭 s1 不应影响 s2");
        backend.closeSession("s2");
        assertNull(backend.currentUrl("s2"));
    }
}
