package com.pilot.server.ide.debug;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.workspace.PathValidator;
import com.pilot.server.ide.debug.DebugModels.AiDebugSnapshot;
import com.pilot.server.ide.debug.DebugModels.ConsoleEntry;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.SourceContextLine;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

/** 断点现场 AI 快照构造器：采集暂停行前后 30 行源码、调用栈、局部变量、近期输出与结构化提示词。 */
final class DebugSnapshotBuilder {
    private static final Logger LOG = LoggerFactory.getLogger(DebugSnapshotBuilder.class);
    private static final int SNAPSHOT_CONTEXT_RADIUS = 30;
    private static final int SNAPSHOT_OUTPUT_LINES = 40;

    private DebugSnapshotBuilder() {
    }

    static AiDebugSnapshot build(Path workspaceRoot, DebugAdapter adapter, String frameId) {
        if (adapter.state() != DebugSessionState.PAUSED) {
            throw new IllegalStateException("仅支持在断点或单步暂停态生成 AI 现场快照");
        }
        String threadId = adapter.currentThreadId();
        List<StackFrameInfo> callStack = adapter.frames(threadId);
        StackFrameInfo target = pickFrame(callStack, frameId, adapter.currentLocation());
        List<VariableInfo> locals = target == null ? List.of() : adapter.variables(target.frameId(), null);
        List<ConsoleEntry> recentOutput = adapter.recentOutput(SNAPSHOT_OUTPUT_LINES);
        List<SourceContextLine> sourceContext = readSourceContext(workspaceRoot, target);
        String reason = adapter.lastPauseReason() == null ? "paused" : adapter.lastPauseReason();
        AiDebugSnapshot draft = new AiDebugSnapshot(adapter.debugId(), adapter.runtime().wire(), adapter.state().wire(),
            reason, threadId, target, sourceContext, callStack, locals, recentOutput, "");
        String prompt = buildAgentPrompt(adapter.mode().wire(), draft, adapter.lastPauseDescription());
        return new AiDebugSnapshot(draft.debugId(), draft.runtime(), draft.state(), draft.reason(), draft.threadId(),
            draft.location(), draft.sourceContext(), draft.callStack(), draft.locals(), draft.recentOutput(), prompt);
    }

    private static StackFrameInfo pickFrame(List<StackFrameInfo> frames, String frameId, StackFrameInfo fallback) {
        if (frames == null || frames.isEmpty()) {
            return fallback;
        }
        if (frameId != null && !frameId.isBlank()) {
            return frames.stream().filter(f -> frameId.equals(f.frameId())).findFirst().orElse(frames.get(0));
        }
        return frames.get(0);
    }

    private static List<SourceContextLine> readSourceContext(Path workspaceRoot, StackFrameInfo location) {
        if (location == null || !location.inProject() || location.sourcePath() == null || location.line() < 1) {
            return List.of();
        }
        try {
            Path file = new PathValidator(workspaceRoot).resolve(location.sourcePath());
            if (!Files.isRegularFile(file)) {
                return List.of();
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int start = Math.max(1, location.line() - SNAPSHOT_CONTEXT_RADIUS);
            int end = Math.min(lines.size(), location.line() + SNAPSHOT_CONTEXT_RADIUS);
            List<SourceContextLine> out = new ArrayList<>(Math.max(0, end - start + 1));
            for (int lineNo = start; lineNo <= end; lineNo++) {
                out.add(new SourceContextLine(lineNo, lines.get(lineNo - 1), lineNo == location.line()));
            }
            return List.copyOf(out);
        } catch (IOException | RuntimeException e) {
            LOG.debug("读取断点源码上下文失败 {}: {}", location.sourcePath(), e.getMessage());
            return List.of();
        }
    }

    private static String buildAgentPrompt(String mode, AiDebugSnapshot snap, String pauseDesc) {
        StringBuilder sb = new StringBuilder();
        sb.append("### Debug Breakpoint Snapshot\n");
        sb.append("- Runtime: ").append(snap.runtime()).append(" (").append(mode).append(")\n");
        sb.append("- Pause Reason: ").append(snap.reason());
        if (pauseDesc != null && !pauseDesc.isBlank()) {
            sb.append(" — ").append(pauseDesc);
        }
        sb.append(" | Thread: ").append(snap.threadId() == null ? "unknown" : snap.threadId()).append('\n');
        StackFrameInfo location = snap.location();
        if (location != null) {
            sb.append("- Location: `").append(location.sourcePath()).append(':').append(location.line())
                .append("` in `").append(location.name()).append("`\n");
        }
        if (!snap.sourceContext().isEmpty()) {
            sb.append("\n#### Source Context\n```\n");
            for (SourceContextLine line : snap.sourceContext()) {
                sb.append(line.current() ? ">>> " : "    ")
                    .append(String.format("%4d | %s%n", line.line(), line.text()));
            }
            sb.append("```\n");
        }
        if (!snap.locals().isEmpty()) {
            sb.append("\n#### Local Variables\n");
            for (VariableInfo var : snap.locals()) {
                sb.append("- `").append(var.name()).append("` (").append(var.type()).append(") = ").append(var.value())
                    .append('\n');
            }
        }
        if (!snap.callStack().isEmpty()) {
            sb.append("\n#### Call Stack\n");
            for (int i = 0; i < Math.min(snap.callStack().size(), 15); i++) {
                StackFrameInfo f = snap.callStack().get(i);
                sb.append(i).append(". `").append(f.name()).append("` at `").append(f.sourcePath()).append(':')
                    .append(f.line()).append("`\n");
            }
        }
        if (!snap.recentOutput().isEmpty()) {
            sb.append("\n#### Recent Console Output\n```\n");
            for (ConsoleEntry entry : snap.recentOutput()) {
                sb.append('[').append(entry.stream()).append("] ").append(entry.text()).append('\n');
            }
            sb.append("```\n");
        }
        sb.append("\n请结合上述断点现场、局部变量与调用栈分析当前执行状态并给出排查或修复建议。");
        return sb.toString();
    }
}
