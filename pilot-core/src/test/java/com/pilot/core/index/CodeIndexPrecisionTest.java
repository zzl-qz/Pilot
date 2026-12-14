package com.pilot.core.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.code.ImpactRadiusTool;
import com.pilot.core.tool.code.ReadSymbolTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

/**
 * 索引精度与词法边界：通用方法名不能污染关联测试，多行签名/构造函数要能识别，
 * Java 文本块与 Python 注释不能混进括号深度和引用集合。
 */
class CodeIndexPrecisionTest {
    @TempDir
    Path workspace;

    @Test
    void genericMethodNamesDoNotDragUnrelatedTestsIntoImpactRadius() throws IOException {
        write("src/main/java/demo/OrderService.java",
            "package demo;\npublic class OrderService {\n  public void run() {}\n}\n");
        write("src/main/java/demo/TaskRunner.java",
            "package demo;\npublic class TaskRunner {\n  public void run() {}\n}\n");
        write("src/test/java/demo/OrderServiceTest.java",
            "package demo;\nclass OrderServiceTest {\n  void verifies() { new OrderService().run(); }\n}\n");
        write("src/test/java/demo/TaskRunnerTest.java",
            "package demo;\nclass TaskRunnerTest {\n  void verifies() { new TaskRunner().run(); }\n}\n");
        // 只有同名 run()，没有任何被测类型：属于字面撞名，不是受影响测试
        write("src/test/java/other/UnrelatedRunTest.java",
            "package other;\nclass UnrelatedRunTest {\n  void verifies() { executor.run(); }\n}\n");

        CodeIndex index = new CodeIndex(workspace);
        index.refreshWorkspace();
        CodeGraph graph = new CodeGraph(index);

        ImpactReport report = graph.analyzeImpactRadius("run");
        assertTrue(report.affectedTestFiles().contains("src/test/java/demo/OrderServiceTest.java"),
            report.affectedTestFiles().toString());
        assertTrue(report.affectedTestFiles().contains("src/test/java/demo/TaskRunnerTest.java"),
            "与定义类型共现的测试仍要命中：" + report.affectedTestFiles());
        assertFalse(report.affectedTestFiles().contains("src/test/java/other/UnrelatedRunTest.java"),
            "通用方法名不能把无关测试拖进来：" + report.affectedTestFiles());

        assertEquals(List.of("src/test/java/demo/OrderServiceTest.java"),
            graph.findRelatedTestFiles(List.of("src/main/java/demo/OrderService.java")));
    }

    @Test
    void distinctiveMethodNamesStillMatchWithoutContainerCooccurrence() throws IOException {
        write("src/main/java/demo/OrderService.java", """
            package demo;
            public class OrderService {
              public int calculateDistinctTotal(int base) { return base; }
            }
            """);
        write("src/test/java/other/InvoiceTest.java",
            "package other;\nclass InvoiceTest {\n  void verifies() { calculateDistinctTotal(1); }\n}\n");

        CodeIndex index = new CodeIndex(workspace);
        index.refreshWorkspace();

        assertTrue(new CodeGraph(index).analyzeImpactRadius("calculateDistinctTotal").affectedTestFiles()
            .contains("src/test/java/other/InvoiceTest.java"));
    }

    @Test
    void extractsMultiLineSignaturesAndJavaConstructors() throws IOException {
        write("src/main/java/demo/Widget.java", """
            package demo;

            public class Widget {
                private final int size;

                public Widget(
                    int size,
                    String name) {
                    this.size = size;
                }

                public String render(
                    int width,
                    int height,
                    boolean verbose) {
                    return "";
                }
            }
            """);

        CodeIndex index = new CodeIndex(workspace);
        index.refreshWorkspace();

        SymbolEntry constructor = index.findDefinitions("Widget").stream()
            .filter(entry -> entry.kind() == SymbolKind.CONSTRUCTOR).findFirst().orElseThrow();
        assertEquals(6, constructor.startLine());
        assertEquals(10, constructor.endLine());
        assertEquals("Widget", constructor.containerName());

        SymbolEntry render = index.findDefinitions("render").getFirst();
        assertEquals(SymbolKind.METHOD, render.kind());
        assertEquals(12, render.startLine());
        assertEquals(17, render.endLine());
    }

    @Test
    void masksJavaTextBlocksAndPythonCommentsButKeepsTsPrivateFields() {
        List<String> javaMasked = BraceBlockSupport.stripCommentsAndStrings(List.of(
            "class Doc {",
            "  String text = \"\"\"",
            "    { not a brace } // not a comment bracedHelper()",
            "    escaped \\\"\"\" still inside the text block",
            "    \"\"\";",
            "  void run() {}",
            "}"), "java");
        assertFalse(javaMasked.get(2).contains("bracedHelper"), javaMasked.get(2));
        assertFalse(javaMasked.get(2).contains("not a comment"), javaMasked.get(2));
        assertFalse(javaMasked.get(2).contains("{"), "文本块里的花括号不能影响括号深度：" + javaMasked.get(2));
        assertEquals(";", javaMasked.get(4).strip());
        assertTrue(javaMasked.get(5).contains("void run"), javaMasked.get(5));
        assertFalse(BraceBlockSupport.extractIdentifiers(javaMasked).contains("bracedHelper"));
        assertTrue(BraceBlockSupport.extractIdentifiers(javaMasked).contains("run"));

        List<String> pythonMasked = BraceBlockSupport.stripCommentsAndStrings(List.of(
            "class TaxRunner:",
            "    def calculate(self):  # helper() should be ignored",
            "        return 0"), "python");
        assertFalse(pythonMasked.get(1).contains("helper"), pythonMasked.get(1));
        assertTrue(pythonMasked.get(1).contains("calculate"), pythonMasked.get(1));

        List<String> tsMasked = BraceBlockSupport.stripCommentsAndStrings(
            List.of("class Store {", "  #cache = 1;", "}"), "ts");
        assertTrue(tsMasked.get(1).contains("#cache"), "TS 私有字段不能被当成注释：" + tsMasked.get(1));

        List<String> javaHash = BraceBlockSupport.stripCommentsAndStrings(
            List.of("class H {", "  int value = 1; // note", "}"), "java");
        assertTrue(javaHash.get(1).contains("int value = 1;"), javaHash.get(1));
        assertFalse(javaHash.get(1).contains("note"), javaHash.get(1));
    }

    @Test
    void readSymbolRefreshesTheNamedFileEvenInsideTheFullScanCooldown() throws IOException {
        Path file = write("src/Sample.java",
            "public class Sample {\n  int add(int a) {\n    return a;\n  }\n}\n");
        PathValidator validator = new PathValidator(workspace);
        CodeIndex index = new CodeIndex(validator.root());
        ReadSymbolTool readTool = new ReadSymbolTool(validator, index, new ReadTracker());

        assertTrue(readTool.execute(new ReadSymbolTool.Args("add", "src/Sample.java", 0)).contains("add"));
        index.refreshWorkspace(Duration.ofMinutes(5));

        Files.writeString(file, "public class Sample {\n  int add(int a) {\n    return a + 1;\n  }\n}\n",
            StandardCharsets.UTF_8);
        String updated = readTool.execute(new ReadSymbolTool.Args("add", "src/Sample.java", 0));
        assertTrue(updated.contains("return a + 1;"), "已知单文件时 refreshFile 不受全仓扫描冷却限制：" + updated);

        write("src/Added.java", "public class Added {\n  void brandNew() {}\n}\n");
        index.refreshWorkspace();
        String impact = new ImpactRadiusTool(validator, index).execute(new ImpactRadiusTool.Args("brandNew"));
        assertTrue(impact.contains("brandNew") && impact.contains("Definitions (1):"), impact);
    }

    private Path write(String relativePath, String content) throws IOException {
        Path target = workspace.resolve(relativePath);
        Files.createDirectories(target.getParent());
        return Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    @Test
    void readSymbolFallsBackToWorkspaceScanWhenOnlyASuffixPathIsGiven() throws IOException {
        write("src/main/java/demo/OrderService.java",
            "package demo;\npublic class OrderService {\n  public int calculateTotal() { return 1; }\n}\n");
        PathValidator validator = new PathValidator(workspace);
        CodeIndex index = new CodeIndex(validator.root());
        ReadSymbolTool tool = new ReadSymbolTool(validator, index, new ReadTracker());

        String output = tool.execute(new ReadSymbolTool.Args("calculateTotal", "OrderService.java", 0));

        assertTrue(output.contains("calculateTotal"), "后缀式路径提示在冷索引下必须回退全仓扫描：" + output);
    }

    @Test
    void restoresEnclosingTypeAfterNestedTypesAndSkipsExpressionLines() throws IOException {
        write("src/main/java/demo/Outer.java", """
            package demo;

            public class Outer {
                static class Inner {
                    void innerRun() {}
                }

                public Outer(
                    int size) {
                }

                public String describe() {
                    return new Inner() {
                        @Override
                        public int hashCode() { return 1; }
                    }.toString();
                }
            }
            """);
        CodeIndex index = new CodeIndex(workspace);
        index.refreshWorkspace();

        SymbolEntry constructor = index.findDefinitions("Outer").stream()
            .filter(entry -> entry.kind() == SymbolKind.CONSTRUCTOR).findFirst().orElseThrow();
        assertEquals("Outer", constructor.containerName(), "嵌套类型结束后外层类型作用域必须恢复");

        Optional<SymbolEntry> describe = index.findDefinitions("describe").stream().findFirst();
        assertTrue(describe.isPresent(), "嵌套类型之后的普通方法仍要被索引");
        assertEquals("Outer", describe.get().containerName());
        assertTrue(index.findDefinitions("Inner").stream().noneMatch(entry -> entry.kind() == SymbolKind.METHOD),
            "return new Inner() { 是表达式，不是方法声明");
    }

    @Test
    void keepsTopLevelTypesAndFunctionsNamedLikeGenericMethods() throws IOException {
        write("src/main/java/demo/Run.java", "package demo;\npublic class Run {\n}\n");
        write("src/test/java/demo/RunUsageTest.java",
            "package demo;\nclass RunUsageTest {\n  void verifies() { new Run(); }\n}\n");
        write("scripts/build.py", "def run():\n    return 1\n");
        write("tests/test_build.py", "from build import run\n\ndef test_run():\n    assert run() == 1\n");
        CodeIndex index = new CodeIndex(workspace);
        index.refreshWorkspace();
        CodeGraph graph = new CodeGraph(index);

        assertTrue(graph.analyzeImpactRadius("Run").affectedTestFiles()
            .contains("src/test/java/demo/RunUsageTest.java"), "顶层类型名即使像通用词也不能被过滤");
        assertTrue(graph.analyzeImpactRadius("run").affectedTestFiles().contains("tests/test_build.py"),
            "无宿主容器的顶层函数不是通用方法名污染");
    }

    @Test
    void pythonModeKeepsFloorDivisionAndMasksTripleQuotedDocstrings() {
        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(List.of(
            "def ratio(a, b):",
            "    # 注释里的 run() 不算",
            "    return a // b",
            "DOC = \"\"\"",
            "mswebench/* overview with # not a comment and // not a comment",
            "\"\"\"",
            "def after_doc():",
            "    return 1"), "python");
        assertTrue(masked.get(2).contains("//"), "Python 的 // 是整除运算符：" + masked.get(2));
        assertFalse(masked.get(1).contains("run"), masked.get(1));
        assertEquals("", masked.get(4).strip(), "docstring 内部必须整段屏蔽：" + masked.get(4));
        assertTrue(masked.get(6).contains("after_doc"), "docstring 之后的代码不能被吞掉：" + masked.get(6));
        Set<String> identifiers = BraceBlockSupport.extractIdentifiers(masked);
        assertTrue(identifiers.contains("after_doc"), identifiers.toString());
        assertFalse(identifiers.contains("overview"), identifiers.toString());

        List<String> singleQuoted = BraceBlockSupport.stripCommentsAndStrings(
            List.of("X = '''", "# not a comment", "'''", "y = 1"), "python");
        assertEquals("", singleQuoted.get(1).strip());
        assertTrue(singleQuoted.get(3).contains("y = 1"), singleQuoted.get(3));
    }
}
