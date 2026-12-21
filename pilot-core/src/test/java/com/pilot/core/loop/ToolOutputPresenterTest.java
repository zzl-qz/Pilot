package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.agent.ReadToolOutputTool;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.tool.runtime.ToolOutputArchiveReference;
import com.pilot.core.workspace.PathValidator;

class ToolOutputPresenterTest {

    @Test
    void oversizedBuildFailureLogCompactsBelowPresentedBudgetWithErrorsHeadTailAndRef() {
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

        assertEquals(16_000, ToolOutputPresenter.COMPACT_TRIGGER_CHARS);
        assertEquals(16_500, ToolOutputPresenter.MAX_PRESENTED_CHARS);
        assertTrue(compacted.length() <= ToolOutputPresenter.MAX_PRESENTED_CHARS,
            "定型输出必须 <= 16500 字符，实际 " + compacted.length());
        assertFalse(compacted.contains("\r"), "Windows CRLF 应统一规范化为 LF");
        assertTrue(compacted.contains("状态: FAILED"), compacted);
        assertTrue(compacted.contains("AssertionFailedError"), compacted);
        assertTrue(compacted.contains("BUILD FAILURE"), compacted);
        assertTrue(compacted.contains("Tests run: 12, Failures: 1"), compacted);
        assertTrue(compacted.endsWith(ref), compacted);

        // 12,000 字符以内的完整堆栈应原样保留，不再被 6,000 字符旧阈值拦腰截断
        String mediumStack = "任务ID: cmd_mid\n状态: FAILED\n退出码: 1\n输出:\n" + "line-of-stack\n".repeat(800);
        assertTrue(mediumStack.length() > 10_000 && mediumStack.length() < ToolOutputPresenter.COMPACT_TRIGGER_CHARS);
        assertEquals(mediumStack, ToolOutputPresenter.compactCommandOutput(mediumStack, ""));
    }

    @Test
    void shortOutputRemainsVerbatim() {
        String raw = "任务ID: cmd_2\n状态: COMPLETED\n退出码: 0\n输出:\nok";
        assertEquals(raw, ToolOutputPresenter.compactCommandOutput(raw, ""));
    }

    @Test
    void oversizedReadFileAndSearchTextCompactLineAlignedWithSpilloverHandleBelowTruncationLimit(@TempDir Path tempDir)
        throws Exception {
        StringBuilder mediumFile = new StringBuilder();
        for (int i = 1; i <= 260; i++) {
            mediumFile.append(i).append(" | public void method").append(i).append("() { /* payload-").append(i)
                .append(" */ }\n");
        }
        String mediumRaw = mediumFile.toString();
        assertTrue(
            mediumRaw.length() > 12_000 && mediumRaw.length() < ToolOutputPresenter.READ_FILE_COMPACT_TRIGGER_CHARS);

        StringBuilder hugeFile = new StringBuilder();
        for (int i = 1; i <= 600; i++) {
            hugeFile.append(i).append(" | public void hugeMethod").append(i).append("() { /* line-payload-").append(i)
                .append(" */ }\n");
        }
        String hugeRaw = hugeFile.toString();
        assertTrue(hugeRaw.length() > ToolOutputPresenter.READ_FILE_COMPACT_TRIGGER_CHARS);

        StringBuilder searchRawBuilder = new StringBuilder();
        for (int i = 1; i <= 250; i++) {
            searchRawBuilder.append("src/Service").append(i).append(".java:").append(i)
                .append(": matched line payload for search_text ").append(i).append('\n');
        }
        String searchRaw = searchRawBuilder.toString();
        assertTrue(searchRaw.length() > 12_000);

        Map<String, String> observations = new ConcurrentHashMap<>();
        ToolCallJournal journal = inMemoryJournal(observations);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new FakeTool(ToolNames.READ_FILE, "读文件", Map.of("type", "object"), true, true,
            args -> ToolResult.text("Huge.java".equals(args.get("path")) ? hugeRaw : mediumRaw)));
        registry.register(new FakeTool(ToolNames.SEARCH_TEXT, "搜文本", Map.of("type", "object"), true, true,
            args -> ToolResult.text(searchRaw)));
        registry.register(new FakeTool(ToolNames.USE_SKILL, "激活技能", Map.of("type", "object"), true, true,
            args -> ToolResult.text("skill-step\n".repeat(1_200))));
        ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, args, structured) -> CompletableFuture.completedFuture(true)).withJournal("run_spill", journal)
            .withSpilloverDir(tempDir);

        // 常规 200-400 行源码（~15KB）必须完整返回，不得拦腰截断诱发十余次反复分页重读
        ToolExecutor.Outcome mediumReadOutcome =
            executor.execute(new ToolCall("call_read_med", ToolNames.READ_FILE, Map.of("path", "Medium.java")), e -> {
            });
        assertTrue(mediumReadOutcome.result().contains("130 | public void method130()"), "常规源码中间行必须完整保留");

        // 超大文件（>24KB）在有 journal 时不再双写 /tmp 溢出文件，直接以 journal 为单一存储源
        ToolExecutor.Outcome hugeReadOutcome =
            executor.execute(new ToolCall("call_read_huge", ToolNames.READ_FILE, Map.of("path", "Huge.java")), e -> {
            });
        String hugePresented = hugeReadOutcome.result();
        assertTrue(hugePresented.length() <= ToolOutputPresenter.READ_FILE_MAX_PRESENTED_CHARS,
            "超大文件定型必须 <= 23500 字符，实际 " + hugePresented.length());
        assertTrue(hugePresented.contains("1 | public void hugeMethod1()"), "必须保留头部行");
        assertTrue(hugePresented.contains("600 | public void hugeMethod600()"), "必须保留尾部行");
        assertTrue(ToolOutputSpillover.extractHandle(hugePresented).isEmpty(), "有 journal 时不应再附加 /tmp 溢出句柄");
        assertNotNull(ToolOutputArchiveReference.trailingReference(hugePresented), "超大文件必须带 journal 存档引用");

        // 即使定型结果超过 8192 字符，已首尾定型的输出在 87% 水位也不会被 Tier-2 二次原地改写破坏热前缀缓存
        List<Message> hugeHistory = new ArrayList<>(List.of(Message.system("s"),
            Message.assistant("",
                List.of(new ToolCall("call_read_huge", ToolNames.READ_FILE, Map.of("path", "Huge.java")))),
            Message.tool("call_read_huge", hugePresented), Message.user("继续")));
        assertEquals(0, ContextCompactor.truncateLongToolOutputs(hugeHistory, hugeHistory.size()));

        // search_text 等检索类工具仍严格定型在 7800 字符以内（低于 8192 截断阈值）
        ToolExecutor.Outcome searchOutcome =
            executor.execute(new ToolCall("call_search_1", ToolNames.SEARCH_TEXT, Map.of("pattern", "payload")), e -> {
            });
        String presented = searchOutcome.result();

        assertTrue(presented.length() <= ToolOutputPresenter.GENERAL_MAX_PRESENTED_CHARS,
            "通用检索工具首次定型必须 <= 7800 字符（低于 8192 截断阈值），实际 " + presented.length());
        assertTrue(presented.contains("src/Service1.java:1:"), "必须保留头部命中");
        assertTrue(presented.contains("src/Service250.java:250:"), "必须保留尾部命中");
        String ref = ToolOutputArchiveReference.trailingReference(presented);
        assertNotNull(ref, "存档引用必须位于最末尾");
        assertTrue(presented.stripTrailing().endsWith(ref), "存档引用之后不得有尾随文本");

        // 有 journal 时不再双写临时溢出文件
        Path spilledFile = tempDir.resolve("run_spill").resolve("search_text-call_search_1.txt");
        assertFalse(Files.exists(spilledFile), "有 journal 时不应双写溢出文件：" + spilledFile);

        // read_tool_output 支持按 query 与 line_start/line_count 检索 journal 原文
        var reader = new ReadToolOutputTool(journal, tempDir);
        String queryResult =
            reader.execute(Map.of("run_id", "run_spill", "call_id", "call_search_1", "query", "Service128.java"));
        assertTrue(queryResult.contains("matches=1") && queryResult.contains("Service128.java"), queryResult);
        String lineSlice = reader
            .execute(Map.of("run_id", "run_spill", "call_id", "call_search_1", "line_start", 10, "line_count", 3));
        assertTrue(
            lineSlice.contains("10 | src/Service10.java:10:") && lineSlice.contains("12 | src/Service12.java:12:"),
            lineSlice);

        // 首次定型后的输出低于 8,192 字符，不会被 ContextCompactor.truncateLongToolOutputs 事后改写破坏前缀缓存
        List<Message> history = new ArrayList<>(List.of(Message.system("s"),
            Message.assistant("",
                List.of(new ToolCall("call_search_1", ToolNames.SEARCH_TEXT, Map.of("pattern", "payload")))),
            Message.tool("call_search_1", presented), Message.user("继续")));
        assertEquals(0, ContextCompactor.truncateLongToolOutputs(history, history.size()));

        // 无 journal 模式下写入溢出文件，返回 spill_id 句柄且可经 read_tool_output(spill_id, query) 恢复原文
        ToolExecutor noJournalExecutor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, args, structured) -> CompletableFuture.completedFuture(true)).withSpilloverDir(tempDir);
        ToolExecutor.Outcome noJournalOutcome = noJournalExecutor
            .execute(new ToolCall("call_no_journal", ToolNames.SEARCH_TEXT, Map.of("pattern", "payload")), e -> {
            });
        String handle = ToolOutputSpillover.extractHandle(noJournalOutcome.result());
        assertFalse(handle.isEmpty(), "无 journal 模式必须包含溢出文件句柄：" + noJournalOutcome.result());
        assertTrue(handle.contains("spill_id=run/search_text-call_no_journal.txt"), handle);
        String fromSpill =
            reader.execute(Map.of("spill_id", "run/search_text-call_no_journal.txt", "query", "Service200.java"));
        assertTrue(fromSpill.contains("matches=1") && fromSpill.contains("Service200.java"), fromSpill);
        String traversalBlocked = reader.execute(Map.of("spill_id", "../escape.txt"));
        assertTrue(traversalBlocked.startsWith("ERROR:"), traversalBlocked);

        // 高水位占位符清理后仍保留溢出句柄
        List<Message> noJournalHistory = new ArrayList<>(List.of(Message.system("s"),
            Message.assistant("",
                List.of(new ToolCall("call_no_journal", ToolNames.SEARCH_TEXT, Map.of("pattern", "payload")))),
            Message.tool("call_no_journal", noJournalOutcome.result()), Message.user("继续")));
        int pruned = ContextCompactor.pruneToolOutputs(noJournalHistory, 1_000, 1_000, noJournalHistory.size());
        assertEquals(1, pruned);
        String prunedText = noJournalHistory.get(2).content();
        assertTrue(prunedText.contains(handle), "占位符清理后必须保留溢出句柄：" + prunedText);

        // use_skill 豁免首次截断，避免技能指令在执行中途失真
        ToolExecutor.Outcome skillOutcome =
            executor.execute(new ToolCall("call_skill_1", ToolNames.USE_SKILL, Map.of("name", "audit")), e -> {
            });
        assertTrue(skillOutcome.result().length() > 10_000, "use_skill 输出不得被首次截断");
    }

    @Test
    void readFileThroughToolExecutorNeverLocksOutMiddleLinesAfterLargeWindowRead(@TempDir Path tempDir)
        throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        StringBuilder source = new StringBuilder();
        for (int i = 1; i <= 750; i++) {
            source.append("    public void handler").append(i).append("() { /* streaming request body handler payload ")
                .append(i).append(" */ }\n");
        }
        Files.writeString(workspace.resolve("BigPlugin.java"), source.toString());

        Map<String, String> observations = new ConcurrentHashMap<>();
        ToolCallJournal journal = inMemoryJournal(observations);
        ReadTracker tracker = new ReadTracker();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadFileTool(new PathValidator(workspace), tracker));
        ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, args, structured) -> CompletableFuture.completedFuture(true)).withJournal("run_read", journal)
            .withSpilloverDir(tempDir.resolve("spill"));

        ToolExecutor.Outcome first = executor.execute(new ToolCall("call_1", ToolNames.READ_FILE,
            Map.of("path", "BigPlugin.java", "start_line", 1, "line_count", 700)), e -> {
            });
        assertFalse(first.result().contains("输出已按首尾定型"), "ReadFileTool 应在字符上限内按整行切页，不应触发中间掏空: " + first.result());

        ToolExecutor.Outcome middle = executor.execute(new ToolCall("call_2", ToolNames.READ_FILE,
            Map.of("path", "BigPlugin.java", "start_line", 490, "line_count", 135)), e -> {
            });
        assertFalse(middle.result().startsWith("文件未变化"), "读取中段行绝不能被已交付去重缓存误拦: " + middle.result());
        assertTrue(middle.result().contains("490 |     public void handler490()"), middle.result());
        assertTrue(middle.result().contains("610 |     public void handler610()"), middle.result());
    }

    @Test
    void editFileMissingPathGivesActionableErrorWithoutMisleadingReadHint(@TempDir Path tempDir) throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Files.writeString(workspace.resolve("Demo.java"), "class Demo {}\n");

        ReadTracker tracker = new ReadTracker();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new EditFileTool(new PathValidator(workspace), SnapshotSink.none(), tracker));
        ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, args, structured) -> CompletableFuture.completedFuture(true));

        Map<String, Object> missingPathArgs =
            Map.of("edits", List.of(Map.of("old_string", "Demo", "new_string", "Demo2")));
        ToolExecutor.Outcome first = executor.execute(new ToolCall("e1", ToolNames.EDIT_FILE, missingPathArgs), e -> {
        });
        ToolExecutor.Outcome second = executor.execute(new ToolCall("e2", ToolNames.EDIT_FILE, missingPathArgs), e -> {
        });

        assertTrue(first.result().contains("缺少参数 path"), first.result());
        assertTrue(first.result().contains("files"), first.result());
        assertFalse(second.result().contains("不要继续猜原文"), "缺少 path 参数属于格式错误，不应追加误导性的重读文件自纠偏提示: " + second.result());

        // 真正的内容失配连错 2 次仍应触发自纠偏提示
        Path demoFile = workspace.resolve("Demo.java");
        tracker.observedRead(demoFile, tracker.observationStamp(demoFile), 1, 1, 1);
        Map<String, Object> mismatchArgs =
            Map.of("path", "Demo.java", "old_string", "NotPresent", "new_string", "Other");
        ToolExecutor.Outcome m1 = executor.execute(new ToolCall("e3", ToolNames.EDIT_FILE, mismatchArgs), e -> {
        });
        ToolExecutor.Outcome m2 = executor.execute(new ToolCall("e4", ToolNames.EDIT_FILE, mismatchArgs), e -> {
        });
        assertFalse(m1.result().contains("[连续补丁失败提示]"), m1.result());
        assertTrue(m2.result().contains("[连续补丁失败提示]"), m2.result());
    }

    @Test
    void longAssertionFailedLinePreservesBothExpectedAndActualPathsInHighlights() {
        StringBuilder log = new StringBuilder();
        log.append("任务ID: cmd_9\n状态: FAILED\n退出码: 1\n命令: mvnw test\n输出:\n");
        for (int i = 0; i < 300; i++) {
            log.append("[INFO] Compiling module item ").append(i).append(" padding-padding-padding\n");
        }
        log.append("org.opentest4j.AssertionFailedError: expected: ").append(
            "</var/folders/v3/fbb0zyg91pd0qyt0gp6fnqcc0000gn/T/junit18060927327937520286/custom-rover.config-actions.db>")
            .append(" but was: ").append(
                "</var/folders/v3/fbb0zyg91pd0qyt0gp6fnqcc0000gn/T/junit18060927327937520286/routes.overlay.config-actions.db>\n");
        for (int i = 0; i < 200; i++) {
            log.append("[INFO] After step ").append(i).append(" padding-padding\n");
        }
        String compacted = ToolOutputPresenter.compactCommandOutput(log.toString(), "");
        assertTrue(compacted.contains("custom-rover.config-actions.db"), compacted);
        assertTrue(compacted.contains("routes.overlay.config-actions.db"),
            "长路径断言失败行不得把 but was: 实际文件名截断丢失：" + compacted);
        assertTrue(compacted.length() <= ToolOutputPresenter.MAX_PRESENTED_CHARS);
    }

    @Test
    void filtersMavenInfoDeprecationNoiseAndPreservesMockitoNpeSignatureTailUnderTightBudget() {
        StringBuilder log = new StringBuilder();
        log.append("任务ID: cmd_java\n状态: FAILED\n退出码: 1\n命令: ./mvnw -Dtest=CustomerShareReceptionLinkTest test\n输出:\n");
        log.append("[INFO] /repo/src/test/java/ApiFailureFeedbackTest.java: 某些输入文件使用或覆盖了已过时的 API。\n");
        log.append(
            "[INFO] /repo/src/test/java/ApiExceptionTest.java: Recompile with -Xlint:deprecation for details.\n");
        log.append("[WARNING] /repo/src/test/java/LegacyExceptionUtil.java: unchecked cast\n");
        for (int i = 0; i < 350; i++) {
            log.append("[INFO] Compiling java source entry ").append(i).append(" padding-padding-padding\n");
        }
        String npeTail = "java.util.List, boolean, boolean)\" is null";
        String longNpe =
            "java.lang.NullPointerException: Cannot invoke \"com.rst.crm.reception.entity.Reception.getId()\" "
                + "because the return value of \"com.rst.crm.reception.service.ReceptionService.assignHostsFromShare("
                + "java.lang.Long, java.lang.Long, java.lang.Long, java.lang.String, java.lang.String, "
                + "com.rst.crm.customer.model.ContactMaskMode, java.time.LocalDateTime, java.lang.String, "
                + "com.rst.crm.reception.dto.ReceptionDelegationContext, java.lang.String, java.lang.String, "
                + "java.lang.String, java.lang.String, java.lang.String, java.lang.String, " + npeTail;
        log.append("[ERROR] ").append(longNpe).append('\n');
        for (int i = 0; i < 200; i++) {
            log.append("[INFO] Post-step log line ").append(i).append(" extra-padding-content-here\n");
        }
        log.append("[INFO] Tests run: 28, Failures: 0, Errors: 1, Skipped: 0\n");
        log.append("[INFO] BUILD FAILURE\n");

        // 附加较长存档引用触发 bodyBudget 二次收紧，验证 [关键摘要/错误行] 与 NPE 尾部签名均完整保留
        String longRef = "\n[工具输出存档 run_id=r_long call_id=c_long " + "x".repeat(420) + "]";
        String compacted = ToolOutputPresenter.compactCommandOutput(log.toString(), longRef);

        assertTrue(compacted.length() <= ToolOutputPresenter.MAX_PRESENTED_CHARS,
            "定型输出必须 <= 16500，实际: " + compacted.length());
        int summaryStart = compacted.indexOf("[关键摘要/错误行]");
        int headStart = compacted.indexOf("[输出开头]");
        String summaryBlock =
            summaryStart >= 0 && headStart > summaryStart ? compacted.substring(summaryStart, headStart) : compacted;
        assertFalse(summaryBlock.contains("ApiFailureFeedbackTest.java"), "INFO 过时 API 提示不得混入关键错误摘要: " + summaryBlock);
        assertFalse(summaryBlock.contains("ApiExceptionTest.java"), summaryBlock);
        assertFalse(summaryBlock.contains("LegacyExceptionUtil.java"), summaryBlock);
        assertTrue(summaryBlock.contains("NullPointerException"), summaryBlock);
        assertTrue(summaryBlock.contains(npeTail), "超长 Mockito NPE 必须头尾保留尾部方法参数签名: " + summaryBlock);
        assertTrue(summaryBlock.contains("Tests run: 28, Failures: 0, Errors: 1"), summaryBlock);
        assertTrue(summaryBlock.contains("BUILD FAILURE"), summaryBlock);
    }

    @Test
    void highlightsPrioritizeFailureDigestAndAssertionsOverVerboseTempDirCleanupErrors() {
        StringBuilder log = new StringBuilder();
        log.append("任务ID: cmd_10\n状态: FAILED\n退出码: 1\n命令: mvn -pl rover-gateway-core test\n输出:\n");
        for (int i = 0; i < 12; i++) {
            log.append("[ERROR]   GatewayRuntimeChangeTest.case").append(i)
                .append(" » IO Failed to delete temp directory C:\\Temp\\junit-").append(i).append("-")
                .append("x".repeat(260)).append("\n");
        }
        log.append("normal log\n".repeat(400));
        log.append("[失败摘要]\n");
        log.append("- InstanceCircuitBreakerAbandonTest.abandonedProbe:42 expected: <1> but was: <0>\n");
        log.append("- Tests run: 120, Failures: 1, Errors: 12, Skipped: 0\n");
        log.append("[INFO] BUILD FAILURE\n");

        String compacted = ToolOutputPresenter.compactCommandOutput(log.toString(), "");
        int summaryStart = compacted.indexOf("[关键摘要/错误行]");
        int headStart = compacted.indexOf("[输出开头]");
        String summaryBlock =
            summaryStart >= 0 && headStart > summaryStart ? compacted.substring(summaryStart, headStart) : compacted;
        assertTrue(summaryBlock.contains("InstanceCircuitBreakerAbandonTest.abandonedProbe:42"), summaryBlock);
        assertTrue(summaryBlock.contains("Tests run: 120, Failures: 1, Errors: 12, Skipped: 0"), summaryBlock);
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
