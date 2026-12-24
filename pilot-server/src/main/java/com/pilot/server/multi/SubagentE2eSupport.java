package com.pilot.server.multi;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.CommandTaskStatus;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.verify.E2eAcceptanceSpec;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.workspace.PathValidator;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 子代理 E2E 运行时桥接：由父运行装配层注入受管服务引擎与 {@link E2eSpecRunner} 工厂，
 * 避免 {@code multi} 包反向依赖 {@code agent} 包，同时为单测提供同安全边界的受限兜底执行器。
 */
@Slf4j
public record SubagentE2eSupport(ServiceHarness serviceHarness, RunnerFactory runnerFactory) {

    public static final SubagentE2eSupport NONE = new SubagentE2eSupport(null, null); // 空桥接实例（走受限兜底执行器）

    private static final long FALLBACK_POLL_MS = 25L; // 兜底命令状态轮询间隔（毫秒）
    private static final int FALLBACK_LOG_TAIL_CHARS = 64 * 1024; // 兜底命令回传日志尾部最大字符数

    /** 为单个子代理运行构造绑定独立工作目录、会话与运行作用域的 {@link E2eSpecRunner}。 */
    @FunctionalInterface
    public interface RunnerFactory {
        E2eSpecRunner create(String serviceSessionId, String subagentRunId, PathValidator paths,
            BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode);
    }

    /** 构造子代理 E2E 执行器时的参数封装。 */
    record RunnerRequest(String serviceSessionId, String subagentRunId, PathValidator paths,
        BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
    }

    static E2eSpecRunner createRunner(SubagentE2eSupport support, CommandTaskManager commandTasks,
        RunnerRequest request) {
        if (support != null && support.runnerFactory() != null) {
            return support.runnerFactory().create(request.serviceSessionId(), request.subagentRunId(), request.paths(),
                request.sandboxEnabled(), request.sandboxMode());
        }
        FallbackCommandEnv env = new FallbackCommandEnv(commandTasks, request.serviceSessionId(), request.paths(),
            request.sandboxEnabled(), request.sandboxMode());
        E2eSpecRunner.CommandExecutor cmdExec =
            (workingDir, argv, timeout) -> runRestrictedCommand(env, workingDir, argv, timeout);
        E2eSpecRunner.BrowserAssertionExecutor browserExec =
            (check, timeout) -> E2eSpecRunner.BrowserAssertionResult.unavailable("浏览器运行时未启用");
        return new E2eSpecRunner(cmdExec, browserExec);
    }

    /**
     * 强制回收指定子代理运行拉起的全部受管本地服务。
     *
     * <p>取消或中断路径进入 {@code finally} 时暂存并清除中断位，避免等待进程退出时立刻被中断，结束后再恢复。
     */
    static int stopManagedServices(ServiceHarness harness, String sessionId, String subagentRunId) {
        if (harness == null || sessionId == null || sessionId.isBlank() || subagentRunId == null
            || subagentRunId.isBlank()) {
            return 0;
        }
        boolean wasInterrupted = Thread.interrupted();
        try {
            int stopped = harness.stopByRun(sessionId, subagentRunId);
            if (stopped > 0) {
                log.info("子代理运行 {} 结束，已自动回收 {} 个受管本地服务", subagentRunId, stopped);
            }
            return stopped;
        } catch (RuntimeException e) {
            log.warn("回收子代理运行 {} 受管本地服务失败：{}", subagentRunId, e.getMessage());
            return 0;
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static E2eSpecRunner.CommandExecutionResult runRestrictedCommand(FallbackCommandEnv env, Path workingDir,
        List<String> argv, Duration timeout) {
        RunCommandTool.DirectArgvLaunch launch = RunCommandTool.prepareDirectArgv(env.getPaths(), workingDir, argv,
            env.getSandboxEnabled(), env.getSandboxMode());
        if (launch.error() != null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, launch.error());
        }
        if (env.getTaskManager() == null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, "命令任务管理器不可用");
        }
        long timeoutMs =
            Math.max(100L, timeout == null ? E2eAcceptanceSpec.DEFAULT_STEP_TIMEOUT_MS : timeout.toMillis());
        CommandTaskManager.Task started;
        try {
            started = env.getTaskManager().start(env.getSessionId(), launch.displayCommand(), launch.builder(), false,
                timeoutMs, null, false, null);
        } catch (RuntimeException e) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false,
                "启动受限命令失败: " + SecretScrubber.scrub(String.valueOf(e.getMessage())));
        }
        return waitForCompletion(env.getTaskManager(), env.getSessionId(), started, timeoutMs);
    }

    private static E2eSpecRunner.CommandExecutionResult waitForCompletion(CommandTaskManager taskManager,
        String sessionId, CommandTaskManager.Task started, long timeoutMs) {
        String taskId = started.taskId();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        CommandTaskManager.Task current = started;
        while (isRunning(current)) {
            if (Thread.currentThread().isInterrupted()) {
                stopTaskQuietly(taskManager, sessionId, taskId);
                return new E2eSpecRunner.CommandExecutionResult(-1, tailLogs(taskManager, sessionId, taskId), "", false,
                    "命令执行被中断");
            }
            if (System.nanoTime() >= deadlineNanos) {
                stopTaskQuietly(taskManager, sessionId, taskId);
                return new E2eSpecRunner.CommandExecutionResult(-1, tailLogs(taskManager, sessionId, taskId), "", true,
                    "");
            }
            if (!sleepPoll()) {
                stopTaskQuietly(taskManager, sessionId, taskId);
                return new E2eSpecRunner.CommandExecutionResult(-1, tailLogs(taskManager, sessionId, taskId), "", false,
                    "命令执行被中断");
            }
            CommandTaskManager.Task refreshed = taskManager.get(sessionId, taskId);
            if (refreshed == null) {
                break;
            }
            current = refreshed;
        }
        String output = tailLogs(taskManager, sessionId, taskId);
        if (current != null && CommandTaskStatus.TIMED_OUT.is(current.status())) {
            return new E2eSpecRunner.CommandExecutionResult(-1, output, "", true, "");
        }
        int exitCode = current != null && current.exitCode() != null ? current.exitCode() : -1;
        String error = current != null && CommandTaskStatus.CANCELLED.is(current.status())
            ? (current.reason().isBlank() ? "命令已取消" : current.reason()) : "";
        return new E2eSpecRunner.CommandExecutionResult(exitCode, output, "", false, error);
    }

    private static boolean isRunning(CommandTaskManager.Task task) {
        return task != null
            && (CommandTaskStatus.RUNNING.is(task.status()) || CommandTaskStatus.STOPPING.is(task.status()));
    }

    private static boolean sleepPoll() {
        try {
            Thread.sleep(FALLBACK_POLL_MS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void stopTaskQuietly(CommandTaskManager taskManager, String sessionId, String taskId) {
        try {
            taskManager.stop(sessionId, taskId);
        } catch (RuntimeException e) {
            log.debug("停止子代理 E2E 命令任务 {} 失败: {}", taskId, e.getMessage());
        }
    }

    private static String tailLogs(CommandTaskManager taskManager, String sessionId, String taskId) {
        CommandTaskManager.LogChunk chunk = taskManager.tail(sessionId, taskId, FALLBACK_LOG_TAIL_CHARS, null);
        return chunk == null || chunk.text() == null ? "" : chunk.text();
    }

    @Getter
    private static class FallbackCommandEnv {
        private final CommandTaskManager taskManager; // 受限命令任务管理器
        private final String sessionId; // 归属服务会话主键
        private final PathValidator paths; // 子代理工作区路径校验器
        private final BooleanSupplier sandboxEnabled; // 沙箱开启判定
        private final Supplier<SandboxMode> sandboxMode; // 当前沙箱模式供给器

        FallbackCommandEnv(CommandTaskManager taskManager, String sessionId, PathValidator paths,
            BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
            this.taskManager = taskManager;
            this.sessionId = sessionId;
            this.paths = paths;
            this.sandboxEnabled = sandboxEnabled;
            this.sandboxMode = sandboxMode;
        }
    }
}
