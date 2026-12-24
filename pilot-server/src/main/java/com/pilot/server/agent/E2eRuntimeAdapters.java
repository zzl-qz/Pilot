package com.pilot.server.agent;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserEvidenceRecorder;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.CommandTaskStatus;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.verify.E2eAcceptanceSpec;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.workspace.PathValidator;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * {@code run_e2e_spec} 的生产运行适配器入口：提供受限命令执行器，并将真实浏览器断言委托给 {@link E2eRuntimeBrowserAdapter}。
 */
@Slf4j
final class E2eRuntimeAdapters {

    private static final long POLL_INTERVAL_MS = 25L; // 轮询后台命令状态的间隔毫秒数
    private static final int LOG_CHUNK_LIMIT = 32_000; // 单次拉取日志分块字符上限
    private static final int MAX_CAPTURED_OUTPUT_CHARS = 256 * 1024; // 汇总捕获输出的最大字符数

    private E2eRuntimeAdapters() {
    }

    @Getter
    private static class CommandContext {

        private final CommandTaskManager taskManager; // 后台命令任务管理器
        private final String sessionId; // 会话标识
        private final PathValidator paths; // 工作区路径边界校验器
        private final BooleanSupplier sandboxEnabled; // 是否启用 OS 沙箱
        private final Supplier<SandboxMode> sandboxMode; // 当前沙箱隔离模式

        CommandContext(CommandTaskManager taskManager, String sessionId, PathValidator paths,
            BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
            this.taskManager = taskManager;
            this.sessionId = sessionId;
            this.paths = paths;
            this.sandboxEnabled = sandboxEnabled;
            this.sandboxMode = sandboxMode;
        }
    }

    static E2eSpecRunner.CommandExecutor commandExecutor(CommandTaskManager taskManager, String sessionId,
        PathValidator paths, BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
        CommandContext ctx = new CommandContext(taskManager, sessionId, paths, sandboxEnabled, sandboxMode);
        return (workingDir, argv, timeout) -> executeCommand(ctx, workingDir, argv, timeout);
    }

    static E2eSpecRunner.BrowserAssertionExecutor browserAssertionExecutor(BrowserBackend backend, String sessionId,
        String runId, PathValidator paths, BrowserEvidenceRecorder evidenceRecorder,
        Consumer<BrowserTool.BrowserRuntimeHealth> healthListener) {
        return E2eRuntimeBrowserAdapter.browserAssertionExecutor(backend, sessionId, runId, paths, evidenceRecorder,
            healthListener);
    }

    private static E2eSpecRunner.CommandExecutionResult executeCommand(CommandContext ctx, Path workingDir,
        List<String> argv, Duration timeout) {
        RunCommandTool.DirectArgvLaunch launch = RunCommandTool.prepareDirectArgv(ctx.getPaths(), workingDir, argv,
            ctx.getSandboxEnabled(), ctx.getSandboxMode());
        if (launch.error() != null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, launch.error());
        }
        if (ctx.getTaskManager() == null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, "命令任务管理器不可用");
        }
        long timeoutMs =
            Math.max(100L, timeout == null ? E2eAcceptanceSpec.DEFAULT_STEP_TIMEOUT_MS : timeout.toMillis());
        CommandTaskManager.Task started;
        try {
            started = ctx.getTaskManager().start(ctx.getSessionId(), launch.displayCommand(), launch.builder(), false,
                timeoutMs, null, false, null);
        } catch (RuntimeException e) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false,
                "启动受限命令失败: " + SecretScrubber.scrub(String.valueOf(e.getMessage())));
        }
        return awaitCommand(ctx.getTaskManager(), ctx.getSessionId(), started, timeoutMs);
    }

    private static E2eSpecRunner.CommandExecutionResult awaitCommand(CommandTaskManager taskManager, String sessionId,
        CommandTaskManager.Task started, long timeoutMs) {
        String taskId = started.taskId();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        CommandTaskManager.Task current = started;
        while (isActive(current)) {
            if (Thread.currentThread().isInterrupted()) return interruptedResult(taskManager, sessionId, taskId);
            if (System.nanoTime() >= deadlineNanos) {
                stopQuietly(taskManager, sessionId, taskId);
                return new E2eSpecRunner.CommandExecutionResult(-1, readAllLogs(taskManager, sessionId, taskId), "",
                    true, "");
            }
            if (!sleepPollInterval()) return interruptedResult(taskManager, sessionId, taskId);
            CommandTaskManager.Task next = taskManager.get(sessionId, taskId);
            if (next == null) break;
            current = next;
        }
        String output = readAllLogs(taskManager, sessionId, taskId);
        if (current != null && CommandTaskStatus.TIMED_OUT.is(current.status())) {
            return new E2eSpecRunner.CommandExecutionResult(-1, output, "", true, "");
        }
        int exitCode = current != null && current.exitCode() != null ? current.exitCode() : -1;
        String error = current != null && CommandTaskStatus.CANCELLED.is(current.status())
            ? (current.reason().isBlank() ? "命令已取消" : current.reason()) : "";
        return new E2eSpecRunner.CommandExecutionResult(exitCode, output, "", false, error);
    }

    private static boolean sleepPollInterval() {
        try {
            Thread.sleep(POLL_INTERVAL_MS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static E2eSpecRunner.CommandExecutionResult interruptedResult(CommandTaskManager taskManager,
        String sessionId, String taskId) {
        stopQuietly(taskManager, sessionId, taskId);
        Thread.currentThread().interrupt();
        return new E2eSpecRunner.CommandExecutionResult(-1, readAllLogs(taskManager, sessionId, taskId), "", false,
            "命令执行被中断");
    }

    private static boolean isActive(CommandTaskManager.Task task) {
        return task != null
            && (CommandTaskStatus.RUNNING.is(task.status()) || CommandTaskStatus.STOPPING.is(task.status()));
    }

    private static void stopQuietly(CommandTaskManager taskManager, String sessionId, String taskId) {
        try {
            taskManager.stop(sessionId, taskId);
        } catch (RuntimeException e) {
            log.debug("停止超时 E2E 命令任务 {} 失败: {}", taskId, e.getMessage());
        }
    }

    private static String readAllLogs(CommandTaskManager taskManager, String sessionId, String taskId) {
        StringBuilder out = new StringBuilder();
        long offset = 0L;
        while (out.length() < MAX_CAPTURED_OUTPUT_CHARS) {
            CommandTaskManager.LogChunk chunk = taskManager.logs(sessionId, taskId, offset, LOG_CHUNK_LIMIT);
            if (chunk == null) {
                break;
            }
            if (chunk.text() != null && !chunk.text().isEmpty()) {
                out.append(chunk.text());
            }
            if (chunk.eof() || chunk.nextOffset() <= offset) {
                break;
            }
            offset = chunk.nextOffset();
        }
        return out.toString();
    }
}
