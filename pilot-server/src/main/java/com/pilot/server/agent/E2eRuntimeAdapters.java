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
 * {@code run_e2e_spec} 跑命令时沿用会话的目录和沙箱限制。需要操作页面时交给 {@link E2eRuntimeBrowserAdapter}。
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

    /** 让验收命令和普通命令共用目录限制、沙箱和任务记录。 */
    private static E2eSpecRunner.CommandExecutionResult executeCommand(CommandContext ctx, Path workingDir,
        List<String> argv, Duration timeout) {
        // 直接按参数列表启动，不把测试配置里的参数拼成一条脚本。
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
            // 启动失败的原因会写进报告，先把可能含密钥的部分遮掉。
            started = ctx.getTaskManager().start(ctx.getSessionId(), launch.displayCommand(), launch.builder(), false,
                timeoutMs, null, false, null);
        } catch (RuntimeException e) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false,
                "启动受限命令失败: " + SecretScrubber.scrub(String.valueOf(e.getMessage())));
        }
        return awaitCommand(ctx.getTaskManager(), ctx.getSessionId(), started, timeoutMs);
    }

    /** 等命令结束并带回日志，区分用户中断、等待超时和命令本身失败。 */
    private static E2eSpecRunner.CommandExecutionResult awaitCommand(CommandTaskManager taskManager, String sessionId,
        CommandTaskManager.Task started, long timeoutMs) {
        String taskId = started.taskId();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        CommandTaskManager.Task current = started;
        while (isActive(current)) {
            if (Thread.currentThread().isInterrupted()) return interruptedResult(taskManager, sessionId, taskId);
            // 这边先等超时时要主动停掉任务，别让命令继续在后台跑。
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
        // 也可能是任务管理器先判了超时，这时照样保留输出。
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

    /** 先停子进程，再把线程的中断标志留给上层。 */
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

    /** 分段读命令输出，位置按日志服务返回的下一段起点算。 */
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
            // 即使没标记结束，位置不再前进也得停，否则会反复读同一段。
            if (chunk.eof() || chunk.nextOffset() <= offset) {
                break;
            }
            offset = chunk.nextOffset();
        }
        return out.toString();
    }
}
