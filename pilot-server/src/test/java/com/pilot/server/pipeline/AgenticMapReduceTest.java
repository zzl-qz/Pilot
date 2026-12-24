package com.pilot.server.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.server.multi.SpawnAgentTool;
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

    @Test
    void selectorEngineHardensBinaryProbingGlobFilteringAndMetavariableFallback() throws Exception {
        // 1. ast-grep 必须优先于 sg 探测，且拒绝 Linux shadow-utils 的 /usr/bin/sg
        List<String> posixCandidates = DeterministicSelectorEngine.astGrepBinaryCandidates(false);
        assertEquals(List.of("ast-grep", "sg"), posixCandidates);
        List<String> probed = new ArrayList<>();
        String rejected = DeterministicSelectorEngine.resolveAstGrepBinary(posixCandidates, bin -> {
            probed.add(bin);
            if ("sg".equals(bin)) {
                return new ProcessSupport.CapturedOutput(0, "Usage: sg [-] [group [[-c ] command]]");
            }
            return null;
        });
        assertNull(rejected, "sg --version 不含 ast-grep 时必须拒绝（避免误撞 Linux setgid sg）");
        assertEquals(List.of("ast-grep", "sg"), probed);

        String acceptedSg = DeterministicSelectorEngine.resolveAstGrepBinary(posixCandidates,
            bin -> "sg".equals(bin) ? new ProcessSupport.CapturedOutput(0, "ast-grep 0.31.0") : null);
        assertEquals("sg", acceptedSg);

        // 2. ast-grep JSON 结果必须统一归一化路径并应用 includeGlobs / excludeGlobs
        Path workspace = Files.createDirectories(root.resolve("ws-ast"));
        SelectorDefinition astSel = new SelectorDefinition("exec-ast", "1.0", "AST 审计",
            SelectorDefinition.KIND_AST_GREP, "java", List.of("src/main/**"), List.of("**/test/**", "**/*Test.java"),
            "Runtime.getRuntime().exec($CMD)", "", 1, 50, "project");
        String fakeJson =
            """
                [
                  {"file": ".\\\\src\\\\main\\\\App.java", "range": {"start": {"line": 2}, "end": {"line": 2}}, "text": "Runtime.getRuntime().exec(cmd)"},
                  {"file": "./src/test/AppTest.java", "range": {"start": {"line": 4}, "end": {"line": 4}}, "text": "Runtime.getRuntime().exec(x)"},
                  {"file": "../outside/Leak.java", "range": {"start": {"line": 1}, "end": {"line": 1}}, "text": "Runtime.getRuntime().exec(y)"}
                ]
                """;
        var parsedAst = DeterministicSelectorEngine.parseAstGrepJson(workspace, fakeJson, astSel);
        assertEquals(1, parsedAst.candidates().size());
        assertEquals("src/main/App.java", parsedAst.candidates().getFirst().file());

        // 3. ast-grep 元变量（$VAR / $$$ARGS / $$$BODY）在回退正则时可安全编译并准确命中
        Pattern execPattern =
            Pattern.compile(DeterministicSelectorEngine.astGrepPatternToRegex("Runtime.getRuntime().exec($CMD)"));
        assertTrue(execPattern.matcher("Runtime.getRuntime().exec(userInput);").find());
        Pattern logPattern =
            Pattern.compile(DeterministicSelectorEngine.astGrepPatternToRegex("logger.error($MSG, $$$ARGS)"));
        assertTrue(logPattern.matcher("logger.error(\"fail\", ex);").find());
        assertTrue(logPattern.matcher("logger.error(\"only msg\");").find());
        Pattern blockPattern =
            Pattern.compile(DeterministicSelectorEngine.astGrepPatternToRegex("if ($COND) { $$$BODY }"));
        assertTrue(blockPattern.matcher("if (ok) {}").find());
        assertTrue(blockPattern.matcher("if (ready) {\n  run();\n}").find());
    }

    @Test
    void mapReduceTracksFailedShardsDroppedCandidatesCancellationAndHardenedJsonParsing() throws Exception {
        Path workspace = Files.createDirectories(root.resolve("ws-mr-hard"));
        Path src = Files.createDirectories(workspace.resolve("src"));
        for (int i = 1; i <= 20; i++) {
            Files.writeString(src.resolve(String.format("Svc%02d.java", i)),
                "class Svc" + i + " { void f() throws Exception { Runtime.getRuntime().exec(\"x\"); } }\n");
        }
        SelectorDefinition sel = new SelectorDefinition("exec-all", "1.0", "扫描全部 exec", SelectorDefinition.KIND_REGEX,
            "java", List.of("**/*.java"), List.of(), "Runtime\\.getRuntime\\(\\)\\.exec", "", 1, 200, "project");
        DeterministicSelectorEngine engine = new DeterministicSelectorEngine();
        AgenticMapReduceRunner runner = new AgenticMapReduceRunner(engine);

        // 1. 失败分片 + 超出 MAX_SHARDS(16) 的丢弃候选数，绝不能声称"未发现需要处理的有效问题"
        ModelClient failingModel = (msgs, defs) -> {
            throw new IllegalStateException("upstream 503");
        };
        var failedReport = runner.execute(new AgenticMapReduceRunner.MapReduceRequest(workspace, sel, "audit", "reduce",
            1, failingModel, () -> false));
        assertEquals(16, failedReport.shardCount());
        assertEquals(16, failedReport.failedShards());
        assertEquals(4, failedReport.droppedCandidates());
        assertFalse(failedReport.reducedReport().contains("经并行分片复核，未发现需要处理的有效问题"), failedReport.reducedReport());
        assertTrue(failedReport.reducedReport().contains("警告"), failedReport.reducedReport());
        assertTrue(failedReport.reducedReport().contains("4 处候选"), failedReport.reducedReport());

        // 2. 中途取消时应及时取消剩余分片并记录失败分片数
        AtomicBoolean cancelled = new AtomicBoolean(false);
        ModelClient slowModel = (msgs, defs) -> {
            cancelled.set(true);
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("[]", List.of());
        };
        var cancelledReport = runner.execute(new AgenticMapReduceRunner.MapReduceRequest(workspace, sel, "audit",
            "reduce", 2, slowModel, cancelled::get));
        assertTrue(cancelledReport.failedShards() > 0, "取消后应记录未完成分片数");

        // 3. 加固 JSON 提取：<think>、fenced json、干扰方括号、对象包装、字符串内方括号
        List<DeterministicSelectorEngine.Candidate> shard = List
            .of(new DeterministicSelectorEngine.Candidate("c1", "src/A.java", 10, 12, "f", "method", "code", "abc"));
        var fromThink =
            AgenticMapReduceRunner.parseFindings("<think>checking [1] and {noise}</think>\nNote [2]:\n```json\n"
                + "[{\"file\":\"src/A.java\",\"line\":10,\"severity\":\"HIGH\",\"category\":\"sec\","
                + "\"summary\":\"array [0] command exec\",\"fix\":\"use ProcessBuilder\"}]\n```\nRef [3].", shard);
        assertEquals(1, fromThink.size());
        assertEquals("array [0] command exec", fromThink.getFirst().summary());

        var fromWrapper = AgenticMapReduceRunner
            .parseFindings("Analysis done:\n{\"findings\":[{\"file\":\"src/B.java\",\"line\":4,\"severity\":\"LOW\","
                + "\"category\":\"cleanup\",\"summary\":\"legacy helper\",\"fix\":\"inline\"}]}", shard);
        assertEquals(1, fromWrapper.size());
        assertEquals("src/B.java", fromWrapper.getFirst().file());

        // 4. SelectorStore 原子写入不残留 .tmp 文件
        SelectorStore store = new SelectorStore(new PilotDataDir(root.resolve("data-atomic").toString()));
        store.save(workspace, "project", sel);
        store.save(workspace, "project", new SelectorDefinition("exec-all", "2.0", "更新版", SelectorDefinition.KIND_REGEX,
            "java", List.of("**/*.java"), List.of(), "Runtime\\.getRuntime\\(\\)\\.exec", "", 1, 200, "project"));
        assertEquals("2.0", store.find(workspace, "exec-all").orElseThrow().version());
        try (Stream<Path> files = Files.list(workspace.resolve(".pilot/selectors"))) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")), "原子写入不应残留临时文件");
        }
    }

    @Test
    void mapReduceToolWiresUsageSinkToBeforeAndAfterRequest() throws Exception {
        Path workspace = Files.createDirectories(root.resolve("ws-usage"));
        Path src = Files.createDirectories(workspace.resolve("src"));
        Files.writeString(src.resolve("One.java"), "class One { void f() { Runtime.getRuntime(); } }\n");
        Files.writeString(src.resolve("Two.java"), "class Two { void g() { Runtime.getRuntime(); } }\n");

        SelectorStore store = new SelectorStore(new PilotDataDir(root.resolve("data-usage").toString()));
        DeterministicSelectorEngine engine = new DeterministicSelectorEngine();
        AgenticMapReduceRunner runner = new AgenticMapReduceRunner(engine);
        store.save(workspace, "project", new SelectorDefinition("rt-call", "1.0", "scan", SelectorDefinition.KIND_REGEX,
            "java", List.of("**/*.java"), List.of(), "Runtime\\.getRuntime", "", 1, 50, "project"));

        AtomicInteger beforeCount = new AtomicInteger();
        AtomicInteger afterCount = new AtomicInteger();
        AtomicLong inputTokens = new AtomicLong();
        AtomicLong outputTokens = new AtomicLong();
        SpawnAgentTool.UsageSink sink = new SpawnAgentTool.UsageSink() {
            @Override
            public void beforeRequest() {
                beforeCount.incrementAndGet();
            }

            @Override
            public void afterRequest(long activeMillis, ModelUsage usage) {
                afterCount.incrementAndGet();
                if (usage != null) {
                    inputTokens.addAndGet(usage.inputTokens());
                    outputTokens.addAndGet(usage.outputTokens());
                }
            }
        };

        ModelClient model = (msgs, defs) -> {
            String system = msgs.getFirst().content();
            String body = system.contains("Reducer") ? "## Summary\n- Checked 2 findings."
                : "[{\"file\":\"src/One.java\",\"line\":1,\"severity\":\"LOW\",\"category\":\"rt\",\"summary\":\"ok\",\"fix\":\"none\"}]";
            return new ModelResponse(body, List.of(), new ModelUsage(15, 7, 0, true));
        };

        MapReduceTool tool =
            new MapReduceTool(store, engine, runner, workspace, model, () -> false).withUsageSink(sink);
        String out = tool.execute(new MapReduceTool.Args("run", "rt-call", null, null, null, null, null, null, null,
            null, null, "audit", "summarize", 1));
        assertTrue(out.contains("Summary"), out);
        // 2 个 map 分片 + 1 次 reduce = 3 次模型调用
        assertEquals(3, beforeCount.get());
        assertEquals(3, afterCount.get());
        assertEquals(45L, inputTokens.get());
        assertEquals(21L, outputTokens.get());
    }

    @Test
    void mapReduceRunnerSupportsCustomPromptLibraryOverride() throws Exception {
        Path workspace = Files.createDirectories(root.resolve("ws-prompt"));
        Path src = Files.createDirectories(workspace.resolve("src"));
        Files.writeString(src.resolve("Sample.java"), "class Sample { void f() { Runtime.getRuntime(); } }\n");
        Path promptDir = Files.createDirectories(root.resolve("custom-prompts"));
        Path mrDir = Files.createDirectories(promptDir.resolve("mapreduce"));
        Files.writeString(mrDir.resolve("mapper.md"), "CUSTOM_MAPPER_PROMPT\n");
        Files.writeString(mrDir.resolve("reducer.md"), "CUSTOM_REDUCER_PROMPT\n");

        List<String> observedSystems = new ArrayList<>();
        ModelClient model = (msgs, defs) -> {
            String system = msgs.getFirst().content();
            observedSystems.add(system);
            if ("CUSTOM_MAPPER_PROMPT".equals(system)) {
                return new ModelResponse(
                    "[{\"file\":\"src/Sample.java\",\"line\":1,\"severity\":\"HIGH\",\"category\":\"rt\",\"summary\":\"hit\",\"fix\":\"fix\"}]",
                    List.of());
            }
            return new ModelResponse("### Custom Reduced", List.of());
        };
        SelectorDefinition sel = new SelectorDefinition("rt-custom", "1.0", "scan", SelectorDefinition.KIND_REGEX,
            "java", List.of("**/*.java"), List.of(), "Runtime\\.getRuntime", "", 1, 50, "project");
        AgenticMapReduceRunner runner = new AgenticMapReduceRunner(new DeterministicSelectorEngine(),
            new PromptLibrary(promptDir));

        var report = runner.execute(
            new AgenticMapReduceRunner.MapReduceRequest(workspace, sel, "audit", "reduce", 2, model, () -> false));
        assertTrue(observedSystems.contains("CUSTOM_MAPPER_PROMPT"));
        assertTrue(observedSystems.contains("CUSTOM_REDUCER_PROMPT"));
        assertTrue(report.reducedReport().contains("Custom Reduced"));
    }
}
