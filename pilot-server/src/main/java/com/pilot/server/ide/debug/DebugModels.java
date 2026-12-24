package com.pilot.server.ide.debug;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pilot.kit.util.Checks;

/**
 * 调试引擎统一领域模型、HTTP 控制请求与 AI 现场快照契约。
 */
public final class DebugModels {

    private DebugModels() {
    }

    /** 支持的目标调试运行时 */
    public enum DebugRuntime {
        JAVA("java"), NODE("node"), DAP("dap");

        private final String wire; // 协议传输名称

        DebugRuntime(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        /** 用户可以填语言名，也可以填调试器名，最终只在三种连接方式里选。 */
        public static DebugRuntime parse(String raw) {
            String normalized = Checks.isNotBlank(raw, "必须指定调试运行时 runtime（java、node 或 dap）").toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "java", "jvm", "jdwp", "jdi", "java_jdi", "java-jdi" -> JAVA;
                case "node", "nodejs", "js", "javascript", "ts", "typescript", "node_inspector", "node-inspector",
                    "cdp", "v8" -> NODE;
                case "dap", "stdio", "stdio_dap", "stdio-dap", "python", "debugpy", "go", "dlv", "delve", "rust",
                    "lldb", "lldb-dap", "cpp", "c++" -> DAP;
                default -> throw new IllegalArgumentException("不支持的调试运行时: " + raw);
            };
        }
    }

    /** 调试启动模式：启动子进程或附着已有进程 */
    public enum DebugMode {
        LAUNCH("launch"), ATTACH("attach");

        private final String wire; // 协议传输名称

        DebugMode(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** 调试会话生命周期状态 */
    public enum DebugSessionState {
        STARTING("starting"), RUNNING("running"), PAUSED("paused"), TERMINATED("terminated"), FAILED("failed");

        private final String wire; // 协议传输名称

        DebugSessionState(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** 断点定义；支持普通行断点、条件断点与日志断点（Tracepoint），可选携带相对文件路径 */
    public record BreakpointSpec(int line, String condition, String logMessage, Boolean enabled, String path) {

        public BreakpointSpec(int line) {
            this(line, null, null, Boolean.TRUE, null);
        }

        public BreakpointSpec(int line, String condition, String logMessage) {
            this(line, condition, logMessage, Boolean.TRUE, null);
        }

        public BreakpointSpec(int line, String condition, String logMessage, Boolean enabled) {
            this(line, condition, logMessage, enabled, null);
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

        public boolean hasPath() {
            return path != null && !path.isBlank();
        }
    }

    /** 异常断点开关状态（已捕获异常 / 未捕获异常） */
    public record ExceptionBreakpointState(boolean caught, boolean uncaught) {
        public static final ExceptionBreakpointState NONE = new ExceptionBreakpointState(false, false);
    }

    /** 断点绑定结果 */
    public record BreakpointResult(String id, String path, int line, boolean verified, String message) {
    }

    /** 服务端原子 Launch + Attach 启动请求（支持 JDWP/Node 命令行与外部 Stdio DAP 进程） */
    public record LaunchDebugRequest(String runtime, String command, String workspace, List<String> dapCommand,
        Integer port, List<BreakpointSpec> initialBreakpoints, Boolean breakOnCaught, Boolean breakOnUncaught) {

        public boolean shouldBreakOnCaught() {
            return Boolean.TRUE.equals(breakOnCaught);
        }

        public boolean shouldBreakOnUncaught() {
            return Boolean.TRUE.equals(breakOnUncaught);
        }
    }

    /** Launch 模式启动请求 */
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

    /** Attach 模式附着请求 */
    public record AttachRequest(String runtime, String host, Integer port, Integer timeoutMs,
        Map<String, List<BreakpointSpec>> initialBreakpoints) {

        public String effectiveHost() {
            return host == null || host.isBlank() ? "127.0.0.1" : host.strip();
        }

        public int effectiveTimeoutMs() {
            return timeoutMs == null || timeoutMs <= 0 ? 10_000 : Math.min(timeoutMs, 60_000);
        }
    }

    /** 按文件批量同步断点请求 */
    public record BreakpointsRequest(String path, List<BreakpointSpec> breakpoints) {
    }

    /** 表达式求值请求 */
    public record EvaluateRequest(String frameId, String expression) {
    }

    /** 运行暂停态修改变量值请求 */
    public record SetVariableRequest(String frameId, String scope, String name, String value) {
    }

    /** 运行暂停态修改变量值响应结果 */
    public record SetVariableResult(boolean ok, String name, String value, String type, String error) {

        public static SetVariableResult success(String name, String value, String type) {
            return new SetVariableResult(true, name, value, type, null);
        }

        public static SetVariableResult failure(String name, String error) {
            return new SetVariableResult(false, name, null, null, error == null ? "修改变量失败" : error);
        }
    }

    /** 线程快照 */
    public record DebugThread(String id, String name, String status, boolean suspended, boolean current) {
    }

    /** 栈帧快照 */
    public record StackFrameInfo(String frameId, String name, String className, String sourcePath, int line,
        boolean inProject) {
    }

    /** 变量节点快照；非空 variablesReference 可二次懒展开 */
    public record VariableInfo(String name, String value, String type, String variablesReference, boolean expandable) {
    }

    /** 表达式求值结果 */
    public record EvaluateResult(boolean ok, String value, String type, String variablesReference, boolean expandable,
        String error) {

        public static EvaluateResult success(String value, String type, String variablesReference, boolean expandable) {
            return new EvaluateResult(true, value, type, variablesReference, expandable, null);
        }

        public static EvaluateResult failure(String error) {
            return new EvaluateResult(false, null, null, null, false, error == null ? "求值失败" : error);
        }
    }

    /** 调试控制台输出条目 */
    public record ConsoleEntry(long seq, long timestamp, String stream, String text) {
    }

    /** 实时调试事件（供 SSE 推送） */
    public record DebugEvent(long seq, String type, long timestamp, String debugId, String reason, String threadId,
        StackFrameInfo location, Map<String, Object> payload) {
    }

    /** 暂停位置附近的源码行 */
    public record SourceContextLine(int line, String text, boolean current) {
    }

    /** 一键发给 Pilot Agent 的断点现场快照 */
    public record AiDebugSnapshot(String debugId, String runtime, String state, String reason, String threadId,
        StackFrameInfo location, List<SourceContextLine> sourceContext, List<StackFrameInfo> callStack,
        List<VariableInfo> locals, List<ConsoleEntry> recentOutput, String prompt) {
    }

    /** 调试会话摘要 */
    public record DebugSessionSummary(String debugId, String sessionId, String runtime, String mode, String state,
        String label, String target, String currentThreadId, StackFrameInfo currentLocation, long startedAt,
        Long endedAt, String error, ExceptionBreakpointState exceptionBreakpoints) {
    }

    /** 调试会话完整状态 */
    public record DebugSessionDetail(DebugSessionSummary summary, List<DebugThread> threads,
        List<StackFrameInfo> frames, Map<String, List<BreakpointResult>> breakpoints, List<ConsoleEntry> recentOutput,
        ExceptionBreakpointState exceptionBreakpoints) {

        public DebugSessionDetail(DebugSessionSummary summary, List<DebugThread> threads, List<StackFrameInfo> frames,
            Map<String, List<BreakpointResult>> breakpoints, List<ConsoleEntry> recentOutput) {
            this(summary, threads, frames, breakpoints, recentOutput, ExceptionBreakpointState.NONE);
        }
    }
}
