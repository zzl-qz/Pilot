package com.pilot.server.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeLocator;
import com.pilot.core.nativebridge.PilotNativeWebSearch;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;

class LocalSearchRuntimeTest {
    @TempDir
    Path dataDir;

    @AfterEach
    void restoreNativeFlag() {
        System.clearProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        PilotNativeLibrary.resetForTests();
    }

    @Test
    void staysDownWhenDisabled() {
        LocalSearchRuntime runtime = new LocalSearchRuntime(
            new WebSearchProperties(false, "http://127.0.0.1:9", "", ""), new PilotDataDir(dataDir.toString()));

        runtime.start();

        assertFalse(runtime.isRunning());
        assertFalse(runtime.status().managed());
    }

    @Test
    void lazyModeStaysIdleOnBootUntilExplicitlyTriggered() throws Exception {
        int freePort = allocateFreePort();
        var properties = new WebSearchProperties(true, "http://127.0.0.1:" + freePort, "", "");
        var runtime = new LocalSearchRuntime(properties, new PilotDataDir(dataDir.toString()), stubBackend(null));
        runtime.setLazy(true);

        runtime.start();

        assertFalse(runtime.isRunning());
        assertTrue(runtime.status().lazyStandby());
        assertTrue(runtime.status().message().contains("按需待命"), runtime.status().message());

        try {
            long t0 = System.nanoTime();
            assertTrue(runtime.ensureStarted());
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(elapsedMs < 1_000, "零 Python 本地搜索冷启动应毫秒级完成，实际 " + elapsedMs + "ms");
            assertTrue(runtime.isRunning());
            assertTrue(runtime.status().portOpen());
        } finally {
            runtime.stop();
        }
    }

    @Test
    void startsZeroPythonGatewayServesSearxngProtocolAndSupportsRestart() throws Exception {
        int freePort = allocateFreePort();
        AtomicReference<PilotNativeWebSearch.QueryRequest> captured = new AtomicReference<>();
        var properties = new WebSearchProperties(true, "http://127.0.0.1:" + freePort, "", "");
        var runtime = new LocalSearchRuntime(properties, new PilotDataDir(dataDir.toString()), stubBackend(captured));
        runtime.setLazy(false);

        runtime.start();
        try {
            assertTrue(runtime.isRunning());
            assertTrue(runtime.status().message().contains("Rust"), runtime.status().message());

            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            HttpResponse<String> health = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + freePort + "/healthz")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
            assertTrue(health.body().contains("pilot-native-websearch"));

            HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + freePort
                    + "/search?q=rust+typst&format=json&categories=general,it&language=zh-CN")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
            JsonNode root = Jsons.readTree(resp.body());
            assertEquals("rust typst", root.path("query").asString());
            assertEquals(1, root.path("results").size());
            assertEquals("Typst in Rust", root.path("results").get(0).path("title").asString());
            assertEquals("https://typst.app/docs", root.path("results").get(0).path("url").asString());
            assertEquals("it", captured.get().category());
            assertEquals("zh", captured.get().language());

            LocalSearchRuntime.RuntimeStatus restarted = runtime.restart();
            assertTrue(restarted.running());
            assertTrue(restarted.portOpen());
            assertTrue(restarted.message().contains("重启"), restarted.message());
        } finally {
            runtime.stop();
            assertFalse(runtime.isRunning());
        }
    }

    @Test
    void reportsGracefulFailureWhenNativeLibraryUnavailable() throws Exception {
        int freePort = allocateFreePort();
        var unavailable = new LocalSearchGateway.SearchBackend() {
            @Override
            public boolean isAvailable() {
                return false;
            }

            @Override
            public Optional<PilotNativeWebSearch.QueryResult> query(PilotNativeWebSearch.QueryRequest request) {
                return Optional.empty();
            }
        };
        var properties = new WebSearchProperties(true, "http://127.0.0.1:" + freePort, "", "");
        var runtime = new LocalSearchRuntime(properties, new PilotDataDir(dataDir.toString()), unavailable);
        runtime.setLazy(false);

        assertFalse(runtime.ensureStarted());
        assertFalse(runtime.isRunning());
        assertTrue(runtime.status().message().contains("原生 Rust 搜索引擎未加载"), runtime.status().message());
    }

    @Test
    void reusesServiceOnConfiguredPort() throws Exception {
        try (ServerSocket service = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var properties = new WebSearchProperties(true, "http://127.0.0.1:" + service.getLocalPort(), "", "");
            var runtime = new LocalSearchRuntime(properties, new PilotDataDir(dataDir.toString()));
            runtime.start();
            assertTrue(runtime.isRunning());
            runtime.stop();
            assertFalse(service.isClosed());
        }
    }

    @Test
    void distinguishesListeningFromReservedIpv6Port() throws Exception {
        InetAddress loopback = InetAddress.getByName("::1");
        try (ServerSocket service = new ServerSocket()) {
            try {
                service.bind(new InetSocketAddress(loopback, 0));
            } catch (IOException unsupported) {
                assumeTrue(false, "当前环境不能监听 IPv6 回环");
            }
            var address = new InetSocketAddress(loopback, service.getLocalPort());
            assertTrue(LocalSearchRuntime.portOpen(address));
            service.close();
            assertFalse(LocalSearchRuntime.portOpen(address));
        }
    }

    @Test
    void nativeWebSearchExtractsMarkdownAndBlocksSsrfOverFfm() {
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "true");
        PilotNativeLibrary.resetForTests();
        assumeTrue(PilotNativeWebSearch.isAvailable(), "本机未构建 pilot_core_native 动态库，跳过 FFM 实测");

        String html =
            """
                <html><head><title>Rust Search</title><script>evil()</script></head>
                <body><nav>Menu</nav><article><h1>Zero Python</h1><p>Fast <strong>RRF</strong> search.</p></article></body></html>
                """;
        var extracted = PilotNativeWebSearch.extractMarkdown(
            new PilotNativeWebSearch.ExtractRequest(html, "https://pilot.example/doc", false, 4096, null, null));
        assertTrue(extracted.isPresent());
        assertEquals("Rust Search", extracted.get().title());
        assertTrue(extracted.get().markdown().contains("# Zero Python"));
        assertTrue(extracted.get().markdown().contains("**RRF**"));
        assertFalse(extracted.get().markdown().contains("evil()"));

        // 内网 SSRF 地址必须在 Rust 侧被硬拦截（返回 empty）
        var ssrfBlocked = PilotNativeWebSearch.extractMarkdown(new PilotNativeWebSearch.ExtractRequest(null,
            "http://169.254.169.254/latest/meta-data/", true, 4096, 2000L, null));
        assertTrue(ssrfBlocked.isEmpty(), "云元数据 SSRF 地址必须被拦截");
    }

    private static int allocateFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static LocalSearchGateway.SearchBackend
        stubBackend(AtomicReference<PilotNativeWebSearch.QueryRequest> capture) {
        return new LocalSearchGateway.SearchBackend() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public Optional<PilotNativeWebSearch.QueryResult> query(PilotNativeWebSearch.QueryRequest request) {
                if (capture != null) {
                    capture.set(request);
                }
                return Optional.of(new PilotNativeWebSearch.QueryResult(request.query(),
                    List.of(new PilotNativeWebSearch.SearchHit("Typst in Rust", "https://typst.app/docs",
                        "Zero-CLI publishing engine", "2026-10-01", List.of("duckduckgo", "github"), 1.95)),
                    List.of("duckduckgo", "github"), List.of(), 8L));
            }
        };
    }
}
