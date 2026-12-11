package com.pilot.server.ide.debug;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 调试引擎统一领域模型、控制请求与 AI 现场快照契约。 */
public final class DebugModels {
    private DebugModels() {
    }

    /** 支持的目标调试运行时。 */
    public enum DebugRuntime {
        JAVA("java"), NODE("node");

        private final String wire;

        DebugRuntime(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static DebugRuntime parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("必须指定调试运行时 runtime（java 或 node）");
            }
            return switch (raw.strip().toLowerCase(Locale.ROOT)) {
                case "java", "jvm", "jdwp", "jdi", "java_jdi", "java-jdi" -> JAVA;
                case "node", "nodejs", "js", "javascript", "ts", "typescript", "node_inspector", "node-inspector",
                    "cdp", "v8" -> NODE;
                default -> throw new IllegalArgumentException("不支持的调试运行时: " + raw);
            };
        }
    }

    /** 调试启动模式：启动子进程或附着已有进程。 */
    public enum DebugMode {
        LAUNCH("launch"), ATTACH("attach");

        private final String wire;

        DebugMode(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** 调试会话生命周期状态。 */
    public enum DebugSessionState {
        STARTING("starting"), RUNNING("running"), PAUSED("paused"), TERMINATED("terminated"), FAILED("failed");

        private final String wire;

        DebugSessionState(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** 断点定义；支持普通行断点、条件断点与日志断点（Tracepoint）。 */
    public record BreakpointSpec(int line, String condition, String logMessage, Boolean enabled) {
        public BreakpointSpec(int line) {
            this(line, null, null, Boolean.TRUE);
        }

        public BreakpointSpec(int line, String condition, String logMessage) {
            this(line, condition, logMessage, Boolean.TRUE);
        }

        public boolean isEnabled() {
            return enabled == null || enabled;
        }

        public boolean hasCondition() {
            return condition != null && !condition.isBlank();
        }

        public boolean hasLogMessage() {
            return logMessage != null && !logMessage.isBlank();
        }
    }

    /** 断点绑定结果。 */
    public record BreakpointResult(String id, String path, int line, boolean verified, String message) {
    }

    /** Launch 模式启动请求。 */
    public record LaunchRequest(String runtime, String mainClass, String classpath, String script, String workdir,
        List<String> args, List<String> vmArgs, Map<String, String> env, Boolean stopOnEntry,
        Map<String, List<BreakpointSpec>> initialBreakpoints, Integer timeoutMs) {
        public boolean shouldStopOnEntry() {
            return Boolean.TRUE.equals(stopOnEntry);
        }

        public int effectiveTimeoutMs() {
            return timeoutMs == null || timeoutMs <= 0 ? 10_000 : Math.min(timeoutMs, 60_000);
        }
    }

    /** Attach 模式附着请求。 */
    public record AttachRequest(String runtime, String host, Integer port, Integer timeoutMs,
        Map<String, List<BreakpointSpec>> initialBreakpoints) {
        public String effectiveHost() {
            return host == null || host.isBlank() ? "127.0.0.1" : host.strip();
        }

        public int effectiveTimeoutMs() {
            return timeoutMs == null || timeoutMs <= 0 ? 10_000 : Math.min(timeoutMs, 60_000);
        }
    }

    /** 按文件批量同步断点请求。 */
    public record BreakpointsRequest(String path, List<BreakpointSpec> breakpoints) {
    }

    /** 表达式求值请求。 */
    public record EvaluateRequest(String frameId, String expression) {
    }

    /** 线程快照。 */
    public record DebugThread(String id, String name, String status, boolean suspended, boolean current) {
    }

    /** 栈帧快照。 */
    public record StackFrameInfo(String frameId, String name, String className, String sourcePath, int line,
        boolean inProject) {
    }

    /** 变量节点快照；非空 {@code variablesReference} 可二次懒展开。 */
    public record VariableInfo(String name, String value, String type, String variablesReference, boolean expandable) {
    }

    /** 表达式求值结果。 */
    public record EvaluateResult(boolean ok, String value, String type, String variablesReference, boolean expandable,
        String error) {
        public static EvaluateResult success(String value, String type, String variablesReference, boolean expandable) {
            return new EvaluateResult(true, value, type, variablesReference, expandable, null);
        }

        public static EvaluateResult failure(String error) {
            return new EvaluateResult(false, null, null, null, false, error == null ? "求值失败" : error);
        }
    }

    /** 调试控制台输出条目。 */
    public record ConsoleEntry(long seq, long timestamp, String stream, String text) {
    }

    /** 实时调试事件（供 SSE 推送）。 */
    public record DebugEvent(long seq, String type, long timestamp, String debugId, String reason, String threadId,
        StackFrameInfo location, Map<String, Object> payload) {
    }

    /** 暂停位置附近的源码行。 */
    public record SourceContextLine(int line, String text, boolean current) {
    }

    /** 一键发给 Pilot Agent 的断点现场快照。 */
    public record AiDebugSnapshot(String debugId, String runtime, String state, String reason, String threadId,
        StackFrameInfo location, List<SourceContextLine> sourceContext, List<StackFrameInfo> callStack,
        List<VariableInfo> locals, List<ConsoleEntry> recentOutput, String prompt) {
    }

    /** 调试会话摘要。 */
    public record DebugSessionSummary(String debugId, String sessionId, String runtime, String mode, String state,
        String label, String target, String currentThreadId, StackFrameInfo currentLocation, long startedAt,
        Long endedAt, String error) {
    }

    /** 调试会话完整状态。 */
    public record DebugSessionDetail(DebugSessionSummary summary, List<DebugThread> threads,
        List<StackFrameInfo> frames, Map<String, List<BreakpointResult>> breakpoints, List<ConsoleEntry> recentOutput) {
    }
}
