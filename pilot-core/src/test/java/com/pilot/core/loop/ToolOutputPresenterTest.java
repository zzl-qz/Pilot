package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.tool.runtime.ToolOutputArchiveReference;

class ToolOutputPresenterTest {

    @Test
    void oversizedBuildFailureLogCompactsBelowTruncationThresholdWithErrorsHeadTailAndRef() {
        StringBuilder log = new StringBuilder();
        log.append("任务ID: cmd_1\n状态: FAILED\n退出码: 1\n命令: mvnw test\n输出:\n");
        log.append("[INFO] Scanning for projects...\r\n");
        for (int i = 0; i < 600; i++) {
            log.append("[INFO] Compiling source file number ").append(i).append(" padding-text-padding-text\r\n");
        }
        log.append("[ERROR] AssertionFailedError: expected: <true> but was: <false>\r\n");
        for (int i = 0; i < 400; i++) {
            log.append("[INFO] Cleanup step ").append(i).append(" extra-verbose-log-line\r\n");
        }
        log.append("Tests run: 12, Failures: 1, Errors: 0\r\n[ERROR] BUILD FAILURE\r\n");
        String ref = "\n[工具输出存档 run_id=r1 call_id=c1；使用 read_tool_output 分页读取，禁止重放原操作]";

        String compacted = ToolOutputPresenter.compactCommandOutput(log.toString(), ref);

        assertTrue(compacted.length() <= ToolOutputPresenter.MAX_PRESENTED_CHARS,
            "定型输出必须 <= 6500 字符，实际 " + compacted.length());
        assertFalse(compacted.contains("\r"), "Windows CRLF 应统一规范化为 LF");
        assertTrue(compacted.contains("状态: FAILED"), compacted);
        assertTrue(compacted.contains("AssertionFailedError"), compacted);
        assertTrue(compacted.contains("BUILD FAILURE"), compacted);
        assertTrue(compacted.contains("Tests run: 12, Failures: 1"), compacted);
        assertTrue(compacted.endsWith(ref), compacted);

        // 首次定型后的消息低于 8,192 字符，不会被 ContextCompactor.truncateLongToolOutputs 二次改写
        List<Message> history = new ArrayList<>(
            List.of(Message.system("s"), Message.assistant("", List.of(new ToolCall("c1", "run_command", Map.of()))),
                Message.tool("c1", compacted), Message.user("继续")));
        assertEquals(0, ContextCompactor.truncateLongToolOutputs(history, history.size()));
    }

    @Test
    void shortOutputRemainsVerbatim() {
        String raw = "任务ID: cmd_2\n状态: COMPLETED\n退出码: 0\n输出:\nok";
        assertEquals(raw, ToolOutputPresenter.compactCommandOutput(raw, ""));
    }

    @Test
    void oversizedReadFileAndSearchTextCompactLineAlignedWithSpilloverHandleBelowTruncationLimit(@TempDir Path tempDir)
        throws Exception {
        StringBuilder fileContent = new StringBuilder();
        for (int i = 1; i <= 400; i++) {
            fileContent.append(i).append(" | public void method").append(i).append("() { /* line-payload-").append(i)
                .append(" */ }\n");
        }
        String raw = fileContent.toString();
        assertTrue(raw.length() > 15_000);

        Map<String, String> observations = new ConcurrentHashMap<>();
        ToolCallJournal journal = inMemoryJournal(observations);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new FakeTool(ToolNames.READ_FILE, "读文件", Map.of("type", "object"), true, true,
            args -> ToolResult.text(raw)));
        registry.register(new FakeTool(ToolNames.USE_SKILL, "激活技能", Map.of("type", "object"), true, true,
            args -> ToolResult.text("skill-step\n".repeat(1_200))));
        ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, args, structured) -> CompletableFuture.completedFuture(true)).withJournal("run_spill", journal)
            .withSpilloverDir(tempDir);

        ToolExecutor.Outcome readOutcome =
            executor.execute(new ToolCall("call_read_1", ToolNames.READ_FILE, Map.of("path", "BigService.java")), e -> {
            });
        String presented = readOutcome.result();

        assertTrue(presented.length() <= ToolOutputPresenter.GENERAL_MAX_PRESENTED_CHARS,
            "通用工具首次定型必须 <= 7800 字符（低于 8192 截断阈值），实际 " + presented.length());
        assertTrue(presented.contains("1 | public void method1()"), "必须保留头部行");
        assertTrue(presented.contains("400 | public void method400()"), "必须保留尾部行");
        String handle = ToolOutputSpillover.extractHandle(presented);
        assertFalse(handle.isEmpty(), "必须包含溢出文件句柄：" + presented);
        String ref = ToolOutputArchiveReference.trailingReference(presented);
        assertNotNull(ref, "存档引用必须位于最末尾");
        assertTrue(presented.stripTrailing().endsWith(ref), "存档引用之后不得有尾随文本");
        assertTrue(presented.indexOf(handle) < presented.indexOf(ref), "溢出句柄必须在存档引用之前");

        // 验证溢出文件确实落盘且包含完整原文
        Path spilledFile = tempDir.resolve("run_spill").resolve("read_file-call_read_1.txt");
        assertTrue(Files.isRegularFile(spilledFile), "溢出文件必须已写入：" + spilledFile);
        assertEquals(raw, Files.readString(spilledFile, StandardCharsets.UTF_8));

        // 首次定型后的输出低于 8,192 字符，不会被 ContextCompactor.truncateLongToolOutputs 事后改写破坏前缀缓存
        List<Message> history = new ArrayList<>(List.of(Message.system("s"),
            Message.assistant("",
                List.of(new ToolCall("call_read_1", ToolNames.READ_FILE, Map.of("path", "Big.java")))),
            Message.tool("call_read_1", presented), Message.user("继续")));
        assertEquals(0, ContextCompactor.truncateLongToolOutputs(history, history.size()));

        // 高水位占位符清理后仍保留溢出句柄和存档引用
        int pruned = ContextCompactor.pruneToolOutputs(history, 1_000, 1_000, history.size());
        assertEquals(1, pruned);
        String prunedText = history.get(2).content();
        assertTrue(prunedText.contains(handle), "占位符清理后必须保留溢出句柄：" + prunedText);
        assertEquals(ref, ToolOutputArchiveReference.trailingReference(prunedText), "占位符清理后存档引用仍须置尾");

        // use_skill 豁免首次截断，避免技能指令在执行中途失真
        ToolExecutor.Outcome skillOutcome =
            executor.execute(new ToolCall("call_skill_1", ToolNames.USE_SKILL, Map.of("name", "audit")), e -> {
            });
        assertTrue(skillOutcome.result().length() > 10_000, "use_skill 输出不得被首次截断");
    }

    private static ToolCallJournal inMemoryJournal(Map<String, String> observations) {
        return new ToolCallJournal() {
            @Override
            public Optional<Recorded> replay(String runId, ToolCall call) {
                return Optional.empty();
            }

            @Override
            public void record(String runId, ToolCall call, String result, List<String> changedPaths,
                List<String> checks, boolean replayable) {
            }

            @Override
            public void recordObservation(String runId, ToolCall call, String result) {
                observations.put(runId + "|" + call.callId(), result);
            }

            @Override
            public Optional<String> observation(String runId, String callId) {
                return Optional.ofNullable(observations.get(runId + "|" + callId));
            }

            @Override
            public int deleteBySession(String sessionId) {
                return 0;
            }
        };
    }
}
