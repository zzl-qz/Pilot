package com.pilot.server.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.server.store.PilotDataDir;

class AgenticMapReduceTest {
    @TempDir
    Path root;

    @Test
    void persistsVersionedSelectorsAndRunsDeterministicRegexSymbolAndAstFallback() throws Exception {
        Path workspace = Files.createDirectories(root.resolve("ws"));
        Path src = Files.createDirectories(workspace.resolve("src"));
        Files.writeString(src.resolve("AuthService.java"), """
            package demo;
            public class AuthService {
                public void runCmd(String input) throws Exception {
                    Runtime.getRuntime().exec(input);
                }
                @Deprecated
                public void legacyLogin() {
                    // old
                }
            }
            """);
        Files.writeString(src.resolve("ReportService.java"), """
            package demo;
            public class ReportService {
                public void export(String cmd) throws Exception {
                    Runtime.getRuntime().exec(cmd);
                }
            }
            """);

        SelectorStore store = new SelectorStore(new PilotDataDir(root.resolve("data").toString()));
        DeterministicSelectorEngine engine = new DeterministicSelectorEngine();

        // 1. 持久化可版本控制的项目级 YAML 选择器（.pilot/selectors/）
        SelectorDefinition saved = store.save(workspace, "project",
            new SelectorDefinition("cmd-exec-audit", "2.1", "审计所有 Runtime.exec 调用", SelectorDefinition.KIND_REGEX,
                "java", List.of("**/*.java"), List.of("**/test/**"), "Runtime\\.getRuntime\\(\\)\\.exec", "", 2, 100,
                "project"));
        assertTrue(Files.isRegularFile(workspace.resolve(".pilot/selectors/cmd-exec-audit.yaml")));
        assertEquals("2.1", store.find(workspace, "cmd-exec-audit").orElseThrow().version());

        // 2. 确定性 regex 匹配（两次运行顺序和候选哈希完全一致）
        var sel1 = engine.select(workspace, saved);
        var sel2 = engine.select(workspace, saved);
        assertEquals(2, sel1.candidates().size());
        assertEquals(sel1.candidates(), sel2.candidates(), "确定性选择器结果必须可复现");

        // 3. 确定性 symbol（结构化 AST/符号）匹配
        SelectorDefinition symSel =
            new SelectorDefinition("legacy-methods", "1.0", "定位 legacy 方法", SelectorDefinition.KIND_SYMBOL, "java",
                List.of("**/*.java"), List.of(), "legacyLogin", "method", 1, 50, "project");
        var symRes = engine.select(workspace, symSel);
        assertEquals(1, symRes.candidates().size());
        assertEquals("legacyLogin", symRes.candidates().getFirst().symbol());
        assertEquals("method", symRes.candidates().getFirst().nodeType());
    }

    @Test
    void fansOutShardsInParallelAndReducesDuplicatesViaReducerAgent() throws Exception {
        Path workspace = Files.createDirectories(root.resolve("ws-mr"));
        Path src = Files.createDirectories(workspace.resolve("src"));
        for (int i = 1; i <= 5; i++) {
            Files.writeString(src.resolve("Svc" + i + ".java"),
                "class Svc" + i + " { void f() throws Exception { Runtime.getRuntime().exec(\"x\"); } }\n");
        }

        SelectorStore store = new SelectorStore(new PilotDataDir(root.resolve("data-mr").toString()));
        DeterministicSelectorEngine engine = new DeterministicSelectorEngine();
        AgenticMapReduceRunner runner = new AgenticMapReduceRunner(engine);

        AtomicInteger mapCalls = new AtomicInteger();
        AtomicInteger reduceCalls = new AtomicInteger();
        ModelClient workerModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            String sys = msgs.getFirst().content();
            if (sys.contains("并行分片分析")) {
                mapCalls.incrementAndGet();
                // 故意制造 1 条跨分片重复发现 + 1 条分片特有发现，验证去重与 Reducer 汇总
                return new ModelResponse(
                    """
                        [
                          {"file":"src/Svc1.java","line":1,"severity":"HIGH","category":"command_injection","summary":"直接使用 Runtime.exec","fix":"改用 ProcessBuilder 参数数组"},
                          {"file":"src/Svc2.java","line":1,"severity":"HIGH","category":"command_injection","summary":"直接使用 Runtime.exec","fix":"改用 ProcessBuilder 参数数组"}
                        ]
                        """,
                    List.of());
            }
            reduceCalls.incrementAndGet();
            String userPayload = msgs.get(1).content();
            assertTrue(userPayload.contains("Svc1.java") && userPayload.contains("Svc2.java"), userPayload);
            return new ModelResponse("### 高危汇总\n共发现 2 处命令注入风险，建议统一迁移至 ProcessBuilder。", List.of());
        };

        MapReduceTool tool = new MapReduceTool(store, engine, runner, workspace, workerModel, () -> false);
        String preview = tool.execute(new MapReduceTool.Args("preview", "security-sink-audit", null, null, null, null,
            null, null, null, null, null, null, null, null));
        assertTrue(preview.contains("命中候选：5"), preview);

        String report = tool.execute(new MapReduceTool.Args("run", "security-sink-audit", null, null, null, null, null,
            null, null, null, null, "审计所有命令执行风险", "按严重度合并去重", 2));
        assertEquals(3, mapCalls.get(), "5 个候选按 shard_size=2 应拆成 3 个并行 Map 分片");
        assertEquals(1, reduceCalls.get(), "必须执行 1 次独立 Reducer Agent 去重汇总");
        assertTrue(report.contains("候选 5 / 分片 3 / 去重后 2 项"), report);
        assertTrue(report.contains("统一迁移至 ProcessBuilder"), report);
        assertFalse(report.contains("Runtime.getRuntime().exec(\"x\")"), "主对话不得被原始源码片段污染");
    }
}
