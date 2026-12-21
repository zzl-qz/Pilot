package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** 验证非阻塞后台 LSP 懒预热、单语言去重、缺失二进制/启动失败熔断冷却与预热后增量诊断切换。 */
class LspManagerWarmUpTest {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    Path workspace;

    @Test
    void lazyWarmUpIsNonBlockingDeduplicatedAndUpgradesSubsequentEditsToIncrementalLspDiffs() throws Exception {
        Path javaDir = Files.createDirectories(workspace.resolve("service-a/src/main/java"));
        Path file = javaDir.resolve("Order.java");
        Files.writeString(file, "class Order {\n    int count = 1;\n}\n");
        String fileUri = file.toRealPath().toUri().toString();

        CountDownLatch startEntered = new CountDownLatch(1);
        CountDownLatch allowStart = new CountDownLatch(1);
        AtomicInteger startCalls = new AtomicInteger();

        PipedOutputStream clientToServer = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServer, 65536);
        PipedOutputStream serverToClient = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClient, 65536);

        Thread server = Thread.ofVirtual().name("mock-warmup-java-lsp")
            .start(() -> runJavaMockServer(serverIn, serverToClient, fileUri));

        try (LspManager manager =
            new LspManager(workspace, lang -> "java".equals(lang) ? List.of("mock-jdtls") : List.of(),
                Duration.ofSeconds(5), (ws, spec, timeout) -> {
                    startCalls.incrementAndGet();
                    startEntered.countDown();
                    try {
                        assertTrue(allowStart.await(5, TimeUnit.SECONDS), "测试应在超时前放行后台预热");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", e);
                    }
                    return LspClient.connectStreams(ws, clientIn, clientToServer, timeout);
                }, System::currentTimeMillis, 60_000L, 30_000L)) {

            PathValidator paths = new PathValidator(workspace);
            InlineCodeDiagnostics inline = new InlineCodeDiagnostics(paths, null, manager);
            EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(), inline);

            // 第 1 次编辑（LSP 尚未启动）：立即返回，不阻塞在 slow startup，同时给出 Java 进程内语法诊断
            long t0 = System.nanoTime();
            String first = editor.execute(Map.of("path", "service-a/src/main/java/Order.java", "old_string",
                "int count = 1;", "new_string", "int count = ;"));
            long firstElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(firstElapsedMs < 2_000L, "LSP 后台预热不得阻塞当前编辑返回，实际耗时 " + firstElapsedMs + "ms");
            assertTrue(first.contains("[内联诊断] 本次新增 1 处错误："), "冷态 Java 文件应立即给出进程内语法反馈：" + first);
            assertTrue(startEntered.await(3, TimeUnit.SECONDS), "编辑 Java 文件应异步触发一次后台 LSP 预热");
            assertEquals("warming", manager.statusSummary().get("java"));
            assertNull(manager.runningClientFor(file));

            // 第 2 次快速编辑（预热仍在进行中）：严格去重，绝不重复拉起第二个语言服务器，且语法修复后静默通过
            String second = editor.execute(Map.of("path", "service-a/src/main/java/Order.java", "old_string",
                "int count = ;", "new_string", "int count = 2;"));
            assertFalse(second.contains("[内联诊断]"), second);
            assertEquals(1, startCalls.get(), "同一工作区同语言预热中必须去重，不能重复启动");

            // 放行后台预热，等待 LSP 热启动完成并同步完基线诊断
            allowStart.countDown();
            waitUntil(() -> manager.runningClientFor(file) != null && !manager.isWarming("java"), 5_000L);
            assertNotNull(manager.runningClientFor(file));
            assertEquals("running", manager.statusSummary().get("java"));

            // 第 3 次编辑：已热启动的 LSP 立即生效，抵消 v1 存量错误，仅报净新增的语义错误
            String third = editor.execute(Map.of("path", "service-a/src/main/java/Order.java", "old_string",
                "int count = 2;", "new_string", "int count = unknownSymbol;"));
            assertTrue(third.contains("[内联诊断] 本次新增 1 处错误："), third);
            assertTrue(third.contains("service-a/src/main/java/Order.java:2:17: cannot find symbol unknownSymbol"),
                third);
            assertFalse(third.contains("pre-existing semantic error"), "存量 LSP 错误应被增量抵消：" + third);
            assertEquals(1, startCalls.get());
        } finally {
            allowStart.countDown();
            server.interrupt();
        }
    }

    @Test
    void missingBinaryAndStartupFailureEnterCircuitBreakerCooldownWithoutSpamming() throws Exception {
        Path rsFile = workspace.resolve("src/lib.rs");
        Files.createDirectories(rsFile.getParent());
        Files.writeString(rsFile, "pub fn ok() {}\n");

        AtomicLong now = new AtomicLong(1_000L);
        AtomicInteger detectCalls = new AtomicInteger();
        try (LspManager missingManager = new LspManager(workspace, lang -> {
            if ("rust".equals(lang)) {
                detectCalls.incrementAndGet();
            }
            return List.of();
        }, Duration.ofSeconds(2), null, now::get, 60_000L, 10_000L)) {
            PathValidator paths = new PathValidator(workspace);
            InlineCodeDiagnostics inline = new InlineCodeDiagnostics(paths, null, missingManager);

            assertEquals("", inline.diagnoseAfterWrite(List.of(rsFile)));
            waitUntil(() -> missingManager.isWarmUpCoolingDown("rust"), 2_000L);
            assertEquals(1, detectCalls.get());

            // 冷却期内连续编辑不重探、不拉线程
            for (int i = 0; i < 5; i++) {
                now.addAndGet(5_000L);
                assertFalse(missingManager.warmUpAsync(rsFile), "缺失二进制冷却期内应直接短路");
                assertEquals("", inline.diagnoseAfterWrite(List.of(rsFile)));
            }
            assertEquals(1, detectCalls.get(), "缺失二进制熔断期间绝不能反复探测");

            // 超过冷却期后允许重新探测一次
            now.addAndGet(60_000L);
            assertTrue(missingManager.warmUpAsync(rsFile));
            waitUntil(() -> detectCalls.get() == 2 && missingManager.isWarmUpCoolingDown("rust"), 2_000L);
        }

        // 启动异常时同样进入失败冷却，不会反复启动崩坏进程
        Path pyFile = workspace.resolve("app.py");
        Files.writeString(pyFile, "x = 1\n");
        AtomicInteger crashStarts = new AtomicInteger();
        try (LspManager failingManager =
            new LspManager(workspace, lang -> List.of("broken-pyright"), Duration.ofSeconds(2), (ws, spec, timeout) -> {
                crashStarts.incrementAndGet();
                throw new IOException("synthetic handshake failure");
            }, now::get, 60_000L, 20_000L)) {
            assertTrue(failingManager.warmUpAsync(pyFile));
            waitUntil(() -> failingManager.isWarmUpCoolingDown("python"), 2_000L);
            assertEquals(1, crashStarts.get());
            assertFalse(failingManager.warmUpAsync(pyFile), "启动失败冷却期内应熔断");
            now.addAndGet(25_000L);
            assertTrue(failingManager.warmUpAsync(pyFile));
            waitUntil(() -> crashStarts.get() == 2, 2_000L);
        }
    }

    @Test
    void supportsMonorepoProjectRootInstancesLombokJavaAgentHandshakeTimeoutsAndRapidCrashCircuitBreaker()
        throws Exception {
        // 1. Monorepo 子工程根解析与独立 (langKey, projectRoot) 实例
        Path rustWs = Files.createDirectories(workspace.resolve("pilot-native"));
        Files.writeString(rustWs.resolve("Cargo.toml"), "[workspace]\nmembers = [\"crates/ast\"]\n");
        Path rustFile = Files.createDirectories(rustWs.resolve("crates/ast/src")).resolve("lib.rs");
        Files.writeString(rustWs.resolve("crates/ast/Cargo.toml"), "[package]\nname = \"ast\"\n");
        Files.writeString(rustFile, "pub fn ok() {}\n");

        Path webA = Files.createDirectories(workspace.resolve("apps/web-a/src"));
        Files.writeString(workspace.resolve("apps/web-a/tsconfig.json"), "{}");
        Path fileA = Files.writeString(webA.resolve("index.ts"), "export const a = 1;\n");

        Path webB = Files.createDirectories(workspace.resolve("apps/web-b/src"));
        Files.writeString(workspace.resolve("apps/web-b/tsconfig.json"), "{}");
        Path fileB = Files.writeString(webB.resolve("index.ts"), "export const b = 2;\n");

        List<Path> startedRoots = new CopyOnWriteArrayList<>();
        AtomicLong now = new AtomicLong(10_000L);
        try (LspManager manager =
            new LspManager(workspace, lang -> List.of("mock-" + lang), Duration.ofSeconds(10), (root, spec, t) -> {
                startedRoots.add(root);
                PipedOutputStream c2s = new PipedOutputStream();
                PipedInputStream sIn = new PipedInputStream(c2s, 16384);
                PipedOutputStream s2c = new PipedOutputStream();
                PipedInputStream cIn = new PipedInputStream(s2c, 16384);
                Thread.ofVirtual().start(() -> runJavaMockServer(sIn, s2c, fileA.toUri().toString()));
                return LspClient.connectStreams(root, cIn, c2s, Duration.ofSeconds(3));
            }, now::get, 60_000L, 15_000L)) {
            assertEquals(rustWs.toAbsolutePath().normalize(), manager.resolveProjectRoot("rust", rustFile));
            assertEquals(workspace.resolve("apps/web-a").toAbsolutePath().normalize(),
                manager.resolveProjectRoot("typescript", fileA));
            assertEquals(workspace.resolve("apps/web-b").toAbsolutePath().normalize(),
                manager.resolveProjectRoot("typescript", fileB));

            LspClient clientA = manager.clientFor(manager.detectForFile(fileA));
            LspClient clientB = manager.clientFor(manager.detectForFile(fileB));
            assertTrue(clientA != clientB, "同语言不同子工程应拥有独立 LSP 实例");
            assertEquals(2, startedRoots.size());
            assertEquals(workspace.resolve("apps/web-a").toAbsolutePath().normalize(), startedRoots.get(0));
            assertEquals(workspace.resolve("apps/web-b").toAbsolutePath().normalize(), startedRoots.get(1));

            // 2. 冷启动握手超时区分（jdtls 45s、rust-analyzer 35s）
            assertEquals(Duration.ofSeconds(45), LspManager.handshakeTimeoutFor("java", Duration.ofSeconds(10)));
            assertEquals(Duration.ofSeconds(35), LspManager.handshakeTimeoutFor("rust", Duration.ofSeconds(10)));

            // 3. 连续 2 次握手后秒崩触发熔断冷却，不再反复拉起第 3 次
            clientA.close();
            now.addAndGet(500L);
            LspClient clientA2 = manager.clientFor(manager.detectForFile(fileA));
            assertEquals(3, startedRoots.size());
            clientA2.close();
            now.addAndGet(500L);
            Assertions.assertThrows(IOException.class, () -> manager.clientFor(manager.detectForFile(fileA)));
            assertEquals(3, startedRoots.size(), "连续秒崩 2 次后应触发熔断，绝不拉起第 3 次");
            assertTrue(manager.isWarmUpCoolingDown("typescript"));
        }

        // 4. jdtls 自动探测 ~/.m2 与 ~/.gradle 中的 Lombok jar 注入 --jvm-arg=-javaagent
        Path javaProj = Files.createDirectories(workspace.resolve("java-lombok"));
        Files.writeString(javaProj.resolve("pom.xml"),
            "<project><properties><lombok.version>1.18.38</lombok.version></properties>"
                + "<dependencies><dependency><groupId>org.projectlombok</groupId>"
                + "<artifactId>lombok</artifactId></dependency></dependencies></project>");
        Path fakeM2 = Files.createDirectories(workspace.resolve("m2/org/projectlombok/lombok/1.18.38"));
        Path m2Jar = Files.writeString(fakeM2.resolve("lombok-1.18.38.jar"), "jar");
        Path detectedM2 = LspManager.findLombokJar(javaProj, workspace.resolve("m2"), workspace.resolve("gradle"));
        assertEquals(m2Jar, detectedM2);
        List<String> jdtlsCmd = LspManager.buildJdtlsCommand(javaProj, workspace.resolve("jdtls"), detectedM2);
        assertTrue(jdtlsCmd.contains("--jvm-arg=-javaagent:" + m2Jar.toAbsolutePath().normalize()),
            jdtlsCmd.toString());

        Path fakeGradle = Files
            .createDirectories(workspace.resolve("gradle/modules-2/files-2.1/org.projectlombok/lombok/1.18.38/abc"));
        Path gradleJar = Files.writeString(fakeGradle.resolve("lombok-1.18.38.jar"), "jar");
        Path detectedGradle =
            LspManager.findLombokJar(javaProj, workspace.resolve("empty-m2"), workspace.resolve("gradle"));
        assertEquals(gradleJar, detectedGradle);
    }

    private static void waitUntil(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(15L);
        }
        assertTrue(condition.getAsBoolean(), "等待异步条件超时（" + timeoutMs + "ms）");
    }

    private static void runJavaMockServer(InputStream in, OutputStream out, String fileUri) {
        BufferedInputStream bin = new BufferedInputStream(in);
        try {
            while (true) {
                JsonNode req = readFrame(bin);
                if (req == null) {
                    break;
                }
                String method = req.path("method").asText("");
                int id = req.path("id").asInt(-1);
                if ("initialize".equals(method)) {
                    writeFrame(out, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("capabilities", Map.of())));
                } else if ("textDocument/didOpen".equals(method)) {
                    writeFrame(out,
                        Map.of("jsonrpc", "2.0", "method", "textDocument/publishDiagnostics", "params",
                            Map.of("uri", fileUri, "version", 1, "diagnostics",
                                List.of(diag(1, 0, 0, "pre-existing semantic error")))));
                } else if ("textDocument/didChange".equals(method)) {
                    int version = req.path("params").path("textDocument").path("version").asInt(2);
                    writeFrame(out,
                        Map.of("jsonrpc", "2.0", "method", "textDocument/publishDiagnostics", "params",
                            Map.of("uri", fileUri, "version", version, "diagnostics",
                                List.of(diag(1, 0, 0, "pre-existing semantic error"),
                                    diag(1, 1, 16, "cannot find symbol unknownSymbol")))));
                } else if ("exit".equals(method)) {
                    break;
                }
            }
        } catch (IOException closed) {
            assertNotNull(closed);
        }
    }

    private static Map<String, Object> diag(int severity, int line, int character, String message) {
        return Map.of("severity", severity, "message", message, "range", Map.of("start",
            Map.of("line", line, "character", character), "end", Map.of("line", line, "character", character + 6)));
    }

    private static JsonNode readFrame(BufferedInputStream in) throws IOException {
        int length = -1;
        while (true) {
            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    break;
                }
                if (b != '\r') {
                    lineBuf.write(b);
                }
            }
            if (b == -1 && lineBuf.size() == 0) {
                return null;
            }
            String line = lineBuf.toString(StandardCharsets.US_ASCII);
            if (line.isEmpty()) {
                if (length >= 0) {
                    break;
                }
                continue;
            }
            int colon = line.indexOf(':');
            if (colon > 0 && "content-length".equals(line.substring(0, colon).strip().toLowerCase(Locale.ROOT))) {
                length = Integer.parseInt(line.substring(colon + 1).strip());
            }
        }
        byte[] body = in.readNBytes(length);
        return body.length < length ? null : MAPPER.readTree(body);
    }

    private static void writeFrame(OutputStream out, Object payload) throws IOException {
        byte[] body = MAPPER.writeValueAsBytes(payload);
        byte[] header = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        out.write(header);
        out.write(body);
        out.flush();
    }
}
