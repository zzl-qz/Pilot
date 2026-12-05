package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.EventType;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.hook.Hooks;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.testing.EventAssert;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ToolCallJournal;

class ToolExecutorJournalTest {

    private static FakeTool.Writing writeTool() {
        return FakeTool.writing("write_file", "path", null);
    }

    private static FakeTool commandTool() {
        return new FakeTool("run_command", "执行命令", Map.of("type", "object"), false, false,
            args -> ToolResult.text(String.valueOf(args.getOrDefault("result", "退出码: 0"))));
    }

    /** 按 fingerprint 记录，模拟持久化账本。 */
    static final class RecordingJournal implements ToolCallJournal {
        final Map<String, Recorded> entries = new LinkedHashMap<>();
        final Map<String, String> observations = new LinkedHashMap<>();

        @Override
        public void recordObservation(String runId, ToolCall call, String result) {
            observations.put(runId + "|" + call.callId(), result);
        }

        @Override
        public Optional<String> observation(String runId, String callId) {
            return Optional.ofNullable(observations.get(runId + "|" + callId));
        }

        @Override
        public Optional<Recorded> replay(String runId, ToolCall call) {
            return Optional.ofNullable(entries.get(runId + "|" + ToolCallJournal.fingerprint(call)));
        }

        @Override
        public void record(String runId, ToolCall call, String result, List<String> changedPaths, List<String> checks,
            boolean replayable) {
            if (!replayable) {
                return;
            }
            entries.put(runId + "|" + ToolCallJournal.fingerprint(call),
                new Recorded(result, changedPaths, checks, ToolCallJournal.fingerprint(call), "", true));
        }

        @Override
        public int deleteBySession(String sessionId) {
            int size = entries.size();
            entries.clear();
            return size;
        }
    }

    private static ToolExecutor executor(Tool tool, ToolCallJournal journal) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        return new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            (call, result, latencyMs) -> {
            }, Hooks.none()).withJournal("run_1", journal);
    }

    @Test
    void archiveMetadataCannotTurnBlankResultIntoSuccessfulEvidence() {
        for (ToolCallJournal journal : List.of(new RecordingJournal(), ToolCallJournal.none())) {
            for (String raw : List.of("", " \n\t")) {
                ToolExecutor.Outcome outcome = executor(commandTool(), journal)
                    .execute(new ToolCall("empty", "run_command", Map.of("result", raw)), event -> {
                    });
                assertEquals(ToolExecutor.OutcomeStatus.EMPTY, outcome.status());
                assertFalse(outcome.usableEvidence());
                assertFalse(outcome.result().contains("read_tool_output"), outcome.result());
            }
        }
    }

    @Test
    void longObservationKeepsTheArchivePointer() {
        RecordingJournal journal = new RecordingJournal();
        String body = "退出码: 0\n" + "x".repeat(4_000);
        ToolExecutor.Outcome outcome = executor(commandTool(), journal)
            .execute(new ToolCall("long", "run_command", Map.of("result", body)), event -> {
            });

        assertTrue(outcome.result().contains("read_tool_output"), outcome.result());
        assertTrue(journal.observations.get("run_1|long").contains("退出码: 0"));
    }

    @Test
    void identicalWriteIsReplayedInsteadOfExecutedTwice() {
        FakeTool.Writing tool = writeTool();
        RecordingJournal journal = new RecordingJournal();
        ToolExecutor executor = executor(tool, journal);
        List<SessionEvent> events = new ArrayList<>();

        ToolExecutor.Outcome first = executor.execute(
            new ToolCall("call_1", "write_file", Map.of("path", "notes/a.md", "content", "hello")), events::add);
        ToolExecutor.Outcome second = executor.execute(
            new ToolCall("call_2", "write_file", Map.of("path", "notes/a.md", "content", "hello")), events::add);

        assertEquals(1, tool.executions(), "第二次相同参数的写文件调用应复用结果");
        assertTrue(first.usableEvidence());
        assertTrue(second.usableEvidence());
        assertTrue(second.result().contains("幂等重放"), second.result());
        assertEquals(List.of("notes/a.md"), second.changedPaths());
        EventAssert.assertContainsType(events, EventType.TOOL_COMPLETED);
    }

    @Test
    void differentArgumentsRunAgain() {
        FakeTool.Writing tool = writeTool();
        ToolExecutor executor = executor(tool, new RecordingJournal());

        executor.execute(new ToolCall("call_1", "write_file", Map.of("path", "a.md", "content", "one")), event -> {
        });
        executor.execute(new ToolCall("call_2", "write_file", Map.of("path", "a.md", "content", "two")), event -> {
        });

        assertEquals(2, tool.executions());
    }

    @Test
    void commandsAreNeverReplayed() {
        FakeTool tool = commandTool();
        ToolExecutor executor = executor(tool, new RecordingJournal());

        executor.execute(new ToolCall("call_1", "run_command", Map.of("command", "mvn test")), event -> {
        });
        executor.execute(new ToolCall("call_2", "run_command", Map.of("command", "mvn test")), event -> {
        });

        // 命令重跑是预期行为：测试要重新执行，不能被「幂等」吞掉
        assertEquals(2, tool.executions());
    }

    @Test
    void journalFailureDoesNotBreakExecution() {
        FakeTool.Writing tool = writeTool();
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        ToolCallJournal broken = new ToolCallJournal() {
            @Override
            public Optional<Recorded> replay(String runId, ToolCall call) {
                throw new IllegalStateException("ledger down");
            }

            @Override
            public void record(String runId, ToolCall call, String result, List<String> changedPaths,
                List<String> checks, boolean replayable) {
                throw new IllegalStateException("ledger down");
            }

            @Override
            public int deleteBySession(String sessionId) {
                return 0;
            }
        };
        ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), (call, result, latencyMs) -> {
            }, Hooks.none()).withJournal("run_1", broken);

        ToolExecutor.Outcome outcome =
            executor.execute(new ToolCall("call_1", "write_file", Map.of("path", "a.md", "content", "x")), event -> {
            });

        assertEquals(1, tool.executions());
        assertFalse(outcome.result().startsWith("ERROR:"));
    }
}
