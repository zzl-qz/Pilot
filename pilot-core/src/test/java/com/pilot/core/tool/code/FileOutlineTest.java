package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.PathValidator;

class FileOutlineTest {
    @TempDir
    Path workspace;

    @Test
    void extractsJavaClassAndMethodsWhileIgnoringControlFlow() throws Exception {
        Files.writeString(workspace.resolve("Sample.java"), """
            package demo;

            public class Sample {
                private int count = 0;

                public Sample(int initial) {
                    this.count = initial;
                }

                public String handle(String input) {
                    if (input == null) {
                        return "";
                    }
                    for (int i = 0; i < 3; i++) {
                        count++;
                    }
                    return input;
                }

                private static int score(
                    String text,
                    int weight) {
                    return text.length() * weight;
                }
            }
            """);

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace));
        assertTrue(tool.parallelSafe(), "code_symbol 必须支持并行只读，不能打断批读");
        assertTrue(tool.availability().available(), "无外部编译器时仍应可用");

        String out = tool.execute(Map.of("path", "Sample.java"));
        assertTrue(out.startsWith("Sample.java（共 "), out);
        assertTrue(out.contains("L3: public class Sample"), out);
        assertTrue(out.contains("L6: public Sample(int initial)"), out);
        assertTrue(out.contains("L10: public String handle(String input)"), out);
        assertTrue(out.contains("L20: private static int score"), out);
        assertFalse(out.contains("if (input"), out);
        assertFalse(out.contains("for (int i"), out);
    }

    @Test
    void extractsTypeScriptPythonGoRustAndMarkdownSymbols() throws Exception {
        Files.writeString(workspace.resolve("app.ts"), """
            export interface Item { id: string }
            export async function fetchItem(id: string) {
                return id;
            }
            export const formatItem = (x: Item) => x.id;
            class Store {
                private save(item: Item) {
                    if (item) { return; }
                }
            }
            """);
        Files.writeString(workspace.resolve("worker.py"), """
            class Worker:
                async def run(self, job):
                    return job
            def helper():
                pass
            """);
        Files.writeString(workspace.resolve("main.go"), """
            type Server struct{}
            func (s *Server) Start() {}
            func main() {}
            """);
        Files.writeString(workspace.resolve("lib.rs"), """
            pub struct Engine {}
            impl Engine {
                pub async fn tick(&self) {}
            }
            """);
        Files.writeString(workspace.resolve("guide.md"), """
            # Title
            ```java
            # not a heading
            ```
            ## Section Two
            """);

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace));

        String ts = tool.execute(Map.of("path", "app.ts"));
        assertTrue(ts.startsWith("app.ts（共 "), ts);
        assertTrue(ts.contains("L1: export interface Item"), ts);
        assertTrue(ts.contains("L2: export async function fetchItem"), ts);
        assertTrue(ts.contains("L5: export const formatItem"), ts);
        assertTrue(ts.contains("L7: private save(item: Item)"), ts);
        assertFalse(ts.contains("if (item)"), ts);

        String py = tool.execute(Map.of("path", "worker.py"));
        assertTrue(py.startsWith("worker.py（共 "), py);
        assertTrue(py.contains("L1: class Worker:"), py);
        assertTrue(py.contains("L2: async def run(self, job):"), py);
        assertTrue(py.contains("L4: def helper():"), py);

        String go = tool.execute(Map.of("path", "main.go"));
        assertTrue(go.startsWith("main.go（共 "), go);
        assertTrue(go.contains("L1: type Server struct"), go);
        assertTrue(go.contains("L2: func (s *Server) Start()"), go);
        assertTrue(go.contains("L3: func main()"), go);

        String rs = tool.execute(Map.of("path", "lib.rs"));
        assertTrue(rs.startsWith("lib.rs（共 "), rs);
        assertTrue(rs.contains("L1: pub struct Engine"), rs);
        assertTrue(rs.contains("L3: pub async fn tick(&self)"), rs);

        String md = tool.execute(Map.of("path", "guide.md"));
        assertTrue(md.startsWith("guide.md（共 "), md);
        assertTrue(md.contains("L1: # Title"), md);
        assertTrue(md.contains("L5: ## Section Two"), md);
        assertFalse(md.contains("not a heading"), md);
    }

    @Test
    void enforcesPathBoundaryAndSkipsBinaryFiles() throws Exception {
        Files.write(workspace.resolve("img.bin"), new byte[] {1, 0, 2, 0});
        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace));

        assertTrue(tool.execute(Map.of("path", "../outside.java")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("path", "img.bin")).startsWith("ERROR: 二进制文件"));
    }

    @Test
    void searchesSymbolsAcrossFilesWithRankingGlobKindAndSkippedDirs() throws Exception {
        Files.createDirectories(workspace.resolve("src/java"));
        Files.createDirectories(workspace.resolve("web"));
        Files.createDirectories(workspace.resolve("node_modules/pkg"));
        Files.writeString(workspace.resolve("src/java/OrderService.java"), """
            public class OrderService {
                public void createOrderHelper() {}
                public void createOrder() {}
            }
            """);
        Files.writeString(workspace.resolve("web/orders.ts"), """
            export interface OrderServiceConfig { retries: number }
            export function createOrder() { return true; }
            """);
        Files.writeString(workspace.resolve("node_modules/pkg/ignored.ts"), """
            export function createOrder() { return false; }
            """);

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace));

        String all = tool.execute(Map.of("query", "createOrder"));
        assertTrue(all.contains("src/java/OrderService.java:3: [method] public void createOrder()"), all);
        assertTrue(all.contains("web/orders.ts:2: [function] export function createOrder()"), all);
        assertFalse(all.contains("node_modules"), "必须跳过 node_modules 等构建依赖目录");
        // 精确名称匹配 createOrder 必须排在前缀匹配 createOrderHelper 之前
        assertTrue(all.indexOf("createOrder()") < all.indexOf("createOrderHelper()"), all);

        String javaOnly = tool.execute(Map.of("query", "OrderService", "glob", "*.java", "kind", "class"));
        assertTrue(javaOnly.contains("src/java/OrderService.java:1: [class] public class OrderService"), javaOnly);
        assertFalse(javaOnly.contains("web/orders.ts"), javaOnly);

        String scoped = tool.execute(Map.of("query", "createOrder", "path", "web"));
        assertTrue(scoped.contains("web/orders.ts:2:"), scoped);
        assertFalse(scoped.contains("OrderService.java"), scoped);

        assertTrue(tool.execute(Map.of()).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("query", "createOrder", "path", "../outside")).startsWith("ERROR:"));
    }

    @Test
    void handlesJavaInlineAnnotationsCommentStrippingDocstringsAndCFamily() throws Exception {
        Files.writeString(workspace.resolve("Annotated.java"), """
            @Deprecated public class Annotated {
                @Override public String render(String input) { return input; }
                @SuppressWarnings("all") private static int calc(int a) { return a; }
            }
            """);
        Files.writeString(workspace.resolve("clean.py"), """
            \"\"\"
            class FakeDocClass:
                def fake_doc_fn(self):
                    pass
            \"\"\"
            # def fake_comment_fn():
            def real_fn():
                return 1
            """);
        Files.writeString(workspace.resolve("clean.go"), """
            /*
            func FakeCommented() {}
            */
            // func FakeLineCommented() {}
            func RealGoFunc() {}
            """);
        Files.writeString(workspace.resolve("engine.cpp"), """
            namespace core {
            struct Packet { int id; };
            class Router {
                int dispatch(const Packet& pkt) const { return pkt.id; }
            };
            }
            """);

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace));

        String javaOut = tool.execute(Map.of("path", "Annotated.java"));
        assertTrue(javaOut.contains("L1: @Deprecated public class Annotated"), javaOut);
        assertTrue(javaOut.contains("L2: @Override public String render"), javaOut);
        assertTrue(javaOut.contains("L3: @SuppressWarnings(\"all\") private static int calc"), javaOut);

        String pyOut = tool.execute(Map.of("path", "clean.py"));
        assertTrue(pyOut.contains("L7: def real_fn():"), pyOut);
        assertFalse(pyOut.contains("FakeDocClass"), pyOut);
        assertFalse(pyOut.contains("fake_doc_fn"), pyOut);
        assertFalse(pyOut.contains("fake_comment_fn"), pyOut);

        String goOut = tool.execute(Map.of("path", "clean.go"));
        assertTrue(goOut.contains("L5: func RealGoFunc()"), goOut);
        assertFalse(goOut.contains("FakeCommented"), goOut);
        assertFalse(goOut.contains("FakeLineCommented"), goOut);

        String cppOut = tool.execute(Map.of("path", "engine.cpp"));
        assertTrue(cppOut.contains("L1: namespace core"), cppOut);
        assertTrue(cppOut.contains("L2: struct Packet"), cppOut);
        assertTrue(cppOut.contains("L3: class Router"), cppOut);
        assertTrue(cppOut.contains("L4: int dispatch"), cppOut);
    }

    @Test
    void analyzesReferencesAcrossFilesFilteringCommentsWordBoundariesAndIgnoredDirs() throws Exception {
        Files.createDirectories(workspace.resolve("src/service"));
        Files.createDirectories(workspace.resolve("src/api"));
        Files.createDirectories(workspace.resolve("scripts"));
        Files.createDirectories(workspace.resolve("node_modules/pkg"));
        Files.createDirectories(workspace.resolve("target/classes"));
        Files.createDirectories(workspace.resolve(".pilot/cache"));

        Files.writeString(workspace.resolve("src/service/OrderService.java"), """
            package service;

            public class OrderService {
                // createOrder 注释不应计入引用
                /* 单行块注释 createOrder() */
                /*
                 * 多行 Javadoc 提及 createOrder
                 */
                public void createOrder(String id) {
                    createOrderHelper(id);
                }

                public void createOrderHelper(String id) {}

                public void retry(String id) {
                    /* inline note */ createOrder(id);
                }
            }
            """);
        Files.writeString(workspace.resolve("src/api/OrderController.java"), """
            package api;

            import service.OrderService;

            public class OrderController {
                private final OrderService svc;
                void handle() {
                    svc.createOrder("A");
                    svc.createOrder("B");
                    mycreateOrder();
                    createOrder_v2();
                }
            }
            """);
        Files.writeString(workspace.resolve("scripts/runner.py"), """
            \"\"\"
            Calls createOrder in docstring
            \"\"\"
            # createOrder() in python comment
            def dispatch(svc):
                return svc.createOrder("py")
            """);
        // 以下构建/依赖/内部目录及二进制与超大文件必须被跳过
        Files.writeString(workspace.resolve("node_modules/pkg/dep.ts"), "createOrder();\n");
        Files.writeString(workspace.resolve("target/classes/Gen.java"), "class Gen { void x() { createOrder(); } }\n");
        Files.writeString(workspace.resolve(".pilot/cache/tmp.java"), "class Tmp { void x() { createOrder(); } }\n");
        Files.write(workspace.resolve("src/service/blob.java"), new byte[] {0, 1, 'c', 'r'});
        Files.writeString(workspace.resolve("src/service/Huge.java"),
            "class Huge { void x() { createOrder(); } }\n" + "// ".repeat(200_000));

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace));
        assertTrue(tool.parallelSafe(), "references 模式仍须保持只读并行安全");

        String out = tool.execute(Map.of("mode", "references", "query", "createOrder"));
        assertTrue(out.startsWith("符号 createOrder 影响面：发现 1 处定义，4 处引用（跨 3 个文件）"), out);
        assertTrue(out.contains("src/service/OrderService.java:9 [method] public void createOrder(String id)"), out);
        // 确认定义行本身不会重复计入引用，仅 retry 里的调用算作 OrderService.java 的 1 处引用
        assertTrue(out.contains("src/service/OrderService.java（1 处）："), out);
        assertTrue(out.contains("L16: /* inline note */ createOrder(id);"), out);
        assertFalse(out.contains("L9: public void createOrder"), out);
        // 确认多处引用文件排在前列，且注释行与非词边界符号均被过滤
        assertTrue(out.contains("src/api/OrderController.java（2 处）："), out);
        assertTrue(out.contains("L8: svc.createOrder(\"A\");"), out);
        assertTrue(out.contains("L9: svc.createOrder(\"B\");"), out);
        assertTrue(out.contains("scripts/runner.py（1 处）："), out);
        assertTrue(out.contains("L6: return svc.createOrder(\"py\")"), out);
        assertFalse(out.contains("注释不应计入"), out);
        assertFalse(out.contains("单行块注释"), out);
        assertFalse(out.contains("多行 Javadoc"), out);
        assertFalse(out.contains("in docstring"), out);
        assertFalse(out.contains("python comment"), out);
        assertFalse(out.contains("createOrderHelper"), out);
        assertFalse(out.contains("mycreateOrder"), out);
        assertFalse(out.contains("createOrder_v2"), out);
        assertFalse(out.contains("node_modules"), out);
        assertFalse(out.contains("target/"), out);
        assertFalse(out.contains(".pilot/"), out);
        assertFalse(out.contains("Huge.java"), out);
        assertFalse(out.contains("\\"), "跨平台输出路径必须统一使用 / 分隔符");

        // 子目录与 glob 过滤
        String apiOnly = tool.execute(Map.of("mode", "references", "query", "createOrder", "path", "src/api"));
        assertTrue(apiOnly.startsWith("符号 createOrder 影响面：发现 0 处定义，2 处引用（跨 1 个文件）"), apiOnly);
        assertFalse(apiOnly.contains("OrderService.java"), apiOnly);

        String pyOnly = tool.execute(Map.of("mode", "references", "query", "createOrder", "glob", "*.py"));
        assertTrue(pyOnly.startsWith("符号 createOrder 影响面：发现 0 处定义，1 处引用（跨 1 个文件）"), pyOnly);
        assertTrue(pyOnly.contains("scripts/runner.py"), pyOnly);
        assertFalse(pyOnly.contains("OrderController.java"), pyOnly);
    }

    @Test
    void referencesHandlesNoMatchesTruncationAndInvalidInputs() throws Exception {
        Files.createDirectories(workspace.resolve("many"));
        Files.writeString(workspace.resolve("many/Target.java"),
            "public class Target {\n    public void ping() {}\n}\n");
        // 构造 20 个调用文件、每文件 8 处引用（共 160 处）验证单文件上限与 80 条总上限截断
        StringBuilder calls = new StringBuilder("class Caller {\n    void run(Target t) {\n");
        for (int j = 0; j < 8; j++) {
            calls.append("        t.ping();\n");
        }
        calls.append("    }\n}\n");
        for (int i = 0; i < 20; i++) {
            Files.writeString(workspace.resolve(String.format("many/Caller%02d.java", i)), calls.toString());
        }

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace));

        String capped = tool.execute(Map.of("mode", "references", "query", "ping"));
        assertTrue(capped.startsWith("符号 ping 影响面：发现 1 处定义，160 处引用（跨 20 个文件）"), capped);
        assertTrue(capped.contains("本文件其余 2 处引用已省略"), capped);
        assertTrue(capped.contains("已达展示上限（80 条）"), capped);
        long displayedRefLines = capped.lines().filter(line -> line.startsWith("  L")).count();
        assertTrue(displayedRefLines <= 80, "展示的引用行数绝不能超过 80 条，实际=" + displayedRefLines);

        // 无匹配
        String empty = tool.execute(Map.of("mode", "references", "query", "nonExistentSymbol"));
        assertTrue(empty.startsWith("符号 nonExistentSymbol 影响面：发现 0 处定义，0 处引用（跨 0 个文件）"), empty);

        // 仅定义无引用
        Files.writeString(workspace.resolve("many/Orphan.java"), "public class Orphan {\n    void lonelyFn() {}\n}\n");
        String defOnly = tool.execute(Map.of("mode", "references", "query", "lonelyFn"));
        assertTrue(defOnly.startsWith("符号 lonelyFn 影响面：发现 1 处定义，0 处引用（跨 0 个文件）"), defOnly);
        assertTrue(defOnly.contains("未在扫描范围内发现其他引用"), defOnly);

        // 边界与非法入参校验
        assertTrue(tool.execute(Map.of("mode", "references")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("mode", "references", "query", "   ")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("mode", "references", "query", "x")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("mode", "references", "query", "foo()")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("mode", "references", "query", "foo bar")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("mode", "references", "query", "123abc")).startsWith("ERROR:"));
        assertTrue(
            tool.execute(Map.of("mode", "references", "query", "ping", "path", "../outside")).startsWith("ERROR:"));
        assertTrue(
            tool.execute(Map.of("mode", "references", "query", "ping", "glob", "[unclosed")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("mode", "invalid")).contains("references"));

        CodeSymbolTool fallbackOnly = new CodeSymbolTool(() -> true, p -> "L1: stub");
        assertTrue(fallbackOnly.execute(Map.of("mode", "references", "query", "ping")).startsWith("ERROR:"));
    }

    @Test
    void enforcesPilotignoreAndSensitiveFileGuardAcrossOutlineSearchAndReferences() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.createDirectories(workspace.resolve("private_vault"));
        Files.writeString(workspace.resolve(".pilotignore"), "private_vault/\nignored_file.java\n");
        Files.writeString(workspace.resolve("src/VisibleService.java"), """
            public class VisibleService {
                public void executePublicFlow() {}
            }
            """);
        Files.writeString(workspace.resolve("private_vault/VaultSecret.java"), """
            public class VaultSecret {
                public void executePublicFlow() {}
                public void hiddenVaultToken() {}
            }
            """);
        Files.writeString(workspace.resolve("ignored_file.java"), """
            public class IgnoredOnlyClass {
                public void hiddenIgnoredMethod() {}
            }
            """);

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace));

        String blockedOutline = tool.execute(Map.of("path", "private_vault/VaultSecret.java"));
        assertTrue(blockedOutline.startsWith("ERROR:") && blockedOutline.contains(".pilotignore"), blockedOutline);
        assertFalse(blockedOutline.contains("hiddenVaultToken"), blockedOutline);
        assertFalse(blockedOutline.contains("executePublicFlow"), blockedOutline);

        String blockedFileOutline = tool.execute(Map.of("path", "ignored_file.java"));
        assertTrue(blockedFileOutline.startsWith("ERROR:") && blockedFileOutline.contains(".pilotignore"),
            blockedFileOutline);

        String searchHidden = tool.execute(Map.of("mode", "search", "query", "hiddenVaultToken"));
        assertTrue(searchHidden.startsWith("未找到匹配符号"), "被 .pilotignore 排除目录中的符号不得被搜索命中: " + searchHidden);
        assertFalse(searchHidden.contains("VaultSecret.java"), searchHidden);

        String searchIgnoredFile = tool.execute(Map.of("mode", "search", "query", "IgnoredOnlyClass"));
        assertTrue(searchIgnoredFile.startsWith("未找到匹配符号"), "被 .pilotignore 排除的文件不得被搜索命中: " + searchIgnoredFile);
        assertFalse(searchIgnoredFile.contains("ignored_file.java"), searchIgnoredFile);

        String refs = tool.execute(Map.of("mode", "references", "query", "executePublicFlow"));
        assertTrue(refs.contains("src/VisibleService.java"), refs);
        assertFalse(refs.contains("VaultSecret"), "被 .pilotignore 排除的文件不得出现在 references 结果中: " + refs);
    }

    @Test
    void extractsVueSfcMtsCtsAndPyiSymbolsWithExactLineNumbers() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/MailPanel.vue"), """
            <template>
              <div class="mail-panel">Mail</div>
            </template>
            <script setup lang="ts">
            export interface MailDraft {
              subject: string;
            }
            export function sendMailDraft(draft: MailDraft) {
              return draft.subject;
            }
            </script>
            <style scoped>
            .mail-panel { color: red; }
            </style>
            """);
        Files.writeString(workspace.resolve("src/esmHelper.mts"),
            "export function parseEsmModule(raw: string) { return raw.trim(); }\n");
        Files.writeString(workspace.resolve("src/cjsHelper.cts"),
            "export function loadCjsConfig(path: string) { return path; }\n");
        Files.writeString(workspace.resolve("src/typing_stub.pyi"), """
            class MailClientStub:
                def dispatch(self, payload: str) -> bool: ...
            """);

        CodeSymbolTool tool = new CodeSymbolTool(new PathValidator(workspace));

        String vueOut = tool.execute(Map.of("path", "src/MailPanel.vue"));
        assertTrue(vueOut.contains("L5: export interface MailDraft"), vueOut);
        assertTrue(vueOut.contains("L8: export function sendMailDraft"), vueOut);
        assertFalse(vueOut.contains("mail-panel"), "模板与样式块不应误抽出符号: " + vueOut);

        String vueDef = tool.execute(Map.of("mode", "definition", "query", "sendMailDraft"));
        assertTrue(vueDef.contains("src/MailPanel.vue:8"), vueDef);

        String mtsDef = tool.execute(Map.of("mode", "definition", "query", "parseEsmModule"));
        assertTrue(mtsDef.contains("src/esmHelper.mts:1"), mtsDef);

        String ctsDef = tool.execute(Map.of("mode", "definition", "query", "loadCjsConfig"));
        assertTrue(ctsDef.contains("src/cjsHelper.cts:1"), ctsDef);

        String pyiDef = tool.execute(Map.of("mode", "definition", "query", "MailClientStub"));
        assertTrue(pyiDef.contains("src/typing_stub.pyi:1"), pyiDef);
    }
}
