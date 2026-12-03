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
}
