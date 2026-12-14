package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.hook.Hooks;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.workspace.PathValidator;

/**
 * 续跑回放已经成功的写文件调用时，必须同步读守卫：否则后续编辑同一文件会被判成
 * 「未读 / 外部变更」，模型只能重新读一遍甚至被拒绝编辑。
 */
class ToolExecutorReplayReadGuardTest {
    @TempDir
    Path workspace;

    private static ToolCallJournal replaying(String result, String... changedPaths) {
        return new ToolCallJournal() {
            @Override
            public Optional<Recorded> replay(String runId, ToolCall call) {
                return Optional.of(new Recorded(result, List.of(changedPaths), List.of(),
                    ToolCallJournal.fingerprint(call), "", true));
            }

            @Override
            public void record(String runId, ToolCall call, String result, List<String> changedPaths,
                List<String> checks, boolean replayable) {
            }

            @Override
            public int deleteBySession(String sessionId) {
                return 0;
            }
        };
    }

    private static ToolExecutor executor(ToolRegistry registry, ToolCallJournal journal) {
        return new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            (call, result, latencyMs) -> {
            }, Hooks.none()).withJournal("run_1", journal);
    }

    @Test
    void replayedWriteMarksTheFileObservedForLaterEdits() throws IOException {
        Files.createDirectories(workspace.resolve("notes"));
        Path file = Files.writeString(workspace.resolve("notes").resolve("a.md"), "hello");
        ReadTracker reads = new ReadTracker();
        ToolRegistry registry = new ToolRegistry();
        FakeTool.Writing writeTool = FakeTool.writing("write_file", "path", null);
        registry.register(writeTool);
        registry.register(new ReadFileTool(new PathValidator(workspace), reads));

        ToolExecutor.Outcome outcome = executor(registry, replaying("已写入 notes/a.md", "notes/a.md"))
            .execute(new ToolCall("call_1", "write_file", Map.of("path", "notes/a.md", "content", "hello")), event -> {
            });

        assertEquals(0, writeTool.executions(), "回放不应该再次执行写文件");
        assertTrue(outcome.result().contains("幂等重放"), outcome.result());
        assertTrue(reads.isObserved(file), "回放成功后读守卫必须知道这个文件已经写过");
        assertTrue(reads.isFresh(file), "回放后文件没被外部改动，后续编辑不应被判成外部变更");
    }

    @Test
    void replayedWriteWithoutReadToolInTheTableStillSucceeds() {
        ToolRegistry registry = new ToolRegistry();
        FakeTool.Writing writeTool = FakeTool.writing("write_file", "path", null);
        registry.register(writeTool);

        ToolExecutor.Outcome outcome = executor(registry, replaying("已写入", "notes/b.md"))
            .execute(new ToolCall("call_1", "write_file", Map.of("path", "notes/b.md", "content", "x")), event -> {
            });

        assertEquals(0, writeTool.executions());
        assertFalse(outcome.result().startsWith("ERROR:"), outcome.result());
    }

    @Test
    void unresolvableReplayedPathDoesNotAbortTheReplay() {
        ReadTracker reads = new ReadTracker();
        ToolRegistry registry = new ToolRegistry();
        FakeTool.Writing writeTool = FakeTool.writing("write_file", "path", null);
        registry.register(writeTool);
        registry.register(new ReadFileTool(new PathValidator(workspace), reads));

        ToolExecutor.Outcome outcome = executor(registry, replaying("已写入", "../outside.txt"))
            .execute(new ToolCall("call_1", "write_file", Map.of("path", "../outside.txt", "content", "x")), event -> {
            });

        assertEquals(0, writeTool.executions());
        assertTrue(outcome.result().contains("幂等重放"), outcome.result());
        assertFalse(reads.isObserved(workspace.getParent().resolve("outside.txt")));
    }
}
