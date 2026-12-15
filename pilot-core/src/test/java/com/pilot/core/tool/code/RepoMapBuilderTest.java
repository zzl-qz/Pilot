package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

/** 验证轻量本地 Repo Map：多语言复用 FileOutline、跨文件引用热度排序、字符预算、增量缓存（含同毫秒覆写）与安全隔离。 */
class RepoMapBuilderTest {
    @TempDir
    Path workspace;

    @Test
    void ranksCrossFileReferencedCoreTypesAboveUnusedAndTestFiles() throws Exception {
        Files.createDirectories(workspace.resolve("src/main/java/com/demo/core"));
        Files.createDirectories(workspace.resolve("src/test/java/com/demo/core"));
        Files.createDirectories(workspace.resolve("scripts"));

        Files.writeString(workspace.resolve("src/main/java/com/demo/core/OrderEngine.java"), """
            package com.demo.core;
            public class OrderEngine {
                public OrderReceipt submitOrder(String id) { return null; }
                public void cancelOrder(String id) {}
            }
            """);
        Files.writeString(workspace.resolve("src/main/java/com/demo/core/OrderReceipt.java"), """
            package com.demo.core;
            public record OrderReceipt(String id) {}
            """);
        Files.writeString(workspace.resolve("src/main/java/com/demo/core/ApiHandler.java"), """
            package com.demo.core;
            public class ApiHandler {
                OrderEngine engine;
                OrderReceipt handle() { return engine.submitOrder("1"); }
            }
            """);
        Files.writeString(workspace.resolve("src/main/java/com/demo/core/BatchWorker.java"), """
            package com.demo.core;
            public class BatchWorker {
                void runBatch(OrderEngine engine) { engine.submitOrder("2"); }
            }
            """);
        Files.writeString(workspace.resolve("src/main/java/com/demo/core/AuditListener.java"), """
            package com.demo.core;
            public class AuditListener {
                void onOrder(OrderEngine engine, OrderReceipt receipt) {}
            }
            """);
        Files.writeString(workspace.resolve("src/main/java/com/demo/core/UnusedHelper.java"), """
            package com.demo.core;
            public class UnusedHelper {
                void orphanMethod() {}
            }
            """);
        Files.writeString(workspace.resolve("src/test/java/com/demo/core/OrderEngineTest.java"), """
            package com.demo.core;
            class OrderEngineTest {
                void testSubmit() { new OrderEngine().submitOrder("t"); }
            }
            """);
        Files.writeString(workspace.resolve("scripts/oneoff.py"), """
            def run_once():
                return 42
            """);

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace), new RepoMapCache(128));
        String map = tool.execute(Map.of("mode", "map"));

        assertTrue(map.startsWith("仓库代码骨架（共扫描 8 个源码文件"), map);
        int engineIdx = map.indexOf("src/main/java/com/demo/core/OrderEngine.java");
        int unusedIdx = map.indexOf("src/main/java/com/demo/core/UnusedHelper.java");
        int testIdx = map.indexOf("src/test/java/com/demo/core/OrderEngineTest.java");
        int scriptIdx = map.indexOf("scripts/oneoff.py");
        assertTrue(engineIdx > 0 && unusedIdx > 0 && testIdx > 0 && scriptIdx > 0, map);
        assertTrue(engineIdx < unusedIdx, "高频被引用的 OrderEngine 应排在未被引用的 UnusedHelper 之前：\n" + map);
        assertTrue(engineIdx < testIdx, "生产核心类型应排在单测文件之前：\n" + map);
        assertTrue(engineIdx < scriptIdx, "Java 深包核心类不应因目录深度被浅层脚本反超：\n" + map);
        assertTrue(map.contains("L2: public class OrderEngine"), map);
        assertTrue(map.contains("L3: public OrderReceipt submitOrder"), map);

        // 目录 path 省略 mode 时自动输出该目录骨架；空参数仍返回 ERROR 保持向后兼容
        String subMap = tool.execute(Map.of("path", "scripts"));
        assertTrue(subMap.contains("scripts/oneoff.py") && !subMap.contains("OrderEngine.java"), subMap);
        assertTrue(tool.execute(Map.of()).startsWith("ERROR:"), "空参数调用必须保持向后兼容返回 ERROR");
    }

    @Test
    void enforcesCharBudgetAndReportsOmittedDirectoryDistribution() throws Exception {
        Files.createDirectories(workspace.resolve("moduleA"));
        Files.createDirectories(workspace.resolve("moduleB"));
        for (int i = 0; i < 15; i++) {
            Files.writeString(workspace.resolve("moduleA/ServiceA" + i + ".java"),
                "public class ServiceA" + i + " {\n    public void executeAlpha" + i + "() {}\n}\n");
            Files.writeString(workspace.resolve("moduleB/ServiceB" + i + ".ts"),
                "export class ServiceB" + i + " {\n  runBeta" + i + "() { return " + i + "; }\n}\n");
        }

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace), new RepoMapCache(128));
        String map = tool.execute(Map.of("mode", "map", "max_chars", 650));

        assertTrue(map.length() <= 650, "输出长度必须严格遵守 max_chars 预算，实际=" + map.length() + "\n" + map);
        assertTrue(map.contains("已省略"), map);
        assertTrue(map.contains("moduleA/") || map.contains("moduleB/"), map);
    }

    @Test
    void incrementalCacheHitsUnchangedFilesAndDetectsSameMillisecondSameLengthRewrite() throws Exception {
        Path file = Files.createDirectories(workspace.resolve("src")).resolve("Demo.java");
        Files.writeString(file, "public class AlphaOne {\n    public void step() {}\n}\n");
        FileTime fixedTime = FileTime.from(Instant.ofEpochMilli(1_700_000_000_000L));
        Files.setLastModifiedTime(file, fixedTime);

        AtomicLong now = new AtomicLong(1_700_000_010_000L);
        RepoMapCache cache = new RepoMapCache(64, now::get);
        RepoMapBuilder builder = new RepoMapBuilder(new PathValidator(workspace), cache);

        // 第 1 次构建：冷启动 miss=1
        String first = builder.build("", "", 3600);
        assertTrue(first.contains("AlphaOne"), first);
        assertEquals(1L, cache.misses());
        assertEquals(0L, cache.hits());

        // 第 2 次构建（超过 2s racy 窗口且 mtime/size 未变）：零读盘命中缓存
        String second = builder.build("", "", 3600);
        assertTrue(second.contains("AlphaOne"), second);
        assertEquals(1L, cache.misses());
        assertEquals(1L, cache.hits());

        // 同毫秒、同字节长度改写（racy-write 边界）：在 2s 窗口内必须校验哈希并立刻反映新符号
        now.set(1_700_000_000_500L);
        Files.writeString(file, "public class BravoTwo {\n    public void step() {}\n}\n");
        Files.setLastModifiedTime(file, fixedTime);
        String third = builder.build("", "", 3600);
        assertTrue(third.contains("BravoTwo"), "同毫秒同字节改写必须立刻更新符号，不能命中旧缓存：" + third);
        assertFalse(third.contains("AlphaOne"), third);
        assertEquals(2L, cache.misses());
    }

    @Test
    void skipsIgnoredDirsSensitiveFilesAndEnforcesAgentScopeIsolation() throws Exception {
        Files.createDirectories(workspace.resolve("allowed"));
        Files.createDirectories(workspace.resolve("restricted"));
        Files.createDirectories(workspace.resolve("node_modules/pkg"));
        Files.createDirectories(workspace.resolve("target/generated"));
        Files.createDirectories(workspace.resolve(".hidden"));

        Files.writeString(workspace.resolve("allowed/PublicApi.ts"), "export function openApi() { return 1; }\n");
        Files.writeString(workspace.resolve("restricted/PrivateApi.ts"), "export function secretApi() { return 2; }\n");
        Files.writeString(workspace.resolve("node_modules/pkg/dep.ts"), "export function depFn() {}\n");
        Files.writeString(workspace.resolve("target/generated/Gen.java"), "public class Gen {}\n");
        Files.writeString(workspace.resolve(".hidden/Hidden.java"), "public class Hidden {}\n");
        Files.writeString(workspace.resolve("allowed/app.min.js"), "function minified(){}\n");
        Files.writeString(workspace.resolve("allowed/secret.ts"), "export const token = 'x';\n");

        Path extraRoot = Files.createTempDirectory("repo-map-extra");
        try {
            Files.writeString(extraRoot.resolve("External.java"), "public class External {}\n");
            AgentScope scope = AgentScope.readOnly(List.of("allowed/**"), List.of());
            PathValidator scopedValidator = new PathValidator(workspace, List.of(extraRoot), scope);
            RepoMapBuilder scopedBuilder = new RepoMapBuilder(scopedValidator, new RepoMapCache(64));

            String map = scopedBuilder.build("", "", 3600);
            assertTrue(map.contains("allowed/PublicApi.ts"), map);
            assertFalse(map.contains("PrivateApi"), "AgentScope 禁止目录绝不能泄露：" + map);
            assertFalse(map.contains("External"), "带 AgentScope 时绝不能越界扫描 extraRoots：" + map);
            assertFalse(map.contains("node_modules"), map);
            assertFalse(map.contains("target/"), map);
            assertFalse(map.contains(".hidden"), map);
            assertFalse(map.contains("app.min.js"), map);
            assertFalse(map.contains("secret.ts"), "敏感文件名必须跳过：" + map);
        } finally {
            Files.deleteIfExists(extraRoot.resolve("External.java"));
            Files.deleteIfExists(extraRoot);
        }
    }

    @Test
    void stringLiteralsWithGlobAndUrlsDoNotSwallowSubsequentIdentifiers() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/CoreBilling.java"), """
            public class CoreBilling {
                public void settleInvoice() {}
            }
            """);
        Files.writeString(workspace.resolve("src/UnusedUtil.java"), """
            public class UnusedUtil {
                public void noop() {}
            }
            """);
        // 字符串里包含 "src/**" 和 "https://example.com"，绝不能被误判为块注释 /* 或行注释 // 吞掉后文对 CoreBilling 的引用
        for (int i = 1; i <= 3; i++) {
            Files.writeString(workspace.resolve("src/Caller" + i + ".java"), """
                public class Caller%d {
                    static final String GLOB = "src/**";
                    static final String URL = "https://example.com/api";
                    CoreBilling billing;
                    void trigger() { billing.settleInvoice(); }
                }
                """.formatted(i));
        }

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace), new RepoMapCache(64));
        String map = tool.execute(Map.of("mode", "map"));
        int billingIdx = map.indexOf("src/CoreBilling.java");
        int unusedIdx = map.indexOf("src/UnusedUtil.java");
        assertTrue(billingIdx > 0 && unusedIdx > 0, map);
        assertTrue(billingIdx < unusedIdx, "\"src/**\" 之后的标识符必须正常参与引用计分：\n" + map);
    }

    @Test
    void racyWriteAcrossTimeWindowInvalidatesStaleCacheInsteadOfServingOldSymbols() throws Exception {
        Path file = Files.createDirectories(workspace.resolve("src")).resolve("Racy.java");
        long t0 = 1_700_000_000_000L;
        FileTime fixedTime = FileTime.from(Instant.ofEpochMilli(t0));
        Files.writeString(file, "public class FirstAlpha {\n    public void step() {}\n}\n");
        Files.setLastModifiedTime(file, fixedTime);

        AtomicLong now = new AtomicLong(t0 + 100L);
        RepoMapCache cache = new RepoMapCache(64, now::get);
        RepoMapBuilder builder = new RepoMapBuilder(new PathValidator(workspace), cache);

        // t = T0 + 100ms：写入 racy 缓存条目
        String first = builder.build("", "", 3600);
        assertTrue(first.contains("FirstAlpha"), first);
        assertEquals(1L, cache.misses());

        // t = T0 + 200ms：在同时间戳内以完全相同的字节长度改写内容
        now.set(t0 + 200L);
        Files.writeString(file, "public class SecondBeta {\n    public void step() {}\n}\n");
        Files.setLastModifiedTime(file, fixedTime);

        // t = T0 + 5000ms（已超过 2s 窗口）：因原缓存条目带 racy 标记，必须校验哈希并立刻返回 SecondBeta
        now.set(t0 + 5_000L);
        String afterWindow = builder.build("", "", 3600);
        assertTrue(afterWindow.contains("SecondBeta"), "racy 条目跨 2s 窗口后必须复核哈希，不能永久命中旧缓存：" + afterWindow);
        assertFalse(afterWindow.contains("FirstAlpha"), afterWindow);
        assertEquals(2L, cache.misses());

        // t = T0 + 6000ms（新条目已非 racy 且内容未变）：走零读盘快速命中
        now.set(t0 + 6_000L);
        String stable = builder.build("", "", 3600);
        assertTrue(stable.contains("SecondBeta"), stable);
        assertEquals(2L, cache.misses());
        assertEquals(1L, cache.hits());
    }

    @Test
    void excludesPilotignoreDirectoriesAndFilesFromRepoMap() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.createDirectories(workspace.resolve("vault_excluded"));
        Files.writeString(workspace.resolve(".pilotignore"), "vault_excluded/\nsrc/ExcludedHelper.java\n");
        Files.writeString(workspace.resolve("src/VisibleCore.java"), """
            public class VisibleCore {
                public void runCore() {}
            }
            """);
        Files.writeString(workspace.resolve("src/ExcludedHelper.java"), """
            public class ExcludedHelper {
                public void hiddenHelper() {}
            }
            """);
        Files.writeString(workspace.resolve("vault_excluded/SecretEngine.java"), """
            public class SecretEngine {
                public void leakSecret() {}
            }
            """);

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace), new RepoMapCache(64));
        String fullMap = tool.execute(Map.of("mode", "map"));
        assertTrue(fullMap.contains("src/VisibleCore.java"), fullMap);
        assertFalse(fullMap.contains("ExcludedHelper"), "被 .pilotignore 排除的单文件不得出现在 RepoMap 中:\n" + fullMap);
        assertFalse(fullMap.contains("SecretEngine"), "被 .pilotignore 排除的目录不得出现在 RepoMap 中:\n" + fullMap);

        String scopedMap = tool.execute(Map.of("mode", "map", "path", "vault_excluded"));
        assertFalse(scopedMap.contains("SecretEngine"), "显式指向被 .pilotignore 排除的目录也不得泄露符号:\n" + scopedMap);
    }
}
