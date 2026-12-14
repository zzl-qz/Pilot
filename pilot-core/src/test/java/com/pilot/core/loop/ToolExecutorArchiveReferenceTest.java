package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.hook.Hooks;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.tool.runtime.ToolOutputArchiveReference;

/**
 * 归档引用必须压在最终工具结果的最末尾：{@link ToolOutputArchiveReference} 靠行尾锚点识别，
 * PostToolUse 反馈一旦追加在后面，压缩阶段就会丢掉「怎么找回原文」的唯一线索。
 */
class ToolExecutorArchiveReferenceTest {
    @TempDir
    Path workspace;

    private final Map<String, String> observations = new ConcurrentHashMap<>();

    private ToolCallJournal journal() {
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

    private ToolCallJournal brokenJournal() {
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
                throw new IllegalStateException("账本不可用");
            }

            @Override
            public int deleteBySession(String sessionId) {
                return 0;
            }
        };
    }

    private static FakeTool commandTool() {
        return new FakeTool("run_command", "执行命令", Map.of("type", "object"), false, false,
            args -> ToolResult.text(String.valueOf(args.getOrDefault("result", "退出码: 0"))));
    }

    private ToolExecutor executor(ToolCallJournal journal, Hooks hooks) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(commandTool());
        return new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, args, structured) -> java.util.concurrent.CompletableFuture.completedFuture(true),
            (call, result, latencyMs) -> {
            }, hooks).withJournal("run_1", journal);
    }

    private Hooks hooks(String json) throws IOException {
        Path dir = workspace.resolve(".pilot");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("settings.json"), json);
        return Hooks.load(workspace);
    }

    @Test
    void archiveReferenceStaysAtTheEndEvenWhenPostToolUseAppendsOutput() throws IOException {
        Hooks loaded = hooks("""
            {"hooks":{"PostToolUse":[{"matcher":"run_command","command":"echo 还有 2 处告警"}]}}
            """);
        String body = "退出码: 0\n" + "x".repeat(9_000);

        ToolExecutor.Outcome outcome = executor(journal(), loaded)
            .execute(new ToolCall("call_long", "run_command", Map.of("result", body)), event -> {
            });

        String result = outcome.result();
        assertTrue(result.contains("还有 2 处告警"), result.substring(Math.max(0, result.length() - 400)));
        String ref = ToolOutputArchiveReference.trailingReference(result);
        assertNotNull(ref, "归档引用必须在结果末尾：" + result.substring(Math.max(0, result.length() - 400)));
        assertTrue(ref.contains("run_id=run_1"), ref);
        assertTrue(ref.contains("call_id=call_long"), ref);
        assertTrue(result.indexOf("还有 2 处告警") < result.indexOf(ref), "钩子输出必须在归档引用之前");
        assertTrue(observations.getOrDefault("run_1|call_long", "").contains("退出码: 0"), "原文仍要落库");
    }

    @Test
    void compactedOutputWithoutHooksStillEndsWithTheReference() {
        String body = "退出码: 0\n" + "y".repeat(9_000);

        ToolExecutor.Outcome outcome = executor(journal(), Hooks.none())
            .execute(new ToolCall("call_plain", "run_command", Map.of("result", body)), event -> {
            });

        String ref = ToolOutputArchiveReference.trailingReference(outcome.result());
        assertNotNull(ref, outcome.result());
        assertTrue(outcome.result().stripTrailing().endsWith(ref), "引用后面不允许再有其他文本");
    }

    @Test
    void failedArchiveMarksOutputButNeverDropsIt() {
        ToolExecutor.Outcome outcome = executor(brokenJournal(), Hooks.none())
            .execute(new ToolCall("call_broken", "run_command", Map.of("result", "退出码: 0\n" + "z".repeat(9_000))),
                event -> {
                });

        assertTrue(ToolOutputArchiveReference.isUnarchived(outcome.result()));
        assertNull(ToolOutputArchiveReference.trailingReference(outcome.result()));
        assertEquals(0, outcome.changedPaths().size());
        assertFalse(outcome.result().startsWith("ERROR:"));
    }
}
