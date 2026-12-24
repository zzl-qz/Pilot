package com.pilot.server.ide.debug;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.debug.DebugModels.AiDebugSnapshot;
import com.pilot.server.ide.debug.DebugModels.ConsoleEntry;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.SourceContextLine;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

import lombok.extern.slf4j.Slf4j;

/**
 * 断点现场 AI 快照构造器：采集暂停行前后 30 行源码、调用栈、局部变量、近期输出与结构化提示词。
 */
@Slf4j
final class DebugSnapshotBuilder {

    private static final int SNAPSHOT_CONTEXT_RADIUS = 30; // 暂停行前后源码读取半径
    private static final int SNAPSHOT_OUTPUT_LINES = 40; // 附带控制台近期输出行数
    private static final int MAX_STACK_FRAMES = 15; // 提示词中展示的最大栈帧数

    private DebugSnapshotBuilder() {
    }

    /** 只在暂停时收集现场，确保源码位置、局部变量和调用栈对应同一次停顿。 */
    static AiDebugSnapshot build(Path workspaceRoot, DebugAdapter adapter, String frameId) {
        Checks.isNotNull(adapter, "adapter 不能为空");
        Checks.isTrue(adapter.state() == DebugSessionState.PAUSED,
            () -> new IllegalStateException("仅支持在断点或单步暂停态生成 AI 现场快照"));

        String threadId = adapter.currentThreadId();
        List<StackFrameInfo> callStack = adapter.frames(threadId);
        // 用户可能选了调用者而非栈顶，局部变量和源码都要跟着选中的帧走。
        StackFrameInfo target = pickFrame(callStack, frameId, adapter.currentLocation());
        List<VariableInfo> locals = target == null ? List.of() : adapter.variables(target.frameId(), null);
        List<ConsoleEntry> recentOutput = adapter.recentOutput(SNAPSHOT_OUTPUT_LINES);
        List<SourceContextLine> sourceContext = readSourceContext(workspaceRoot, target);
        String reason = adapter.lastPauseReason() == null ? "paused" : adapter.lastPauseReason();

        // 用刚才取到的这份数据写提示词，不再向调试器查第二遍。
        AiDebugSnapshot draft = new AiDebugSnapshot(adapter.debugId(), adapter.runtime().wire(), adapter.state().wire(),
            reason, threadId, target, sourceContext, callStack, locals, recentOutput, "");
        String prompt = buildAgentPrompt(adapter.mode().wire(), draft, adapter.lastPauseDescription());
        return new AiDebugSnapshot(draft.debugId(), draft.runtime(), draft.state(), draft.reason(), draft.threadId(),
            draft.location(), draft.sourceContext(), draft.callStack(), draft.locals(), draft.recentOutput(), prompt);
    }

    /** 优先选用户指定的帧，找不到就用栈顶，连调用栈都拿不到才用当前暂停位置。 */
    private static StackFrameInfo pickFrame(List<StackFrameInfo> frames, String frameId, StackFrameInfo fallback) {
        if (frames == null || frames.isEmpty()) {
            return fallback;
        }
        if (frameId != null && !frameId.isBlank()) {
            return frames.stream().filter(f -> frameId.equals(f.frameId())).findFirst().orElse(frames.get(0));
        }
        return frames.get(0);
    }

    /** 只读取项目源码，停在第三方依赖里时仍可用调用栈和变量排查。 */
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
            // 断点靠近文件首尾时只取实际存在的行，保留文件里的原始行号。
            int start = Math.max(1, location.line() - SNAPSHOT_CONTEXT_RADIUS);
            int end = Math.min(lines.size(), location.line() + SNAPSHOT_CONTEXT_RADIUS);
            List<SourceContextLine> out = new ArrayList<>(Math.max(0, end - start + 1));
            for (int lineNo = start; lineNo <= end; lineNo++) {
                out.add(new SourceContextLine(lineNo, lines.get(lineNo - 1), lineNo == location.line()));
            }
            return List.copyOf(out);
        } catch (IOException | RuntimeException e) {
            log.debug("读取断点源码上下文失败 {}: {}", location.sourcePath(), e.getMessage());
            return List.of();
        }
    }

    /** 把暂停原因和当时能看到的现场一起交给模型，避免它只凭报错猜测。 */
    private static String buildAgentPrompt(String mode, AiDebugSnapshot snap, String pauseDesc) {
        StringBuilder sb = new StringBuilder();
        sb.append("### Debug Breakpoint Snapshot\n");
        sb.append("- Runtime: ").append(snap.runtime()).append(" (").append(mode).append(")\n");
        sb.append("- Pause Reason: ").append(snap.reason());
        if (pauseDesc != null && !pauseDesc.isBlank()) {
            sb.append(" — ").append(pauseDesc);
        }
        sb.append(" | Thread: ").append(snap.threadId() == null ? "unknown" : snap.threadId()).append('\n');

        // 暂停时可能还拿不到源码位置，其他部分照常提供。
        StackFrameInfo location = snap.location();
        if (location != null) {
            sb.append("- Location: `").append(location.sourcePath()).append(':').append(location.line())
                .append("` in `").append(location.name()).append("`\n");
        }
        appendSourceContext(sb, snap.sourceContext());
        appendLocalVariables(sb, snap.locals());
        appendCallStack(sb, snap.callStack());
        appendRecentOutput(sb, snap.recentOutput());
        sb.append("\n请结合上述断点现场、局部变量与调用栈分析当前执行状态并给出排查或修复建议。");
        return sb.toString();
    }

    /** 当前行单独加箭头，旁边几行只标行号，便于对照分支条件。 */
    private static void appendSourceContext(StringBuilder sb, List<SourceContextLine> sourceContext) {
        if (sourceContext.isEmpty()) return;
        sb.append("\n#### Source Context\n```\n");
        for (SourceContextLine line : sourceContext) {
            sb.append(line.current() ? ">>> " : "    ").append(String.format("%4d | %s%n", line.line(), line.text()));
        }
        sb.append("```\n");
    }

    private static void appendLocalVariables(StringBuilder sb, List<VariableInfo> locals) {
        if (locals.isEmpty()) return;
        sb.append("\n#### Local Variables\n");
        for (VariableInfo var : locals) {
            sb.append("- `").append(var.name()).append("` (").append(var.type()).append(") = ").append(var.value())
                .append('\n');
        }
    }

    /** 深层调用只列靠近当前暂停点的部分，给变量和控制台输出留下空间。 */
    private static void appendCallStack(StringBuilder sb, List<StackFrameInfo> callStack) {
        if (callStack.isEmpty()) return;
        sb.append("\n#### Call Stack\n");
        for (int i = 0; i < Math.min(callStack.size(), MAX_STACK_FRAMES); i++) {
            StackFrameInfo f = callStack.get(i);
            sb.append(i).append(". `").append(f.name()).append("` at `").append(f.sourcePath()).append(':')
                .append(f.line()).append("`\n");
        }
    }

    private static void appendRecentOutput(StringBuilder sb, List<ConsoleEntry> recentOutput) {
        if (recentOutput.isEmpty()) return;
        sb.append("\n#### Recent Console Output\n```\n");
        for (ConsoleEntry entry : recentOutput) {
            sb.append('[').append(entry.stream()).append("] ").append(entry.text()).append('\n');
        }
        sb.append("```\n");
    }
}
