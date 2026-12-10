package com.pilot.server.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.run.PipelineMode;
import com.pilot.server.store.PilotDataDir;

class PipelineEngineTest {
    @TempDir
    Path root;

    @Test
    void parsesPipelineSlashCommandAndPersistsReusableYamlPipelines() throws Exception {
        PipelineMode mode = PipelineMode.parse("/pipeline per-file-review src/Auth.java");
        assertTrue(mode.active());
        assertEquals("per-file-review", mode.pipelineName());
        assertEquals("src/Auth.java", mode.argument());
        assertFalse(PipelineMode.parse("/pipelinex foo").active());

        Path workspace = Files.createDirectory(root.resolve("ws"));
        PipelineStore store = new PipelineStore(new PilotDataDir(root.resolve("data").toString()));
        assertTrue(store.find(workspace, "per-file-review").isPresent());
        assertTrue(store.find(workspace, "test-then-fix").isPresent());
        assertTrue(store.find(workspace, "full-delivery").isPresent());

        PipelineDefinition custom = new PipelineDefinition("security-check", "安全审查加测试", "project",
            List.of(
                new PipelineDefinition.Step("rev", PipelineDefinition.KIND_PER_FILE_REVIEW, "逐文件审查", "", "reviewer",
                    "检查注入与越权", 1, true),
                new PipelineDefinition.Step("fix", PipelineDefinition.KIND_TEST_THEN_FIX, "跑单测", "mvn test", "worker",
                    "修复失败用例", 2, false)));
        store.save(workspace, "project", custom);
        assertTrue(Files.isRegularFile(workspace.resolve(".pilot/pipelines/security-check.yaml")));

        PipelineDefinition reloaded = store.find(workspace, "security-check").orElseThrow();
        assertEquals("project", reloaded.source());
        assertEquals(2, reloaded.steps().size());
        assertTrue(store.delete(workspace, "project", "security-check"));
        assertTrue(store.find(workspace, "security-check").isEmpty());
    }

    @Test
    void perFileReviewFansOutOneParallelReviewerPerChangedFile() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-review"));
        PipelineStore store = new PipelineStore(new PilotDataDir(root.resolve("data-review").toString()));
        PipelineRunner runner = new PipelineRunner(null);

        Set<String> reviewedFiles = ConcurrentHashMap.newKeySet();
        RunPipelineTool tool =
            new RunPipelineTool(store, runner, "ses_1", "run_1", workspace, (role, name, task, writeMode) -> {
                assertEquals("reviewer", role);
                assertFalse(writeMode, "逐文件审查必须以只读模式派发");
                reviewedFiles.add(name);
                return "PASS: 未发现高危缺陷";
            });

        String output = tool.execute(new RunPipelineTool.Args("run", "per-file-review",
            List.of("src/A.java", "src/B.java", "src/C.java"), null, null, null, null, null));
        assertTrue(output.contains("已并行派出 3 位只读审查者"));
        assertEquals(Set.of("review:A.java", "review:B.java", "review:C.java"), reviewedFiles);
    }

    @Test
    void testThenFixRetriesOnFailureAndStopsOnStagnation() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-fix"));
        PipelineStore store = new PipelineStore(new PilotDataDir(root.resolve("data-fix").toString()));
        PipelineRunner runner = new PipelineRunner(null);

        AtomicInteger runs = new AtomicInteger();
        AtomicInteger fixes = new AtomicInteger();
        runner.setCommandExecutorForTest((ws, cmd) -> {
            int n = runs.incrementAndGet();
            if (n == 1) {
                return new PipelineRunner.CommandOutcome(1, "src/Calc.java:15: error: missing return statement");
            }
            return new PipelineRunner.CommandOutcome(0, "Tests run: 5, Failures: 0, Errors: 0, Skipped: 0");
        });

        PipelineDefinition def = store.find(workspace, "test-then-fix").orElseThrow();
        PipelineRunner.PipelineReport recovered = runner.execute(new PipelineRunner.ExecutionRequest(def, "ses_1",
            "run_1", workspace, List.of(), "mvn test", 3, (role, name, task, writeMode) -> {
                fixes.incrementAndGet();
                assertTrue(writeMode);
                assertTrue(task.contains("src/Calc.java:15"), "自动修复子代理应收到结构化错误定位");
                return "已补齐 return 语句";
            }));
        assertTrue(recovered.passed());
        assertEquals(2, recovered.steps().getFirst().attempts());
        assertEquals(1, fixes.get());

        // 同一失败签名连续出现 2 次应触发停滞保护，不无休止循环
        runner.setCommandExecutorForTest(
            (ws, cmd) -> new PipelineRunner.CommandOutcome(1, "src/Broken.java:9: error: incompatible types"));
        PipelineRunner.PipelineReport stagnated = runner.execute(new PipelineRunner.ExecutionRequest(def, "ses_1",
            "run_2", workspace, List.of(), "mvn test", 4, (role, name, task, writeMode) -> "尝试修补"));
        assertFalse(stagnated.passed());
        assertEquals(2, stagnated.steps().getFirst().attempts());
        assertTrue(stagnated.summary().contains("停滞保护"));

        // 通过工具动态保存并列举自定义流水线
        RunPipelineTool tool = new RunPipelineTool(store, runner, "ses_1", "run_3", workspace, (r, n, t, w) -> "ok");
        String saved = tool.execute(new RunPipelineTool.Args("save", "custom-ci", null, null, null, "自定义检查", "project",
            List.of(Map.of("id", "check", "kind", "command", "command", "echo ok"))));
        assertTrue(saved.contains("custom-ci"));
        assertTrue(tool.execute(new RunPipelineTool.Args("list", null, null, null, null, null, null, null))
            .contains("custom-ci"));
    }
}
