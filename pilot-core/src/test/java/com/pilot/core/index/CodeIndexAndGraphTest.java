// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.code.CodeSymbolTool;
import com.pilot.core.tool.code.ImpactRadiusTool;
import com.pilot.core.tool.code.ReadSymbolTool;
import com.pilot.core.tool.runtime.ReadGuard.LineRange;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

class CodeIndexAndGraphTest {
    @TempDir
    Path workspace;

    @Test
    void refreshesIncrementallyByContentHashAndSkipsBuildDirectories() throws IOException {
        Path source = writeFile("src/main/java/demo/PriceCalculator.java",
            "package demo;\npublic class PriceCalculator {\n  int calculateTotal(int a) { return a; }\n}\n");
        writeFile("node_modules/ignored/Fake.ts", "export function fakeSymbol() { return 1; }\n");
        writeFile(".pilot-eval/commit-eval/ws/Duplicated.java", "package demo;\npublic class Duplicated {}\n");

        CodeIndex index = new CodeIndex(workspace);
        assertEquals(1, index.refreshWorkspace());
        assertEquals(0, index.refreshWorkspace());
        assertTrue(index.findDefinitions("fakeSymbol").isEmpty());
        assertTrue(index.findDefinitions("Duplicated").isEmpty(), "评测副本不应进入代码索引");

        Files.writeString(source,
            "package demo;\npublic class PriceCalculator {\n  int calculateTotal(int a) { return a + 1; }\n}\n",
            StandardCharsets.UTF_8);
        assertEquals(1, index.refreshWorkspace());
    }

    @Test
    void extractsJavaTypeScriptAndPythonSymbolsWithExactLineRanges() throws IOException {
        writeFile("src/Billing.java",
            "public class Billing {\n  int computeFee(int amount) {\n    return amount / 10;\n  }\n}\n");
        writeFile("web/billing.ts", "// test('commented out', () => {})\n"
            + "export function formatCurrency(amount: number): string { return ''; }\n");
        writeFile("scripts/billing.py", "class TaxRunner:\n    def calculate_tax(self, amount):\n        return 0\n");

        CodeIndex index = new CodeIndex(workspace);
        index.refreshWorkspace();

        SymbolEntry javaMethod = index.findDefinitions("computeFee").getFirst();
        assertEquals(2, javaMethod.startLine());
        assertEquals(4, javaMethod.endLine());
        assertTrue(index.findDefinitions("commented out").isEmpty());
        assertEquals(1, index.findDefinitions("formatCurrency").size());
        assertEquals(1, index.findDefinitions("calculate_tax").size());
    }

    @Test
    void analyzesImpactRadiusAcrossCallersAndTransitiveTests() throws IOException {
        seedImpactFixtures();
        CodeIndex index = new CodeIndex(workspace);
        index.refreshWorkspace();
        CodeGraph graph = new CodeGraph(index);

        ImpactReport report = graph.analyzeImpactRadius("computeTax");
        assertTrue(report.hasDefinitions());
        assertEquals(List.of("src/main/java/demo/CheckoutService.java"), report.referencingFiles());
        assertEquals(List.of("src/test/java/demo/CheckoutServiceTest.java"), report.affectedTestFiles());
        assertEquals(List.of("src/test/java/demo/CheckoutServiceTest.java"),
            graph.findRelatedTestFiles(List.of("src/main/java/demo/CheckoutService.java")));
    }

    @Test
    void prioritizesPreferredTestPathAndEnforcesAgentScopeVisibility() throws IOException {
        writeFile("src/FakeOrder.java", "public class FakeOrder {\n  void run() {}\n}\n");
        writeFile("src/test/OrderTest.java", "public class OrderTest {\n  void run() {}\n}\n");
        writeFile("secret/Hidden.java", "public class Hidden {\n  void run() {}\n}\n");

        CodeIndex index = new CodeIndex(workspace);
        index.refreshWorkspace();
        CodeGraph graph = new CodeGraph(index);

        SymbolEntry preferred = graph.locateDefinition("run", "src/test/OrderTest.java").orElseThrow();
        assertEquals("src/test/OrderTest.java", preferred.relativePath());

        AgentScope scope = AgentScope.readOnly(List.of("src/**"), List.of("read_symbol", "impact_radius"));
        PathValidator scopedValidator = new PathValidator(workspace, scope);
        ReadSymbolTool scopedRead = new ReadSymbolTool(scopedValidator, index, new ReadTracker());
        String result = scopedRead.execute(new ReadSymbolTool.Args("run", "secret/Hidden.java", 0));
        assertFalse(result.contains("secret/Hidden.java"));
        assertTrue(result.contains("src/FakeOrder.java"));
    }

    @Test
    void readSymbolAndImpactRadiusToolsRenderFingerprintsAndRefreshDeletes() throws IOException {
        Path source = writeFile("src/Sample.java",
            "public class Sample {\n  int addValues(int left, int right) {\n    return left + right;\n  }\n}\n");
        PathValidator validator = new PathValidator(workspace);
        CodeIndex index = new CodeIndex(validator.root());
        ReadTracker reads = new ReadTracker();

        ReadSymbolTool readTool = new ReadSymbolTool(validator, index, reads);
        String rendered = readTool.execute(new ReadSymbolTool.Args("addValues", null, 0));
        assertTrue(rendered.contains("METHOD addValues (src/Sample.java:2-4)"));
        Path resolved = validator.resolve("src/Sample.java");
        assertTrue(reads.isObserved(resolved));
        assertEquals(List.of(new LineRange(2, 4)), reads.deliveredRanges(resolved, reads.observationStamp(resolved)));

        String impactText = new ImpactRadiusTool(validator, index).execute(new ImpactRadiusTool.Args("addValues"));
        assertTrue(impactText.contains("Definitions (1):"));
        Files.delete(source);
        assertEquals(1, index.refreshFile(workspace.resolve("src/Sample.java")));
        assertEquals(Optional.empty(), new CodeGraph(index).locateDefinition("addValues", null));
        assertThrows(IllegalArgumentException.class,
            () -> index.refreshFile(workspace.getParent().resolve("outside.java")));
    }

    private void seedImpactFixtures() throws IOException {
        writeFile("src/main/java/demo/TaxEngine.java",
            "package demo;\npublic class TaxEngine {\n  int computeTax(int base) { return base / 10; }\n}\n");
        writeFile("src/main/java/demo/CheckoutService.java",
            "package demo;\npublic class CheckoutService {\n  int checkout(TaxEngine engine) {\n"
                + "    return engine.computeTax(100);\n  }\n}\n");
        writeFile("src/test/java/demo/CheckoutServiceTest.java",
            "package demo;\nclass CheckoutServiceTest {\n  void verifies() { new CheckoutService(); }\n}\n");
    }

    private Path writeFile(String relativePath, String content) throws IOException {
        Path target = workspace.resolve(relativePath);
        Files.createDirectories(target.getParent());
        return Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    @Test
    void extractsTypeScriptGenericsClassMethodsTemplateLiteralsAndRespectsCooldown() throws Exception {
        String longNonMatch = "a ".repeat(260) + "notAMethod";
        writeFile("src/Big.java", "public class Big {\n  // " + longNonMatch + "\n  String " + longNonMatch + "\n}\n");
        writeFile("src/widget.ts", """
            export class StoreClient {
              async fetchItem<T>(id: string): Promise<T> {
                const tpl = `prefix ${ helper({ id }) }
                  still inside template ${fallback}`;
                return tpl as unknown as T;
              }
            }
            export function wrapValue<T>(v: T): T { return v; }
            export const makeTag: <T>(x: T) => string = <T>(x: T): string => {
              return String(x);
            };
            """);
        CodeIndex index = new CodeIndex(workspace);
        int refreshed = index.refreshWorkspace(Duration.ofSeconds(10));
        assertTrue(refreshed >= 2);
        assertEquals(1, index.findDefinitions("fetchItem").size());
        assertEquals("StoreClient", index.findDefinitions("fetchItem").getFirst().containerName());
        assertEquals(1, index.findDefinitions("wrapValue").size());
        assertEquals(1, index.findDefinitions("makeTag").size());

        List<String> masked = BraceBlockSupport
            .stripCommentsAndStrings(List.of("const s = `a ${helper({ k: `inner ${bar}` })}", "  world`;"));
        assertTrue(masked.get(0).contains("helper"));
        assertTrue(masked.get(0).contains("bar"));
        assertFalse(masked.get(1).contains("world"));

        writeFile("src/AddedLater.ts", "export function addedLater() {}\n");
        assertEquals(0, index.refreshWorkspace(Duration.ofMinutes(1)));
        assertTrue(index.findDefinitions("addedLater").isEmpty());
        assertTrue(index.refreshWorkspace() >= 1);
        assertEquals(1, index.findDefinitions("addedLater").size());
    }

    @Test
    void skipsSensitiveAndPilotIgnoredFilesDuringIndexAndSymbolRead() throws IOException {
        writeFile("src/PublicApi.java", "public class PublicApi {\n  void ping() {}\n}\n");
        writeFile("private/SecretVault.java", "public class SecretVault {\n  void leak() {}\n}\n");
        writeFile("cursor-skip/Hidden.ts", "export function hiddenFn() { return 1; }\n");
        writeFile(".ssh/key_helper.py", "def read_private_key():\n    return 'x'\n");
        writeFile(".pilotignore", "private/\n");
        writeFile(".cursorignore", "cursor-skip/\n");

        CodeIndex index = new CodeIndex(workspace);
        index.refreshWorkspace();

        assertEquals(1, index.findDefinitions("PublicApi").size());
        assertTrue(index.findDefinitions("SecretVault").isEmpty(), ".pilotignore 排除的文件不得进入代码索引");
        assertTrue(index.findDefinitions("hiddenFn").isEmpty(), ".cursorignore 排除的文件不得进入代码索引");
        assertTrue(index.findDefinitions("read_private_key").isEmpty(), "内置敏感目录 .ssh 下的文件不得进入代码索引");

        assertEquals(0, index.refreshFile(workspace.resolve("private/SecretVault.java")));
        assertTrue(index.findDefinitions("SecretVault").isEmpty());

        ReadSymbolTool readSymbol = new ReadSymbolTool(new PathValidator(workspace), index, new ReadTracker());
        String denied = readSymbol.execute(new ReadSymbolTool.Args("SecretVault", "private/SecretVault.java", 0));
        assertTrue(denied.startsWith("ERROR:"), denied);

        // 动态追加 .pilotignore 后刷新应自动清除已索引的快照
        writeFile(".pilotignore", "private/\nsrc/PublicApi.java\n");
        assertEquals(1, index.refreshFile(workspace.resolve("src/PublicApi.java")));
        assertTrue(index.findDefinitions("PublicApi").isEmpty());
    }

    @Test
    void supportsInvertedReferenceIndexFileLevelImpactMultiDefBatchReadGb18030AndCommentSafeRefs() throws IOException {
        writeFile("pom.xml", "<project/>");
        writeFile("src/main/java/demo/PayEngine.java", """
            package demo;
            public class PayEngine {
              public int settleAmount(int base) { return base; }
            }
            """);
        writeFile("src/main/java/demo/PayCaller.java", """
            package demo;
            public class PayCaller {
              // settleAmount in comment should be ignored
              String note = "settleAmount in string";
              int invoke(PayEngine engine) {
                return engine.settleAmount(10);
              }
            }
            """);
        writeFile("src/test/java/demo/PayCallerTest.java", """
            package demo;
            class PayCallerTest {
              void checks() { new PayCaller(); }
            }
            """);
        // 同名多定义 + GB18030 文件解码
        writeFile("src/main/java/demo/AlphaService.java",
            "package demo;\npublic class AlphaService {\n  void handle() {}\n}\n");
        writeFile("src/main/java/demo/BetaService.java",
            "package demo;\npublic class BetaService {\n  void handle() {}\n}\n");
        Path gbFile = workspace.resolve("src/main/java/demo/GbService.java");
        Files.createDirectories(gbFile.getParent());
        Files.write(gbFile,
            "package demo;\n// 中文 GB18030 注释\npublic class GbService {\n  int greetGb() { return 1; }\n}\n"
                .getBytes(Charset.forName("GB18030")));

        PathValidator validator = new PathValidator(workspace);
        CodeIndex index = new CodeIndex(validator.root());
        index.refreshWorkspace();

        // 1. O(1) 倒排索引 + 文件修改/删除同步清理
        assertTrue(index.findFilesReferencing("settleAmount").contains("src/main/java/demo/PayCaller.java"));
        assertEquals(1, index.findDefinitions("greetGb").size(), "GB18030 源文件应被 CodeIndexDiskReader 无错索引");

        // 2. impact_radius 支持 path（文件级影响半径）+ 行号调用点 + 推荐增量测试命令
        ImpactRadiusTool impactTool = new ImpactRadiusTool(validator, index);
        String fileImpact = impactTool.execute(new ImpactRadiusTool.Args(null, "src/main/java/demo/PayEngine.java"));
        assertTrue(fileImpact.contains("PayCaller.java (L5, L6)"), "应包含跳过注释/字符串的真实调用行 L5/L6：\n" + fileImpact);
        assertFalse(fileImpact.contains("L3") || fileImpact.contains("L4"), "注释和字符串里的标识符不得计入调用点：\n" + fileImpact);
        assertTrue(fileImpact.contains("PayCallerTest.java"), fileImpact);
        assertTrue(fileImpact.contains("Recommended test commands") && fileImpact.contains("-Dtest=PayCallerTest"),
            fileImpact);

        // 3. read_symbol 同名多定义返回候选列表 + 批量 symbols + GB18030 解码
        ReadSymbolTool readTool = new ReadSymbolTool(validator, index, new ReadTracker());
        String multiDef = readTool.execute(new ReadSymbolTool.Args("handle", null, 0, null));
        assertTrue(multiDef.contains("Other definitions (1):"), multiDef);
        assertTrue(multiDef.contains("BetaService.java"), multiDef);

        String batch = readTool.execute(new ReadSymbolTool.Args(null, null, 0, List.of("settleAmount", "greetGb")));
        assertTrue(batch.contains("settleAmount") && batch.contains("greetGb") && batch.contains("---"), batch);

        // 4. code_symbol mode=references 跳过注释与字符串
        CodeSymbolTool symbolTool = new CodeSymbolTool(validator);
        String refs = symbolTool.execute(Map.of("mode", "references", "query", "settleAmount"));
        assertTrue(refs.contains("PayCaller.java:6:"), refs);
        assertFalse(refs.contains("PayCaller.java:3:") || refs.contains("PayCaller.java:4:"),
            "code_symbol references 不得把注释/字符串当引用：\n" + refs);

        // 删除引用文件后倒排索引同步清空
        Files.delete(workspace.resolve("src/main/java/demo/PayCaller.java"));
        index.refreshFile(workspace.resolve("src/main/java/demo/PayCaller.java"));
        assertFalse(index.findFilesReferencing("settleAmount").contains("src/main/java/demo/PayCaller.java"));
    }
}
