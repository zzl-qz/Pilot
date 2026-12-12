package com.pilot.core.tool.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.agent.RecordHypothesisTool.Entry;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class RecordHypothesisToolTest {
    private final List<Entry> emitted = new ArrayList<>();
    private final RecordHypothesisTool tool = new RecordHypothesisTool(emitted::add);

    @Test
    void automaticIdsSkipOccupiedNumbersEvenUnderConcurrentAllocation() throws Exception {
        tool.execute(Map.of("hypothesisId", "H1", "title", "双击"));
        tool.execute(Map.of("hypothesisId", "H3", "title", "超时重试"));
        assertTrue(tool.execute(Map.of("title", "事件重复绑定")).contains("H2"));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> updates = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                String title = "竞争解释 " + i;
                updates.add(pool.submit(() -> tool.execute(Map.of("title", title))));
            }
            for (var update : updates) {
                assertFalse(update.get().startsWith("ERROR:"));
            }
        }
        assertEquals(53, tool.snapshot().size());
        assertEquals(53, emitted.stream().map(Entry::hypothesisId).distinct().count());
        assertEquals(emitted, tool.snapshot());
        assertEquals("双击", emitted.getFirst().title());
    }

    @Test
    void statusOnlyUpdatesPreserveOriginalCriteriaEvidenceAndRound() {
        tool.execute(Map.of("hypothesisId", "H1", "title", "双击", "round", 3, "falsificationCriteria", "只产生一次点击事件",
            "evidence", "用户观察到两次请求"));
        String response = tool.execute(Map.of("hypothesisId", "H1", "status", "testing"));
        assertFalse(response.startsWith("ERROR:"), response);
        assertEquals(1, tool.snapshot().size());
        Entry current = tool.snapshot().getFirst();
        assertEquals("双击", current.title());
        assertEquals("TESTING", current.status());
        assertEquals("只产生一次点击事件", current.falsificationCriteria());
        assertEquals("用户观察到两次请求", current.evidence());
        assertEquals(3, current.round());
        assertEquals(List.of(current), emitted.subList(1, emitted.size()));
    }

    @Test
    void invalidInputsAndLateRoundsDoNotEmitOrOverwrite() {
        tool.execute(Map.of("hypothesisId", "H1", "title", "双击", "status", "TESTING", "round", 4));
        assertTrue(tool.execute(Map.of("title", "新条目", "round", 0)).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("hypothesisId", "H1", "title", "迟到的结论", "round", 3)).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("hypothesisId", "H1", "title", "双击", "status", "DONE")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("hypothesisId", "H2", "round", 2)).startsWith("ERROR:"));
        assertEquals(1, emitted.size());
        assertEquals(emitted, tool.snapshot());
    }

    @Test
    void guessesAndInventedReferencesCannotBecomeVerdicts() {
        for (String status : List.of("CONFIRMED", "REFUTED")) {
            for (String evidence : List.of("我觉得是这个原因", "Submit.java:55", "请求数为 2")) {
                String result = tool.execute(Map.of("title", "双击", "status", status, "falsificationCriteria", "点击计数为 1",
                    "evidence", evidence, "evidenceCallId", "made-up"));
                assertTrue(result.startsWith("ERROR:"), result);
            }
        }
        assertTrue(emitted.isEmpty());
        assertTrue(tool.snapshot().isEmpty());
    }

    @Test
    void commandCitationsMatchOnlyTheOutputAndMustDisambiguateRepeatedLines() {
        String result = "命令: npm test\n退出码: 1\n输出:\nexpected requests=1, actual requests=2\r\n";
        for (String id : List.of("before", "after")) {
            tool.observe(new ToolCall(id, ToolNames.RUN_COMMAND, Map.of()), result, false);
        }
        var verdict = Map.of("title", "两次请求", "status", "CONFIRMED", "falsificationCriteria", "请求计数为 1");
        for (String text : List.of("命令: npm test", "退出码: 1", "actual requests=2",
            "expected requests=1, actual requests=2")) {
            var input = new HashMap<>(verdict);
            input.put("evidence", text);
            assertTrue(tool.execute(Map.copyOf(input)).startsWith("ERROR:"));
        }
        String quote = "expected requests=1, actual requests=2";
        assertTrue(tool
            .execute(new RecordHypothesisTool.Args(null, "两次请求", "CONFIRMED", "请求计数为 1", quote, 1, "unrelated", null))
            .startsWith("ERROR:"));
        assertFalse(tool
            .execute(new RecordHypothesisTool.Args(null, "两次请求", "CONFIRMED", "请求计数为 1", quote, 1, "after", "请求次数超出预期"))
            .startsWith("ERROR:"));
        assertEquals("after", emitted.getFirst().evidenceCallId());
        assertEquals(1, emitted.size());
    }

    @Test
    void repeatedCallIdsCannotSilentlyRedirectEvidence() {
        ToolCall duplicate = new ToolCall("ambiguous", ToolNames.RUN_COMMAND, Map.of());
        tool.observe(duplicate, "退出码: 0\n输出:\nclicks=1", false);
        tool.observe(duplicate, "退出码: 0\n输出:\nclicks=2", false);
        for (String evidence : List.of("clicks=1", "clicks=2")) {
            assertTrue(tool.execute(Map.of("title", "双击", "status", "CONFIRMED", "falsificationCriteria", "只收到一次点击",
                "evidenceCallId", "ambiguous", "evidence", evidence)).startsWith("ERROR:"));
        }
        assertTrue(emitted.isEmpty());
    }

    @Test
    void changesToClosedHypothesesNeedANewRoundAndReasonAndKeepTheirSource() {
        tool.observe(new ToolCall("log", ToolNames.RUN_COMMAND, Map.of()), "退出码: 0\n输出:\nclicks=2", false);
        tool.execute(
            Map.of("title", "双击", "status", "CONFIRMED", "evidence", "clicks=2", "falsificationCriteria", "一次点击"));
        assertTrue(tool.execute(Map.of("hypothesisId", "H1", "status", "TESTING", "round", 2)).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("hypothesisId", "H1", "title", "刷新", "reason", "用户纠偏")).startsWith("ERROR:"));
        assertTrue(tool
            .execute(
                Map.of("hypothesisId", "H1", "status", "REFUTED", "round", 2, "reason", "用户纠偏", "evidence", "clicks=2"))
            .startsWith("ERROR:"));
        assertFalse(tool.execute(Map.of("hypothesisId", "H1", "status", "TESTING", "round", 2, "reason", "用户说明仅刷新后发生"))
            .startsWith("ERROR:"));
        assertEquals(2, emitted.size());
        assertEquals("log", emitted.getLast().evidenceCallId());
        assertEquals("用户说明仅刷新后发生", emitted.getLast().reason());
        tool.invalidateObservations("只在刷新后发生");
        assertTrue(tool.reviewNotes().contains("历史引用"));
        assertTrue(tool.reviewNotes().contains("只在刷新后发生"));
        assertTrue(tool.execute(Map.of("hypothesisId", "H1", "status", "REFUTED")).startsWith("ERROR:"));
        tool.observe(new ToolCall("refresh", ToolNames.RUN_COMMAND, Map.of()), "退出码: 0\n输出:\nclicks=0", false);
        assertFalse(tool.execute(Map.of("hypothesisId", "H1", "status", "REFUTED", "evidence", "clicks=0"))
            .startsWith("ERROR:"));
        assertEquals("refresh", emitted.getLast().evidenceCallId());
        assertEquals(2, emitted.getLast().evidenceVersion());
    }

    @Test
    void expiredAndForeignLogsCannotBeReused() {
        var launch = new ToolCall("run", ToolNames.RUN_COMMAND, Map.of());
        var logs = new ToolCall("logs", ToolNames.COMMAND_LOGS, Map.of("taskId", "task"));
        String body = "任务ID: task\n输出:\nrequests=2";
        var verdict = Map.<String, Object>of("title", "两次请求", "status", "CONFIRMED", "falsificationCriteria", "一次请求",
            "evidence", "requests=2");
        tool.observe(logs, body, false);
        assertTrue(tool.execute(verdict).startsWith("ERROR:"));
        tool.observe(launch, body, true);
        assertTrue(tool.execute(verdict).startsWith("ERROR:"));
        tool.observe(logs, body, false);
        assertFalse(tool.execute(verdict).startsWith("ERROR:"));
        tool.invalidateObservations(null);
        tool.observe(new ToolCall("again", ToolNames.COMMAND_LOGS, logs.args()), body, false);
        assertTrue(tool.execute(verdict).startsWith("ERROR:"));
        assertEquals(1, tool.snapshot().size());
    }

    @Test
    void changedFilesCannotSupplyStaleCitationsAndCorrectionAllowsARealReread(@TempDir Path workspace)
        throws IOException {
        Path file = Files.writeString(workspace.resolve("handler.txt"), "requests=1");
        var guard = new ReadTracker();
        var paths = new PathValidator(workspace);
        var reader = new ReadFileTool(paths, guard);
        var ledger = new RecordHypothesisTool(emitted::add, paths::resolve, guard);
        var read = new ToolCall("before", ToolNames.READ_FILE, Map.of("path", "handler.txt"));
        ledger.observe(read, reader.execute(read.args()), false);
        Files.writeString(file, "requests=2");
        var verdict = Map.<String, Object>of("title", "两次请求", "status", "CONFIRMED", "falsificationCriteria", "一次请求",
            "evidence", "handler.txt:1");
        assertTrue(ledger.execute(verdict).startsWith("ERROR:"));
        ledger.observe(new ToolCall("after-external", read.name(), read.args()), reader.execute(read.args()), false);
        var stale = new HashMap<>(verdict);
        stale.put("evidenceCallId", "before");
        assertTrue(ledger.execute(stale).startsWith("ERROR:"));
        ledger.invalidateObservations(null);
        ledger.observe(new ToolCall("after", read.name(), read.args()), reader.execute(read.args()), false);
        ledger.invalidateObservations("改为只检查刷新路径");
        assertTrue(ledger.execute(verdict).startsWith("ERROR:"));
        ledger.observe(new ToolCall("latest", read.name(), read.args()), reader.execute(read.args()), false);
        assertFalse(ledger.execute(verdict).startsWith("ERROR:"));
        assertEquals("latest", emitted.getFirst().evidenceCallId());
        assertEquals(3, emitted.getFirst().evidenceVersion());
        assertEquals("handler.txt:1 requests=2", emitted.getFirst().evidence());
    }

    @Test
    void boostUsesOnlyLinesDeliveredByTheCurrentRun(@TempDir Path workspace) throws IOException {
        Files.writeString(workspace.resolve("事件 日志.txt"), "clicks=1\r\nrequests=2\r\n");
        var registry = new ToolRegistry();
        registry.register(new ReadFileTool(new PathValidator(workspace)));
        registry.register(tool);
        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (messages, tools) -> switch (turns.incrementAndGet()) {
            case 1 -> new ModelResponse("",
                List.of(new ToolCall("read-1", ToolNames.READ_FILE, Map.of("path", "事件 日志.txt", "line_count", 1))));
            case 2 -> new ModelResponse("",
                List.of(
                    new ToolCall("guess", tool.name(),
                        Map.of("title", "重试", "status", "CONFIRMED", "falsificationCriteria", "请求计数为 1",
                            "evidenceCallId", "read-1", "evidence", "事件 日志.txt:2")),
                    new ToolCall("verdict", tool.name(), Map.of("title", "双击", "status", "REFUTED",
                        "falsificationCriteria", "点击计数为 1", "evidenceCallId", "read-1", "evidence", "事件 日志.txt:1"))));
            default -> new ModelResponse("还需核对请求层。", List.of());
        };
        var loop = new AgentLoop(model, registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, summary, args) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(5, 3, "system", List::of, 60_000, false)).withBoostMode(true).withSelfReview(false);
        var result = loop.run("排查重复请求", List.of(), event -> {
        });
        assertFalse(result.failed(), result.failureCode());
        assertEquals(1, emitted.size());
        assertEquals("REFUTED", emitted.getFirst().status());
        assertTrue(emitted.getFirst().evidence().contains("clicks=1"));
    }
}
