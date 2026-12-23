package com.pilot.server.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.code.LocalCodeChecker;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class IdeIntelligenceServiceTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path workspace;

    @Test
    void searchEverywhereRanksCamelCaseMatchesParsesLineJumpAndSkipsNoisyDirs() throws Exception {
        Path cmdDir = Files.createDirectories(workspace.resolve("src/main/java/com/acme/cmd"));
        Files.writeString(cmdDir.resolve("CommandTaskManager.java"), """
            package com.acme.cmd;

            public class CommandTaskManager {
                public void startCommandTask() {
                }
            }
            """);
        Files.writeString(cmdDir.resolve("OrderService.java"), """
            package com.acme.cmd;

            public class OrderService {
                public void createOrder() {}
            }
            """);
        Files.createDirectories(workspace.resolve("node_modules/pkg"));
        Files.writeString(workspace.resolve("node_modules/pkg/CommandTaskManager.js"), "class CommandTaskManager {}");
        Files.createDirectories(workspace.resolve(".git"));
        Files.writeString(workspace.resolve(".git/CommandTaskManager"), "ignored");
        Files.createDirectories(workspace.resolve(".pilot"));
        Files.writeString(workspace.resolve(".pilot/CommandTaskManager.java"), "class CommandTaskManager {}");
        Files.createDirectories(workspace.resolve("target/classes"));
        Files.writeString(workspace.resolve("target/classes/CommandTaskManager.java"), "class CommandTaskManager {}");

        try (IdeIntelligenceService service = new IdeIntelligenceService(noLspBridge(), LocalCodeChecker::installed)) {
            var cmt = service.searchEverywhere(workspace, "CMT", "all", 20);
            assertFalse(cmt.items().isEmpty());
            assertTrue(cmt.items().stream()
                .anyMatch(item -> "file".equals(item.type()) && item.path().endsWith("CommandTaskManager.java")));
            assertTrue(cmt.items().stream()
                .anyMatch(item -> "symbol".equals(item.type()) && "CommandTaskManager".equals(item.name())));
            assertTrue(cmt.items().stream().noneMatch(item -> item.path().contains("node_modules")
                || item.path().contains(".git") || item.path().contains(".pilot") || item.path().contains("target")));

            var ctmAll = service.searchEverywhere(workspace, "CTM", "all", 20);
            assertEquals("CommandTaskManager", ctmAll.items().getFirst().name());
            assertEquals("CommandTaskManager.java", ctmAll.items().get(1).name());

            var ctmFiles = service.searchEverywhere(workspace, "CTM", "files", 20);
            assertEquals("CommandTaskManager.java", ctmFiles.items().getFirst().name());

            var multiToken = service.searchEverywhere(workspace, "command manager", "all", 20);
            assertTrue(multiToken.items().stream().anyMatch(item -> "CommandTaskManager".equals(item.name())));
            assertTrue(multiToken.items().stream().anyMatch(item -> "CommandTaskManager.java".equals(item.name())));

            var lineJump = service.searchEverywhere(workspace, "OrderService.java:42:7", "files", 10);
            assertEquals(42, lineJump.targetLine());
            assertEquals(7, lineJump.targetColumn());
            assertEquals(1, lineJump.items().size());
            assertEquals(42, lineJump.items().getFirst().line());
            assertEquals(7, lineJump.items().getFirst().column());

            var windowsSlash = service.searchEverywhere(workspace,
                "src\\main\\java\\com\\acme\\cmd\\OrderService.java#L19", "files", 10);
            assertEquals(19, windowsSlash.targetLine());
            assertFalse(windowsSlash.items().isEmpty());
            assertEquals("src/main/java/com/acme/cmd/OrderService.java", windowsSlash.items().getFirst().path());

            assertThrows(IllegalArgumentException.class,
                () -> service.searchEverywhere(workspace, "CTM", "invalid_scope", 10));
        }
    }

    @Test
    void extractsJavaTypeScriptAndPythonOutlines() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/App.java"), """
            public interface AppContract {
                String DEFAULT_MODE = "ide";
                void executeContract(String id);
            }
            """);
        Files.writeString(workspace.resolve("src/AppImpl.java"), """
            public class AppImpl {
                public static final int MAX_TASKS = 16;
                public void run() {
                }
                @Test
                void verifiesRun() {
                }
            }
            """);
        Files.writeString(workspace.resolve("src/view.ts"), """
            export interface UserCard {
                id: string;
            }
            export class UserController {
                loadUser(id: string) {
                    return id;
                }
            }
            export const formatUser = (name: string) => {
                return name;
            };
            """);
        Files.writeString(workspace.resolve("src/worker.py"), """
            class JobRunner:
                def execute(self):
                    return True

            def test_runner():
                assert True
            """);

        try (IdeIntelligenceService service = new IdeIntelligenceService(noLspBridge(), LocalCodeChecker::installed)) {
            var contractOutline = service.outline(workspace, "src\\App.java");
            assertEquals("java", contractOutline.language());
            assertEquals("src/App.java", contractOutline.path());
            assertTrue(contractOutline.symbols().stream()
                .anyMatch(s -> "AppContract".equals(s.name()) && "interface".equals(s.kind())));
            assertTrue(contractOutline.symbols().stream()
                .anyMatch(s -> "executeContract".equals(s.name()) && "AppContract".equals(s.containerName())));

            var javaOutline = service.outline(workspace, "src/AppImpl.java");
            assertEquals("java", javaOutline.language());
            assertTrue(
                javaOutline.symbols().stream().anyMatch(s -> "AppImpl".equals(s.name()) && "class".equals(s.kind())));
            assertTrue(javaOutline.symbols().stream()
                .anyMatch(s -> "MAX_TASKS".equals(s.name()) && "constant".equals(s.kind())));
            assertTrue(javaOutline.symbols().stream()
                .anyMatch(s -> "run".equals(s.name()) && "AppImpl".equals(s.containerName())));
            assertTrue(javaOutline.symbols().stream()
                .anyMatch(s -> "verifiesRun".equals(s.name()) && "test".equals(s.kind())));

            var tsOutline = service.outline(workspace, "src/view.ts");
            assertTrue(tsOutline.symbols().stream()
                .anyMatch(s -> "UserCard".equals(s.name()) && "interface".equals(s.kind())));
            assertTrue(tsOutline.symbols().stream()
                .anyMatch(s -> "loadUser".equals(s.name()) && "UserController".equals(s.containerName())));
            assertTrue(tsOutline.symbols().stream().anyMatch(s -> "formatUser".equals(s.name())));

            var pyOutline = service.outline(workspace, "src/worker.py");
            assertTrue(pyOutline.symbols().stream()
                .anyMatch(s -> "execute".equals(s.name()) && "JobRunner".equals(s.containerName())));
            assertTrue(
                pyOutline.symbols().stream().anyMatch(s -> "test_runner".equals(s.name()) && "test".equals(s.kind())));
        }
    }

    @Test
    void extractsGoRustCssAndJsonFallbackOutlines() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/server.go"), """
            package main

            type Handler struct {
                Port int
            }

            func (h *Handler) ServeHTTP() {
            }

            func StartServer() {
            }
            """);
        Files.writeString(workspace.resolve("src/engine.rs"), """
            pub struct Engine {
                ready: bool,
            }

            impl Engine {
                pub fn start(&self) {
                }
            }

            #[test]
            fn test_start() {
            }
            """);
        Files.writeString(workspace.resolve("src/theme.css"), """
            :root {
                --accent-primary: #2563eb;
            }
            @keyframes pulseGlow {
                from { opacity: 0.4; }
            }
            .editor-shell {
                display: flex;
            }
            """);
        Files.writeString(workspace.resolve("package.json"), """
            {
              "name": "pilot-ide",
              "scripts": {
                "build": "vite build"
              }
            }
            """);

        try (IdeIntelligenceService service = new IdeIntelligenceService(noLspBridge(), LocalCodeChecker::installed)) {
            var goOutline = service.outline(workspace, "src/server.go");
            assertTrue(
                goOutline.symbols().stream().anyMatch(s -> "Handler".equals(s.name()) && "struct".equals(s.kind())));
            assertTrue(goOutline.symbols().stream()
                .anyMatch(s -> "ServeHTTP".equals(s.name()) && "Handler".equals(s.containerName())));
            assertTrue(goOutline.symbols().stream()
                .anyMatch(s -> "StartServer".equals(s.name()) && "function".equals(s.kind())));

            var rustOutline = service.outline(workspace, "src/engine.rs");
            assertTrue(
                rustOutline.symbols().stream().anyMatch(s -> "Engine".equals(s.name()) && "struct".equals(s.kind())));
            assertTrue(rustOutline.symbols().stream()
                .anyMatch(s -> "start".equals(s.name()) && "Engine".equals(s.containerName())));
            assertTrue(
                rustOutline.symbols().stream().anyMatch(s -> "test_start".equals(s.name()) && "test".equals(s.kind())));

            var cssOutline = service.outline(workspace, "src/theme.css");
            assertTrue(cssOutline.symbols().stream().anyMatch(s -> "--accent-primary".equals(s.name())));
            assertTrue(cssOutline.symbols().stream()
                .anyMatch(s -> "pulseGlow".equals(s.name()) && "keyframes".equals(s.kind())));
            assertTrue(cssOutline.symbols().stream().anyMatch(s -> ".editor-shell".equals(s.name())));

            var jsonOutline = service.outline(workspace, "package.json");
            assertTrue(
                jsonOutline.symbols().stream().anyMatch(s -> "scripts".equals(s.name()) && "key".equals(s.kind())));
            assertTrue(jsonOutline.symbols().stream()
                .anyMatch(s -> "build".equals(s.name()) && "scripts".equals(s.containerName())));
        }
    }

    @Test
    void symbolCacheReusesUnchangedFilesAndInvalidatesOnModifyOrDelete() throws Exception {
        Path file = workspace.resolve("Demo.java");
        Files.writeString(file, """
            public class AlphaService {
                public void firstMethod() {
                }
            }
            """);

        AtomicLong clock = new AtomicLong(1_000L);
        WorkspaceSymbolCache cache = new WorkspaceSymbolCache(new MultiLanguageSymbolExtractor(), 3_000L, clock::get);
        try (IdeIntelligenceService service =
            new IdeIntelligenceService(noLspBridge(), LocalCodeChecker::installed, cache)) {
            var first = service.searchEverywhere(workspace, "AlphaService", "symbols", 10);
            assertEquals(1, first.items().size());
            long parsesAfterFirst = service.cacheParseCount(workspace);
            assertEquals(1L, parsesAfterFirst);
            assertEquals(1L, cache.walkCount(workspace));

            // 未修改且在 TTL 内二次检索直接命中快照缓存，walk 与 parse 计数均不增加
            var second = service.searchEverywhere(workspace, "firstMethod", "symbols", 10);
            assertEquals(1, second.items().size());
            assertEquals(parsesAfterFirst, service.cacheParseCount(workspace));
            assertEquals(1L, cache.walkCount(workspace));

            // 修改文件内容与 mtime 并显式失效缓存后，立刻重新提取新符号
            Files.writeString(file, """
                public class BetaService {
                    public void secondMethod() {
                    }
                }
                """);
            Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(5)));
            service.invalidateWorkspaceCache(workspace);
            var third = service.searchEverywhere(workspace, "BetaService", "symbols", 10);
            assertEquals(1, third.items().size());
            assertEquals(parsesAfterFirst + 1, service.cacheParseCount(workspace));
            assertTrue(service.searchEverywhere(workspace, "AlphaService", "symbols", 10).items().isEmpty());

            // 删除文件后经 TTL 过期自动清理缓存
            Files.delete(file);
            clock.addAndGet(3_001L);
            assertTrue(service.searchEverywhere(workspace, "BetaService", "symbols", 10).items().isEmpty());
        }
    }

    @Test
    void skipsArbitraryHiddenCacheDirsAndDoesNotTreatThrowNewAsJavaMethod() throws Exception {
        Path hidden = Files.createDirectories(workspace.resolve(".tmp-check/nested"));
        Files.writeString(hidden.resolve("Noise.java"), "public class Noise {}");
        Path real = Files.createDirectories(workspace.resolve("src"));
        Files.writeString(real.resolve("Guard.java"), """
            public class Guard {
                public void check(boolean ok) {
                    if (!ok) {
                        throw new IllegalStateException("boom");
                    }
                    return;
                }
            }
            """);

        try (IdeIntelligenceService service = new IdeIntelligenceService(noLspBridge(), LocalCodeChecker::installed)) {
            var se = service.searchEverywhere(workspace, "Noise", "all", 10);
            assertTrue(se.items().isEmpty(), ".tmp-check 等隐藏临时目录不应进入工作区符号索引");

            var outline = service.outline(workspace, "src/Guard.java");
            assertTrue(outline.symbols().stream().anyMatch(s -> "check".equals(s.name())));
            assertTrue(outline.symbols().stream().noneMatch(s -> "IllegalStateException".equals(s.name())),
                "throw new IllegalStateException(...) 不应被误判为 Java 方法大纲");
        }
    }

    @Test
    void findInFilesSupportsCaseWholeWordRegexGlobAndPreviewLines() throws Exception {
        Path src = Files.createDirectories(workspace.resolve("src"));
        Files.writeString(src.resolve("OrderService.java"), """
            class OrderService {
                void processOrder() {
                    int orderTotal = 100;
                    int order = 1;
                }
            }
            """);
        Files.writeString(src.resolve("notes.md"), "Order notes\n");

        try (IdeIntelligenceService service = new IdeIntelligenceService(noLspBridge(), LocalCodeChecker::installed)) {
            var validator = new PathValidator(workspace);
            var whole = IdeTextSearch.search(validator, service.symbolCache(), "order",
                new IdeTextSearch.SearchOptions(true, true, false, "*.java", 50));
            assertEquals(1, whole.totalMatches());
            assertEquals(4, whole.items().get(0).line());
            assertFalse(whole.items().get(0).beforeLines().isEmpty());

            var regexRes = IdeTextSearch.search(validator, service.symbolCache(), "order\\w+",
                new IdeTextSearch.SearchOptions(false, false, true, "", 50));
            assertEquals(2, regexRes.totalMatches());
            assertEquals(1, regexRes.fileCount());

            var crossFile = IdeTextSearch.search(validator, service.symbolCache(), "order",
                new IdeTextSearch.SearchOptions(false, false, false, "", 50));
            assertEquals(5, crossFile.totalMatches());
            assertEquals(2, crossFile.fileCount());
        }
    }

    @Test
    void ideFileOperationsCreateRenameDeleteAndBlockProtectedPaths() throws Exception {
        var validator = new PathValidator(workspace);
        var dirRes = IdeFileOperations.create(validator, "src/newpkg", true);
        assertTrue(dirRes.directory());
        assertTrue(Files.isDirectory(workspace.resolve("src/newpkg")));

        var fileRes = IdeFileOperations.create(validator, "src/newpkg/Helper.java", false);
        assertFalse(fileRes.directory());
        assertTrue(Files.isRegularFile(workspace.resolve("src/newpkg/Helper.java")));

        var renamed = IdeFileOperations.rename(validator, "src/newpkg/Helper.java", "src/newpkg/Utils.java");
        assertEquals("src/newpkg/Utils.java", renamed.path());
        assertFalse(Files.exists(workspace.resolve("src/newpkg/Helper.java")));
        assertTrue(Files.isRegularFile(workspace.resolve("src/newpkg/Utils.java")));

        IdeFileOperations.delete(validator, "src/newpkg");
        assertFalse(Files.exists(workspace.resolve("src/newpkg")));

        assertThrows(WorkspaceViolationException.class,
            () -> IdeFileOperations.create(validator, ".pilot/evil.txt", false));
        assertThrows(WorkspaceViolationException.class, () -> IdeFileOperations.delete(validator, ".git/config"));
        assertThrows(WorkspaceViolationException.class,
            () -> IdeFileOperations.create(validator, "../outside.txt", false));
    }

    @Test
    void definitionAndReferencesPreferLspAndGracefullyFallbackToIndexEngine() throws Exception {
        Path srcDir = Files.createDirectories(workspace.resolve("src"));
        Path defFile = srcDir.resolve("BillingService.java");
        Path callerFile = srcDir.resolve("CheckoutController.java");
        Files.writeString(defFile, """
            public class BillingService {
                public int calculateTax(int amount) {
                    return amount / 10;
                }
            }
            """);
        Files.writeString(callerFile, """
            public class CheckoutController {
                // calculateTax inside comment should not match
                private final String note = "calculateTax inside string";
                public int run(BillingService billing) {
                    int calculateTaxHelper = 1;
                    return billing.calculateTax(100) + calculateTaxHelper;
                }
            }
            """);

        // 1. LSP 命中时优先返回 engine = "lsp"
        String defUri = defFile.toRealPath().toUri().toString();
        LspNavigationBridge lspWorking = new LspNavigationBridge((validator, file, line, col, refs) -> JSON.readTree(
            """
                [{"targetUri":"%s","targetSelectionRange":{"start":{"line":1,"character":15},"end":{"line":1,"character":27}}}]
                """
                .formatted(defUri)));
        try (IdeIntelligenceService service = new IdeIntelligenceService(lspWorking, LocalCodeChecker::installed)) {
            var def = service.definition(workspace, "src/CheckoutController.java", 6, 28, null);
            assertEquals("lsp", def.engine());
            assertEquals("calculateTax", def.symbol());
            assertEquals(1, def.locations().size());
            assertEquals("src/BillingService.java", def.locations().getFirst().path());
            assertEquals(2, def.locations().getFirst().line());
            assertEquals(16, def.locations().getFirst().column());
            assertTrue(def.locations().getFirst().preview().contains("calculateTax"));
        }

        // 2. LSP 抛出异常时无缝降级到 index 引擎并触发冷却，避免重复阻塞
        AtomicInteger lspAttempts = new AtomicInteger();
        LspNavigationBridge lspBroken = new LspNavigationBridge((validator, file, line, col, refs) -> {
            lspAttempts.incrementAndGet();
            throw new IOException("simulated lsp failure");
        });
        try (IdeIntelligenceService service = new IdeIntelligenceService(lspBroken, LocalCodeChecker::installed)) {
            var def = service.definition(workspace, "src/CheckoutController.java", 6, 28, null);
            assertEquals("index", def.engine());
            assertEquals("calculateTax", def.symbol());
            assertEquals(1, def.locations().size());
            assertEquals("src/BillingService.java", def.locations().getFirst().path());
            assertEquals(2, def.locations().getFirst().line());

            var refs = service.references(workspace, "src/CheckoutController.java", 6, 28, null);
            assertEquals("index", refs.engine());
            assertEquals(1, lspAttempts.get(), "失败冷却期内不应反复重试已失效的 LSP");
            assertEquals(2, refs.locations().size(), "仅命中定义与真实调用，排除注释、字符串与 calculateTaxHelper 局部前缀");
            assertTrue(refs.locations().stream()
                .anyMatch(loc -> "src/BillingService.java".equals(loc.path()) && "definition".equals(loc.kind())));
            assertTrue(refs.locations().stream().anyMatch(loc -> "src/CheckoutController.java".equals(loc.path())
                && loc.line() == 6 && "reference".equals(loc.kind())));

            // 局部声明回退：跳转到本地变量 calculateTaxHelper
            var localDef = service.definition(workspace, "src/CheckoutController.java", 6, 48, null);
            assertEquals("index", localDef.engine());
            assertEquals("calculateTaxHelper", localDef.symbol());
            assertEquals(1, localDef.locations().size());
            assertEquals(5, localDef.locations().getFirst().line());
        }
    }

    @Test
    void returnsStructuredDiagnosticsAndHandlesEmptyAndOversizedFilesSafely() throws Exception {
        Path web = Files.createDirectories(workspace.resolve("web/src"));
        Files.writeString(workspace.resolve("web/tsconfig.json"), "{}");
        Files.writeString(web.resolve("App.tsx"), "export const x: number = 'oops';\n");
        // 写入超过 512KB 的超大文件与二进制文件，验证索引不 OOM 且安全跳过
        Files.writeString(workspace.resolve("huge.ts"), "export const a = 1;\n".repeat(40_000));
        Files.write(workspace.resolve("blob.bin"), new byte[] {0, 1, 2, 3});

        LocalCodeChecker fakeChecker = new LocalCodeChecker(workspace, "tsc"::equals,
            (dir, cmd) -> "src/App.tsx(1,14): error TS2322: Type 'string' is not assignable to type 'number'.\n"
                + "src/App.tsx(1,7): warning TS6133: 'x' is declared but its value is never read.\n");

        try (IdeIntelligenceService service = new IdeIntelligenceService(noLspBridge(), root -> fakeChecker)) {
            var diag = service.diagnostics(workspace, "web/src/App.tsx");
            assertTrue(diag.available());
            assertEquals("tsc", diag.checker());
            assertEquals(1, diag.errors());
            assertEquals(1, diag.warnings());
            assertEquals(2, diag.items().size());
            assertEquals("TS2322", diag.items().get(0).code());
            assertEquals("error", diag.items().get(0).severity());
            assertEquals("TS6133", diag.items().get(1).code());
            assertEquals("warning", diag.items().get(1).severity());

            // 超大文件大纲安全返回空而不 OOM
            var hugeOutline = service.outline(workspace, "huge.ts");
            assertNotNull(hugeOutline);
            assertTrue(hugeOutline.symbols().isEmpty());

            // 路径越界与 .pilot 目录全部拒绝
            assertThrows(WorkspaceViolationException.class, () -> service.outline(workspace, "../outside.java"));
            assertThrows(WorkspaceViolationException.class, () -> service.diagnostics(workspace, "../outside.ts"));
            Files.createDirectories(workspace.resolve(".pilot"));
            Files.writeString(workspace.resolve(".pilot/state.json"), "{}");
            assertThrows(WorkspaceViolationException.class, () -> service.outline(workspace, ".pilot/state.json"));
        }

        // 空工作区不报错
        Path emptyDir = Files.createDirectories(workspace.resolve("empty-repo"));
        try (IdeIntelligenceService service = new IdeIntelligenceService(noLspBridge(), LocalCodeChecker::installed)) {
            var emptySearch = service.searchEverywhere(emptyDir, "foo", "all", 20);
            assertTrue(emptySearch.items().isEmpty());
        }
    }

    @Test
    void definitionAndReferencesSupportUnsavedDraftContentOverrideAndDiagnosticItemBackwardCompat() throws Exception {
        Path srcDir = Files.createDirectories(workspace.resolve("src"));
        Path defFile = srcDir.resolve("BillingService.java");
        Path callerFile = srcDir.resolve("CheckoutController.java");
        Files.writeString(defFile, """
            public class BillingService {
                public int calculateTax(int amount) {
                    return amount / 10;
                }
            }
            """);
        // 磁盘上尚未保存新行与新调用
        Files.writeString(callerFile, """
            public class CheckoutController {
                public int run(BillingService billing) {
                    return 0;
                }
            }
            """);
        String unsavedDraft = """
            public class CheckoutController {
                // unsaved comment shifts lines
                public int run(BillingService billing) {
                    int draftFee = 5;
                    return billing.calculateTax(100) + draftFee;
                }
            }
            """;

        // 1. LSP 路径应原样透传 contentOverride，并在同文件命中时使用草稿预览行
        AtomicReference<String> receivedDraft = new AtomicReference<>();
        String defUri = defFile.toRealPath().toUri().toString();
        LspNavigationBridge draftBridge =
            new LspNavigationBridge((validator, file, line, col, refs, contentOverride) -> {
                receivedDraft.set(contentOverride);
                return JSON.readTree("""
                    [{"uri":"%s","range":{"start":{"line":1,"character":15},"end":{"line":1,"character":27}}}]
                    """.formatted(defUri));
            });
        try (IdeIntelligenceService service = new IdeIntelligenceService(draftBridge, LocalCodeChecker::installed)) {
            var def = service.definition(workspace, "src/CheckoutController.java", 5, 28, null, unsavedDraft);
            assertEquals("lsp", def.engine());
            assertEquals("calculateTax", def.symbol());
            assertEquals(unsavedDraft, receivedDraft.get());
            assertEquals("src/BillingService.java", def.locations().getFirst().path());
        }

        // 2. 索引回退路径同样基于未保存草稿解析新调用、局部变量与引用
        try (IdeIntelligenceService service = new IdeIntelligenceService(noLspBridge(), LocalCodeChecker::installed)) {
            var def = service.definition(workspace, "src/CheckoutController.java", 5, 28, null, unsavedDraft);
            assertEquals("index", def.engine());
            assertEquals("calculateTax", def.symbol());
            assertEquals("src/BillingService.java", def.locations().getFirst().path());

            var localDef = service.definition(workspace, "src/CheckoutController.java", 5, 48, null, unsavedDraft);
            assertEquals("index", localDef.engine());
            assertEquals("draftFee", localDef.symbol());
            assertEquals(1, localDef.locations().size());
            assertEquals(4, localDef.locations().getFirst().line());

            var refs = service.references(workspace, "src/CheckoutController.java", 5, 28, null, unsavedDraft);
            assertEquals("index", refs.engine());
            assertEquals(2, refs.locations().size());
            assertTrue(refs.locations().stream()
                .anyMatch(loc -> "src/CheckoutController.java".equals(loc.path()) && loc.line() == 5));
        }

        // 3. DiagnosticItem 7 参构造与无 endLine/endColumn 的旧 JSON 反序列化完全向后兼容
        var legacyItem = new IdeIntelligenceService.DiagnosticItem("src/A.java", 3, 5, "error", "E1", "boom", "javac");
        assertNull(legacyItem.endLine());
        assertNull(legacyItem.endColumn());
        var deserialized = JSON.readValue("""
            {"path":"src/A.java","line":3,"column":5,"severity":"error","code":"E1","message":"boom","source":"javac"}
            """, IdeIntelligenceService.DiagnosticItem.class);
        assertEquals(legacyItem, deserialized);
    }

    @Test
    void enforcesChecksAssertionsAndExtractsDiagnosticCodesAcrossToolchains() {
        assertThrows(IllegalArgumentException.class, () -> new IdeIntelligenceService(null));
        assertThrows(IllegalArgumentException.class,
            () -> new IdeIntelligenceService(null, LocalCodeChecker::installed));
        assertThrows(IllegalArgumentException.class,
            () -> new LspNavigationBridge((LspNavigationBridge.QueryExecutor)null));
        assertThrows(IllegalArgumentException.class,
            () -> new LspNavigationBridge((LspNavigationBridge.DraftQueryExecutor)null));
        assertThrows(IllegalArgumentException.class, () -> new IdeIntelligenceIndexNavigator(null, null));
        assertThrows(IllegalArgumentException.class, () -> new IdeIntelligenceController(null, null, null));

        assertEquals("TS2322", IdeIntelligenceService.extractDiagnosticCode("error TS2322: mismatch"));
        assertEquals("E0308", IdeIntelligenceService.extractDiagnosticCode("mismatched types [E0308]"));
        assertEquals("F401", IdeIntelligenceService.extractDiagnosticCode("F401 imported but unused"));
        assertEquals("reportGeneralTypeIssues",
            IdeIntelligenceService.extractDiagnosticCode("Type mismatch (reportGeneralTypeIssues)"));
        assertEquals("", IdeIntelligenceService.extractDiagnosticCode("   "));
    }

    private static LspNavigationBridge noLspBridge() {
        return new LspNavigationBridge((validator, file, line, col, refs) -> null);
    }
}
