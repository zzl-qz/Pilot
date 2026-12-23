package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.JsonNode;

/**
 * 验证多模块确定性 Repo Map（<700 tokens、缓存稳定）、跨语言零配置符号与路由快速定位（<30ms）、
 * LSP 预热期即时降级与就绪后无缝优先，以及大文件/病态输入零栈溢出安全。
 */
class MultiModuleRepoMapAndSymbolNavTest {
    @TempDir
    Path workspace;

    @TempDir
    Path mirroredWorkspace;

    @Test
    void buildsDeterministicCompactMultiModuleRepoMapWithRoutesEntrypointsAndFrontend() throws Exception {
        seedMultiModuleFullStackRepo(workspace, false);
        seedMultiModuleFullStackRepo(mirroredWorkspace, true);

        RepoMapBuilder builderA = new RepoMapBuilder(new PathValidator(workspace), new RepoMapCache(256));
        RepoMapBuilder builderB = new RepoMapBuilder(new PathValidator(mirroredWorkspace), new RepoMapCache(256));

        String compact1 = builderA.buildCompactMap();
        String compact2 = builderA.buildCompactMap();
        String compactMirrored = builderB.buildCompactMap();

        assertEquals(compact1, compact2, "同工作区连续构建的紧凑 Repo Map 必须逐字节一致以稳定 Prompt Cache");
        assertEquals(compact1, compactMirrored, "不同文件创建顺序的等价多模块仓库必须产出逐字节一致的 Repo Map");
        assertTrue(compact1.length() <= RepoMapBuilder.COMPACT_MAX_CHARS,
            "紧凑 Repo Map 必须在字符预算内（<700 tokens），实际=" + compact1.length() + "\n" + compact1);

        assertTrue(compact1.contains("Modules: frontend, rover-admin, rover-gateway, rover-nameserver"), compact1);
        assertTrue(compact1.contains("rover-admin/src/main/java/com/rover/admin/AdminApplication.java"), compact1);
        assertTrue(compact1.contains("GET /api/runtime-summary -> runtimeSummary"), compact1);
        assertTrue(compact1.contains("POST /api/config/reload -> reloadConfig"), compact1);
        assertTrue(compact1.contains("GET /api/orders -> listOrders"), compact1);
        assertTrue(compact1.contains("rover-admin/src/main/resources/static/index.html"), compact1);
        assertTrue(compact1.contains("rover-admin/src/main/resources/static/dashboard.js"), compact1);
        assertTrue(compact1.contains("frontend/src/App.tsx"), compact1);

        // 标准 mode=map 也应带多模块/路由/前端结构概览且保持确定性
        String fullMap1 = builderA.build("", "", 3600);
        String fullMap2 = builderB.build("", "", 3600);
        assertEquals(fullMap1, fullMap2, "标准 Repo Map 同样必须 100% 确定性有序");
        assertTrue(fullMap1.contains("[模块]"), fullMap1);
        assertTrue(fullMap1.contains("[路由]"), fullMap1);
        assertTrue(fullMap1.contains("[前端]"), fullMap1);
    }

    @Test
    void discoversGradleCargoGoAndPythonMultiModuleLayoutsDeterministically() throws Exception {
        write(workspace, "settings.gradle.kts", "include(\":service-b\", \":service-a\", \":libs:common\")\n");
        Files.createDirectories(workspace.resolve("service-a"));
        Files.createDirectories(workspace.resolve("service-b"));
        Files.createDirectories(workspace.resolve("libs/common"));
        write(workspace, "service-a/Main.java", "public class Main { public static void main(String[] a) {} }\n");

        write(workspace, "Cargo.toml", "[workspace]\nmembers = [\"crates/*\"]\n");
        write(workspace, "crates/engine/src/lib.rs", "pub struct Engine {}\n#[get(\"/health\")]\npub fn health() {}\n");

        write(workspace, "go.mod", "module demo\n");
        write(workspace, "cmd/worker/main.go",
            "package main\nfunc main() { http.HandleFunc(\"/metrics\", metricsHandler) }\nfunc metricsHandler() {}\n");

        write(workspace, "pyproject.toml", "[project]\nname = \"demo\"\n");
        write(workspace, "analytics/__init__.py", "");
        write(workspace, "analytics/api.py", "@app.get(\"/api/stats\")\ndef get_stats():\n    return {}\n");

        RepoMapBuilder builder = new RepoMapBuilder(new PathValidator(workspace), new RepoMapCache(128));
        String map = builder.buildCompactMap();
        assertTrue(map.contains("analytics"), map);
        assertTrue(map.contains("cmd/worker"), map);
        assertTrue(map.contains("crates/engine"), map);
        assertTrue(map.contains("libs/common"), map);
        assertTrue(map.contains("service-a"), map);
        assertTrue(map.contains("service-b"), map);
        assertTrue(map.contains("GET /health -> health"), map);
        assertTrue(map.contains("ANY /metrics -> metricsHandler"), map);
        assertTrue(map.contains("GET /api/stats -> get_stats"), map);
    }

    @Test
    void fastStructuralOutlineDefinitionRouteAndReferenceLookupWorksAcrossFiveLanguagesUnder30msWarm()
        throws Exception {
        seedMultiModuleFullStackRepo(workspace, false);
        write(workspace, "py/routes.py", """
            class MetricsStore:
                def collect_metrics(self):
                    return 1

            @router.post("/api/metrics/flush")
            async def flush_metrics():
                return MetricsStore().collect_metrics()
            """);
        write(workspace, "go/server.go", """
            package server
            type GatewayServer struct{}
            func (s *GatewayServer) ServeStatus() string { return "ok" }
            func registerRoutes(r *Router) {
                r.Get("/api/go-status", handleStatus)
            }
            """);
        write(workspace, "rust/api.rs", """
            pub struct HealthState {}
            #[get("/api/rs-health")]
            pub async fn rs_health(state: &HealthState) -> &'static str { "ok" }
            """);

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace), new RepoMapCache(256));

        // 1. 单文件大纲附带 HTTP 路由标签
        String controllerOutline =
            tool.execute(Map.of("path", "rover-admin/src/main/java/com/rover/admin/AdminConfigController.java"));
        assertTrue(controllerOutline.contains("[GET /api/runtime-summary]"), controllerOutline);
        assertTrue(controllerOutline.contains("runtimeSummary"), controllerOutline);

        // 2. 跨语言路由端点与符号定义精确查找（含 kind="route" / kind="record" / kind="export"）
        String routeDef = tool.execute(Map.of("mode", "definition", "query", "/api/runtime-summary"));
        assertTrue(routeDef.contains("[route] GET /api/runtime-summary -> runtimeSummary"), routeDef);
        assertTrue(routeDef.contains("AdminConfigController.java"), routeDef);

        String allRoutes = tool.execute(Map.of("mode", "search", "kind", "route"));
        assertTrue(allRoutes.contains("/api/runtime-summary"), allRoutes);
        assertTrue(allRoutes.contains("/api/orders"), allRoutes);
        assertTrue(allRoutes.contains("/api/metrics/flush"), allRoutes);
        assertTrue(allRoutes.contains("/api/go-status"), allRoutes);
        assertTrue(allRoutes.contains("/api/rs-health"), allRoutes);

        String recordDef = tool.execute(Map.of("mode", "definition", "query", "RuntimeSummary", "kind", "record"));
        assertTrue(recordDef.contains("RuntimeSummary.java") && recordDef.contains("[record]"), recordDef);

        String tsExportDef =
            tool.execute(Map.of("mode", "definition", "query", "fetchRuntimeSummary", "kind", "export"));
        assertTrue(tsExportDef.contains("frontend/src/api.ts"), tsExportDef);

        String pyDef = tool.execute(Map.of("mode", "definition", "query", "collect_metrics"));
        assertTrue(pyDef.contains("py/routes.py"), pyDef);

        String goDef = tool.execute(Map.of("mode", "definition", "query", "ServeStatus"));
        assertTrue(goDef.contains("go/server.go"), goDef);

        String rsDef = tool.execute(Map.of("mode", "definition", "query", "rs_health"));
        assertTrue(rsDef.contains("rust/api.rs"), rsDef);

        // 3. 预热缓存后验证 definition / references / outline 均在 <30ms 内完成
        long startDef = System.nanoTime();
        String warmDef = tool.execute(Map.of("mode", "definition", "query", "RuntimeSummary"));
        long defMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startDef);
        assertTrue(warmDef.contains("RuntimeSummary.java"), warmDef);
        assertTrue(defMs < 30L, "热缓存结构定义查找应 <30ms，实际=" + defMs + "ms");

        // 预热懒加载的 CodeIndex（此前仅调用了 outline/definition/search），再测量热缓存引用查找耗时
        assertTrue(tool.execute(Map.of("mode", "references", "query", "RuntimeSummary"))
            .contains("AdminConfigController.java"));
        long startRef = System.nanoTime();
        String warmRef = tool.execute(Map.of("mode", "references", "query", "RuntimeSummary"));
        long refMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startRef);
        assertTrue(warmRef.contains("AdminConfigController.java"), warmRef);
        assertTrue(refMs < 30L, "热缓存跨文件引用查找应 <30ms，实际=" + refMs + "ms");
    }

    @Test
    void fallsBackInstantlyWhileLspWarmsUpAndPrefersLspOnceReady() throws Exception {
        Path javaFile = write(workspace, "src/main/java/demo/OrderService.java", """
            package demo;
            public class OrderService {
                public void createOrder() {}
            }
            """);
        write(workspace, "src/main/java/demo/OrderCaller.java", """
            package demo;
            public class OrderCaller {
                void run(OrderService svc) {
                    svc.createOrder();
                }
            }
            """);
        String fileUri = javaFile.toRealPath().toUri().toString();

        CountDownLatch warmEntered = new CountDownLatch(1);
        CountDownLatch releaseWarm = new CountDownLatch(1);
        PipedOutputStream clientToServer = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServer, 65536);
        PipedOutputStream serverToClient = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClient, 65536);

        Thread server =
            Thread.ofVirtual().name("mock-nav-lsp").start(() -> runNavMockServer(serverIn, serverToClient, fileUri));

        try (LspManager manager =
            new LspManager(workspace, lang -> "java".equals(lang) ? List.of("mock-jdtls") : List.of(),
                Duration.ofSeconds(5), (ws, spec, timeout) -> {
                    warmEntered.countDown();
                    try {
                        assertTrue(releaseWarm.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", e);
                    }
                    return LspClient.connectStreams(ws, clientIn, clientToServer, timeout);
                }, System::currentTimeMillis, 60_000L, 30_000L)) {

            PathValidator paths = new PathValidator(workspace);
            LspTool lspTool = new LspTool(paths, manager);
            CodeSymbolTool symbolTool = new CodeSymbolTool(paths, new RepoMapCache(128), manager);

            assertTrue(manager.warmUpAsync(javaFile));
            assertTrue(warmEntered.await(3, TimeUnit.SECONDS));
            assertWarmingFallbacksAreInstant(lspTool, symbolTool);

            releaseWarm.countDown();
            awaitLspRunning(manager, javaFile);
            assertLiveLspPreferred(lspTool, symbolTool);
        } finally {
            releaseWarm.countDown();
            server.interrupt();
        }
    }

    private static void assertWarmingFallbacksAreInstant(LspTool lspTool, CodeSymbolTool symbolTool) {
        long t0 = System.nanoTime();
        String warmingSymbols =
            lspTool.execute(Map.of("action", "document_symbols", "path", "src/main/java/demo/OrderService.java"));
        String warmingDef = lspTool.execute(
            Map.of("action", "definition", "path", "src/main/java/demo/OrderCaller.java", "line", 4, "character", 15));
        String warmingRefs = lspTool.execute(
            Map.of("action", "references", "path", "src/main/java/demo/OrderCaller.java", "line", 4, "character", 15));
        String warmingCodeSymbol = symbolTool.execute(Map.of("path", "src/main/java/demo/OrderService.java"));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        assertTrue(elapsedMs < 500L, "LSP 预热期必须零阻塞降级，实际耗时 " + elapsedMs + "ms");
        assertTrue(warmingSymbols.contains("LSP 正在后台预热") && warmingSymbols.contains("createOrder"), warmingSymbols);
        assertTrue(warmingDef.contains("LSP 正在后台预热") && warmingDef.contains("OrderService.java:3"), warmingDef);
        assertTrue(warmingRefs.contains("LSP 正在后台预热") && warmingRefs.contains("OrderCaller.java"), warmingRefs);
        assertTrue(warmingCodeSymbol.contains("createOrder") && !warmingCodeSymbol.contains("LSP 文档符号"),
            warmingCodeSymbol);
    }

    private static void awaitLspRunning(LspManager manager, Path javaFile) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline && manager.runningClientFor(javaFile) == null) {
            Thread.sleep(15L);
        }
        assertTrue(manager.runningClientFor(javaFile) != null, "LSP 应已完成热启动");
    }

    private static void assertLiveLspPreferred(LspTool lspTool, CodeSymbolTool symbolTool) {
        String liveOutline = symbolTool.execute(Map.of("path", "src/main/java/demo/OrderService.java"));
        assertTrue(liveOutline.contains("LSP 文档符号") && liveOutline.contains("lspSemanticCreateOrder"), liveOutline);

        String liveSearch = symbolTool.execute(Map.of("mode", "definition", "query", "OrderService"));
        assertTrue(liveSearch.contains("工作区符号") && liveSearch.contains("LspOrderService"), liveSearch);

        String liveLspDef = lspTool.execute(
            Map.of("action", "definition", "path", "src/main/java/demo/OrderCaller.java", "line", 4, "character", 15));
        assertTrue(liveLspDef.contains("定义位置") && liveLspDef.contains("OrderService.java:3:17"), liveLspDef);
    }

    @Test
    void handlesHugeStringsMinifiedSingleLinesAndPathologicalSignaturesWithoutStackOverflow() throws Exception {
        // 1. 含 60KB 转义引号与注释符号的超长字符串字面量（曾触发递归分支正则 StackOverflowError）
        String escapedChunk = "\\\"src/**\\\" https://example.com /* not comment */ = => ";
        String hugeString = escapedChunk.repeat(1_200);
        write(workspace, "src/HugeLiteral.java",
            "public class HugeLiteral {\n" + "    private static final String PAYLOAD = \"" + hugeString + "\";\n"
                + "    public void safeMethodAfterHugeLiteral() {}\n" + "}\n");

        // 2. 120KB 单行压缩 JS 产物与病态超长非方法行
        String longCallLine = "const a=" + "\"x\\\"y\",".repeat(15_000) + "z=1;\n";
        write(workspace, "web/bundle.js", longCallLine + "export function readableAfterMinified() { return 1; }\n");

        String pathologicalJava = "    " + "TypeA ".repeat(300) + "notAMethod(int a, int b)\n";
        write(workspace, "src/Pathological.java",
            "public class Pathological {\n" + pathologicalJava + "    public void realMethod() {}\n}\n");

        PathValidator paths = new PathValidator(workspace);
        CodeSymbolTool tool = new CodeSymbolTool(paths, new RepoMapCache(64));
        RepoMapBuilder builder = new RepoMapBuilder(paths, new RepoMapCache(64));

        long t0 = System.nanoTime();
        String javaOutline = tool.execute(Map.of("path", "src/HugeLiteral.java"));
        String jsOutline = tool.execute(Map.of("path", "web/bundle.js"));
        String pathoOutline = tool.execute(Map.of("path", "src/Pathological.java"));
        String search = tool.execute(Map.of("mode", "definition", "query", "safeMethodAfterHugeLiteral"));
        String compact = builder.buildCompactMap();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        assertTrue(javaOutline.contains("safeMethodAfterHugeLiteral"), javaOutline);
        assertTrue(jsOutline.contains("readableAfterMinified"), jsOutline);
        assertTrue(pathoOutline.contains("realMethod"), pathoOutline);
        assertTrue(search.contains("src/HugeLiteral.java"), search);
        assertTrue(compact.contains("HugeLiteral"), compact);
        assertTrue(elapsedMs < 1_000L, "大文件与病态行扫描必须线性完成且零栈溢出，实际=" + elapsedMs + "ms");
    }

    @Test
    void balancesLargePnpmMonorepoWithoutAlphabeticalStarvationAndMarksPartialWhenCapped() throws Exception {
        write(workspace, "pnpm-workspace.yaml", """
            packages:
              - 'apps/*'
              - "packages/*"
              - '!apps/legacy'
              - '!**/fixtures/**'
            """);
        write(workspace, "package.json", "{\"name\":\"rst_frontend\"}\n");
        write(workspace, "apps/cb_erp_web/package.json", "{\"name\":\"cb_erp_web\"}\n");
        write(workspace, "apps/crm_web/package.json", "{\"name\":\"crm_web\"}\n");
        write(workspace, "packages/ui/package.json", "{\"name\":\"ui\"}\n");
        write(workspace, "apps/legacy/package.json", "{\"name\":\"legacy\"}\n");
        write(workspace, "apps/fixtures/sample/package.json", "{\"name\":\"sample\"}\n");

        // 构造超大前排子应用 apps/cb_erp_web（1800 文件）+ apps/crm_web（800 文件）+ packages/ui（200 文件）
        write(workspace, "apps/cb_erp_web/index.html", "<html><body>ERP</body></html>\n");
        write(workspace, "apps/cb_erp_web/src/App.tsx", "export function ErpApp() { return null; }\n");
        for (int i = 0; i < 1800; i++) {
            write(workspace, String.format("apps/cb_erp_web/src/mod_%04d.ts", i),
                "export function erpFn" + i + "() { return " + i + "; }\n");
        }
        write(workspace, "apps/crm_web/index.html", "<html><body>CRM</body></html>\n");
        write(workspace, "apps/crm_web/src/App.vue", """
            <template><div>CRM</div></template>
            <script setup lang="ts">
            export function CrmMailApp() { return true; }
            </script>
            """);
        for (int i = 0; i < 800; i++) {
            write(workspace, String.format("apps/crm_web/src/crm_%04d.ts", i),
                "export function crmFn" + i + "() { return " + i + "; }\n");
        }
        write(workspace, "packages/ui/src/Button.mts", "export function SharedButton() { return 'btn'; }\n");
        for (int i = 0; i < 200; i++) {
            write(workspace, String.format("packages/ui/src/ui_%04d.ts", i),
                "export function uiFn" + i + "() { return " + i + "; }\n");
        }
        write(workspace, "apps/legacy/src/Old.ts", "export function legacyOnly() {}\n");

        PathValidator paths = new PathValidator(workspace);
        RepoMapBuilder builder = new RepoMapBuilder(paths, new RepoMapCache(4096));
        String compact = builder.buildCompactMap();

        assertTrue(compact.contains("Modules: apps/cb_erp_web, apps/crm_web, packages/ui"), compact);
        String modulesLine = compact.lines().filter(l -> l.startsWith("Modules:")).findFirst().orElse("");
        assertTrue(!modulesLine.contains("apps/legacy"), "pnpm-workspace.yaml !negation 必须生效: " + modulesLine);
        assertTrue(!modulesLine.contains("fixtures"), "pnpm-workspace.yaml !**/fixtures/** 必须生效: " + modulesLine);

        int frontendIdx = compact.indexOf("\nFrontend:");
        int coreIdx = compact.indexOf("\nCore Symbols:");
        assertTrue(frontendIdx > 0 && coreIdx > frontendIdx, compact);
        String frontendSection = compact.substring(frontendIdx, coreIdx);
        String coreSection = compact.substring(coreIdx);
        assertTrue(frontendSection.contains("apps/cb_erp_web/") && frontendSection.contains("apps/crm_web/"),
            "Frontend 段必须按模块轮询覆盖两个子应用:\n" + frontendSection);
        assertTrue(coreSection.contains("apps/cb_erp_web/") && coreSection.contains("apps/crm_web/"),
            "Core Symbols 段必须按模块轮询覆盖两个子应用:\n" + coreSection);

        // 触发扫描上限（cap = 300 < 2800）时：每个模块仍拿到保底配额且头部明确标注 partial
        RepoMapBuilder cappedBuilder = new RepoMapBuilder(paths, new RepoMapCache(512), 300);
        String partial = cappedBuilder.buildCompactMap();
        assertTrue(partial.contains("(partial; scope with code_symbol path=...)"), partial);
        assertTrue(partial.contains("apps/crm_web/") && partial.contains("apps/cb_erp_web/"),
            "达上限时仍须均衡扫描两个子应用，不得饿死 apps/crm_web:\n" + partial);
    }

    private void seedMultiModuleFullStackRepo(Path root, boolean reverseOrder) throws Exception {
        List<Map.Entry<String, String>> files = new ArrayList<>(multiModuleBackendFixtures());
        files.addAll(multiModuleFrontendFixtures());
        List<Map.Entry<String, String>> ordered = reverseOrder ? files.reversed() : files;
        for (Map.Entry<String, String> entry : ordered) {
            write(root, entry.getKey(), entry.getValue());
        }
    }

    private static List<Map.Entry<String, String>> multiModuleBackendFixtures() {
        return List.of(
            Map.entry("pom.xml",
                "<project><modules><module>rover-nameserver</module><module>rover-gateway</module>"
                    + "<module>rover-admin</module></modules></project>\n"),
            Map.entry("rover-nameserver/src/main/java/com/rover/ns/NameserverApp.java",
                "package com.rover.ns;\npublic class NameserverApp {\n    public static void main(String[] args) {}\n}\n"),
            Map.entry("rover-gateway/src/main/java/com/rover/gw/GatewayServer.java",
                "package com.rover.gw;\npublic class GatewayServer {\n    public static void main(String[] args) {}\n"
                    + "    public void routeRequest() {}\n}\n"),
            Map.entry("rover-admin/src/main/java/com/rover/admin/AdminApplication.java",
                "package com.rover.admin;\n@SpringBootApplication\npublic class AdminApplication {\n"
                    + "    public static void main(String[] args) {}\n}\n"),
            Map.entry("rover-admin/src/main/java/com/rover/admin/RuntimeSummary.java",
                "package com.rover.admin;\npublic record RuntimeSummary(String status, int activeRoutes) {}\n"),
            Map.entry("rover-admin/src/main/java/com/rover/admin/AdminConfigController.java", """
                package com.rover.admin;
                @RestController
                @RequestMapping("/api")
                public class AdminConfigController {
                    private final ConfigService configService;
                    @GetMapping("/runtime-summary")
                    public RuntimeSummary runtimeSummary() {
                        return configService.summarize();
                    }
                    @PostMapping("/config/reload")
                    public void reloadConfig() {
                        configService.reload();
                    }
                }
                """), Map.entry("rover-admin/src/main/java/com/rover/admin/ConfigService.java", """
                package com.rover.admin;
                @Service
                public class ConfigService {
                    public RuntimeSummary summarize() { return new RuntimeSummary("UP", 3); }
                    public void reload() {}
                }
                """));
    }

    private static List<Map.Entry<String, String>> multiModuleFrontendFixtures() {
        return List.of(
            Map.entry("rover-admin/src/main/resources/static/index.html",
                "<!doctype html><html><body></body></html>\n"),
            Map.entry("rover-admin/src/main/resources/static/dashboard.js",
                "export async function loadDashboard() {\n    return fetch('/api/runtime-summary');\n}\n"),
            Map.entry("frontend/package.json", "{\"name\":\"frontend\"}\n"),
            Map.entry("frontend/src/App.tsx", "export function App() {\n    return null;\n}\n"),
            Map.entry("frontend/src/api.ts",
                "export const fetchRuntimeSummary = async () => fetch('/api/runtime-summary');\n"
                    + "app.get('/api/orders', listOrders);\n"));
    }

    private static Path write(Path root, String relativePath, String content) throws Exception {
        Path target = root.resolve(relativePath);
        Files.createDirectories(target.getParent());
        return Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    private static void runNavMockServer(PipedInputStream in, PipedOutputStream out, String fileUri) {
        BufferedInputStream bin = new BufferedInputStream(in);
        try {
            while (true) {
                JsonNode req = LspClientTest.readFrame(bin);
                if (req == null) {
                    return;
                }
                String method = req.path("method").asText("");
                int id = req.path("id").asInt(-1);
                if ("initialize".equals(method)) {
                    LspClientTest.writeFrame(out,
                        Map.of("jsonrpc", "2.0", "id", id, "result",
                            Map.of("capabilities", Map.of("definitionProvider", true, "referencesProvider", true,
                                "documentSymbolProvider", true, "workspaceSymbolProvider", true))));
                } else if ("textDocument/documentSymbol".equals(method)) {
                    LspClientTest.writeFrame(out,
                        Map.of("jsonrpc", "2.0", "id", id, "result",
                            List.of(Map.of("name", "lspSemanticCreateOrder", "kind", 6, "range",
                                Map.of("start", Map.of("line", 2, "character", 4), "end",
                                    Map.of("line", 2, "character", 30)),
                                "selectionRange", Map.of("start", Map.of("line", 2, "character", 16), "end",
                                    Map.of("line", 2, "character", 27))))));
                } else if ("workspace/symbol".equals(method)) {
                    LspClientTest.writeFrame(out,
                        Map.of("jsonrpc", "2.0", "id", id, "result",
                            List.of(Map.of("name", "LspOrderService", "kind", 5, "location",
                                Map.of("uri", fileUri, "range", Map.of("start", Map.of("line", 1, "character", 0),
                                    "end", Map.of("line", 1, "character", 20)))))));
                } else if ("textDocument/definition".equals(method)) {
                    LspClientTest.writeFrame(out,
                        Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("uri", fileUri, "range", Map.of("start",
                            Map.of("line", 2, "character", 16), "end", Map.of("line", 2, "character", 27)))));
                } else if ("shutdown".equals(method)) {
                    LspClientTest.writeFrame(out, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of()));
                } else if ("exit".equals(method)) {
                    return;
                }
            }
        } catch (IOException closed) {
            assertNotNull(closed);
        }
    }
}
