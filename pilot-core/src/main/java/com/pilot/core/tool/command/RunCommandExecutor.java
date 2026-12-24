package com.pilot.core.tool.command;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.tool.command.RunCommandTool.CommandLaunch;
import com.pilot.core.tool.command.RunCommandTool.Prepared;
import com.pilot.core.workspace.PathValidator;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 命令同步与托管执行器：
 * 负责子进程拉起、stdin 写入、受限输出排空、超时进程树清理、前台静默/超时自动转后台与连续缺命令计数纠偏
 */
@Slf4j
class RunCommandExecutor {

    @Getter
    static class ManagedRun {

        private final String text; // 渲染给模型的执行结果文本
        private final boolean terminal; // 本轮是否已达到终态（转后台运行时为 false）

        ManagedRun(String text, boolean terminal) {
            this.text = text;
            this.terminal = terminal;
        }
    }

    @Getter
    private static class CapturedOutput {

        private final byte[] bytes; // 捕获到的原始输出字节
        private final boolean truncated; // 是否触及同步输出字节上限

        private CapturedOutput(byte[] bytes, boolean truncated) {
            this.bytes = bytes;
            this.truncated = truncated;
        }
    }

    private final PathValidator paths; // 工作区路径校验器
    private final CommandTaskManager commandTasks; // 托管任务管理器（同步模式可为 null）
    private final String sessionId; // 托管任务所属会话 ID
    private final RunCommandPlanner planner; // 共享沙箱配置与运行模式解析器
    private int missingCommandFailures; // 连续缺失常见文件命令导致启动失败的次数

    RunCommandExecutor(PathValidator paths, CommandTaskManager commandTasks, String sessionId, RunCommandPlanner planner) {
        this.paths = paths;
        this.commandTasks = commandTasks;
        this.sessionId = sessionId;
        this.planner = planner;
    }

    /**
     * 无 CommandTaskManager 时的同步执行路径，强制执行超时、进程树清理与有界输出排空
     */
    String runSync(Prepared prepared) {
        List<String> command = prepared.command();
        List<String> displayTokens = prepared.displayTokens();
        Path workdir = prepared.workdir();
        long timeoutMs = prepared.timeoutMs();
        boolean unsandboxed = prepared.unsandboxed();
        String stdinText = prepared.stdinText();
        long startedAt = System.nanoTime();

        CommandLaunch launch = RunCommandLauncher.launch(paths, planner.resolveConfiguredSandboxMode(),
            planner.isManagedServiceMode(), command, workdir, prepared.env(), unsandboxed, prepared.discardStderr(),
            prepared.toolHintTokens(), prepared.pendingPowerShellScript());
        if (launch.builder() == null) {
            return "ERROR: " + launch.label();
        }

        try {
            Process process;
            try {
                process = launch.builder().start();
            } catch (IOException e) {
                return launchFailure(command, displayTokens, String.valueOf(e.getMessage()));
            }
            writeOrCloseStdin(process, stdinText);

            CompletableFuture<CapturedOutput> output =
                CompletableFuture.supplyAsync(() -> readLimited(process), task -> Thread.ofVirtual().start(task));
            boolean finished;
            try {
                finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ProcessSupport.terminate(process);
                closeQuietly(process.getInputStream());
                return "ERROR: 命令执行被中断";
            }
            terminateTimedOutSyncProcess(process, finished);

            CapturedOutput captured = await(output, process);
            String text = RunCommandOutputFormatter.decode(captured.getBytes());
            if (captured.isTruncated()) {
                text += "\n… 输出已截断（同步执行上限 " + RunCommandOutputFormatter.MAX_SYNC_OUTPUT_BYTES + " 字节）…";
            }
            long latencyMs = Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
            String rendered = RunCommandOutputFormatter.renderSyncResult(String.join(" ", displayTokens), command,
                finished ? exitCode(process) : -1, latencyMs, text, unsandboxed, paths.root());
            rendered = launch.label() + "\n工作目录: " + workdir + "\n" + rendered;
            return finished ? rendered : "ERROR: 命令超时（" + (timeoutMs / 1000) + " 秒）已被终止\n" + rendered;
        } finally {
            launch.cleanup();
        }
    }

    /**
     * 托管任务执行路径：支持后台启动短等宽限、前台静默/2 分钟自动转后台与实时嵌套沙箱探测
     */
    ManagedRun runManaged(Prepared prepared, CommandChangeTracker.Handle tracking, long silenceLimitMs,
        long holdLimitMs, long backgroundTestGraceMs) {
        CommandLaunch launch = RunCommandLauncher.launch(paths, planner.resolveConfiguredSandboxMode(),
            planner.isManagedServiceMode(), prepared.command(), prepared.workdir(), prepared.env(),
            prepared.unsandboxed(), prepared.discardStderr(), prepared.toolHintTokens(),
            prepared.pendingPowerShellScript());
        if (launch.builder() == null) {
            return new ManagedRun("ERROR: " + launch.label(), true);
        }
        String displayCommand = String.join(" ", prepared.displayTokens());
        CommandTaskManager.Task task;
        try {
            task = commandTasks.start(sessionId, displayCommand, launch.builder(), prepared.background(),
                prepared.timeoutMs(), tracking.active() ? tracking : null, prepared.interactive(),
                prepared.stdinText());
        } catch (RuntimeException e) {
            launch.cleanup();
            return new ManagedRun(
                launchFailure(prepared.command(), prepared.displayTokens(), String.valueOf(e.getMessage())), true);
        }
        launch.cleanupOnExit(task.pid());

        boolean longCommand = ForegroundPace.expectsLong(displayCommand);
        boolean devServer = RunCommandOutputFormatter.isDevServerCommand(displayCommand);
        ManagedRun bgResult = prepared.background() && CommandToolSupport.running(task)
            ? tryReturnBackgroundTask(task, prepared, displayCommand, longCommand, devServer, backgroundTestGraceMs)
            : null;
        if (bgResult != null) return bgResult;
        if (prepared.background() && CommandToolSupport.running(task)) task = commandTasks.get(sessionId, task.taskId());

        ManagedRun handoff = awaitManagedForeground(task, displayCommand, longCommand, silenceLimitMs, holdLimitMs);
        if (handoff != null) {
            return handoff;
        }
        return renderCompletedManagedRun(task.taskId(), prepared, launch);
    }

    private ManagedRun tryReturnBackgroundTask(CommandTaskManager.Task task, Prepared prepared, String displayCommand,
        boolean longCommand, boolean devServer, long backgroundTestGraceMs) {
        long graceMs = !prepared.interactive() && longCommand ? backgroundTestGraceMs
            : (!prepared.interactive() && devServer ? Math.min(250L, backgroundTestGraceMs) : 0L);
        CommandTaskManager.Task current =
            graceMs > 0 ? awaitBackgroundGrace(task.taskId(), task, graceMs, devServer && !longCommand) : task;
        if (!CommandToolSupport.running(current)) {
            return null;
        }
        String renderedBg = CommandToolSupport.render(current)
            + RunCommandOutputFormatter.backgroundTailAndDevHint(commandTasks, sessionId, task.taskId(), displayCommand);
        String ptyNote = prepared.ptyNote();
        return new ManagedRun(ptyNote == null || ptyNote.isBlank() ? renderedBg : ptyNote + "\n" + renderedBg, false);
    }

    private ManagedRun awaitManagedForeground(CommandTaskManager.Task initial, String displayCommand,
        boolean longCommand, long silenceLimitMs, long holdLimitMs) {
        try {
            return pollManagedForeground(initial, displayCommand, longCommand, silenceLimitMs, holdLimitMs);
        } catch (InterruptedException e) {
            return handleManagedInterrupt(initial.taskId(), commandTasks.get(sessionId, initial.taskId()));
        }
    }

    private ManagedRun pollManagedForeground(CommandTaskManager.Task initial, String displayCommand,
        boolean longCommand, long silenceLimitMs, long holdLimitMs) throws InterruptedException {
        CommandTaskManager.Task task = initial;
        String taskId = initial.taskId();
        long heldFrom = System.nanoTime();
        long lastSandboxProbe = heldFrom;
        while (CommandToolSupport.running(task)) {
            Thread.sleep(50);
            task = commandTasks.get(sessionId, taskId);
            if (!CommandToolSupport.running(task)) break;
            long now = System.nanoTime();
            long quietMs = commandTasks.quietMillis(sessionId, taskId);
            boolean probeNow = quietMs >= 5_000L && now - lastSandboxProbe >= TimeUnit.SECONDS.toNanos(1);
            if (probeNow) lastSandboxProbe = now;
            ManagedRun sandboxHandoff = probeNow ? handoffIfLiveSandboxDenied(taskId, task) : null;
            if (sandboxHandoff != null) return sandboxHandoff;
            ForegroundPace.Release release = ForegroundPace.release(longCommand, quietMs,
                TimeUnit.NANOSECONDS.toMillis(now - heldFrom), silenceLimitMs, holdLimitMs);
            if (release != ForegroundPace.Release.NONE) return handoffToBackground(taskId, displayCommand, release);
        }
        return null;
    }

    private ManagedRun handoffIfLiveSandboxDenied(String taskId, CommandTaskManager.Task task) {
        String liveHint = CommandToolSupport.liveNestedSandboxHint(commandTasks, task, null);
        if (liveHint.isEmpty()) return null;
        commandTasks.markBackground(sessionId, taskId);
        CommandTaskManager.Task updated = commandTasks.get(sessionId, taskId);
        return new ManagedRun(liveHint + "\n" + RunCommandOutputFormatter.handoff(updated, ForegroundPace.Release.SILENT),
            false);
    }

    private ManagedRun handoffToBackground(String taskId, String displayCommand, ForegroundPace.Release release) {
        commandTasks.markBackground(sessionId, taskId);
        CommandTaskManager.Task updated = commandTasks.get(sessionId, taskId);
        String liveHint = CommandToolSupport.liveNestedSandboxHint(commandTasks, updated, null);
        String body = RunCommandOutputFormatter.handoff(updated, release)
            + RunCommandOutputFormatter.backgroundTailAndDevHint(commandTasks, sessionId, taskId, displayCommand);
        return new ManagedRun(liveHint.isEmpty() ? body : liveHint + "\n" + body, false);
    }

    private static void terminateTimedOutSyncProcess(Process process, boolean finished) {
        if (finished) return;
        ProcessSupport.terminate(process);
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private ManagedRun handleManagedInterrupt(String taskId, CommandTaskManager.Task task) {
        commandTasks.stop(sessionId, taskId);
        CommandTaskManager.Task current = task;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (CommandToolSupport.running(current) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(25);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            current = commandTasks.get(sessionId, taskId);
        }
        Thread.currentThread().interrupt();
        return new ManagedRun("ERROR: 命令执行被中断\n" + CommandToolSupport.render(current), true);
    }

    private ManagedRun renderCompletedManagedRun(String taskId, Prepared prepared, CommandLaunch launch) {
        CommandTaskManager.Task task = commandTasks.get(sessionId, taskId);
        if (task == null) {
            return new ManagedRun("ERROR: 命令记录已清理，无法确认最终结果：" + taskId, true);
        }
        boolean compactSuccess =
            !CommandToolSupport.running(task) && CommandTaskStatus.COMPLETED.is(task.status()) && !task.background()
                && Integer.valueOf(0).equals(task.exitCode()) && (task.reason() == null || task.reason().isBlank());
        String completedOutput = RunCommandOutputFormatter.formatCompletedOutput(commandTasks, sessionId, taskId);
        boolean outputCompleteInline = !completedOutput.contains("command_logs");
        String rendered = RunCommandOutputFormatter.quickFailure(task)
            + (compactSuccess ? CommandToolSupport.renderCompletedForeground(task, outputCompleteInline)
                : CommandToolSupport.render(task));
        String hintPrefix = managedSandboxHint(task, prepared.unsandboxed());
        if (!hintPrefix.isEmpty()) {
            rendered = hintPrefix + "\n" + rendered;
        }
        rendered += completedOutput;
        String failureDigest = BuildTestFailureDigest.formatForTask(commandTasks, task, null);
        if (!failureDigest.isEmpty()) {
            rendered += failureDigest;
        }
        boolean omitDisabledSandboxLabel =
            compactSuccess && !prepared.unsandboxed() && launch.label() != null && launch.label().startsWith("隔离：已关闭");
        boolean missingBinaryFailure = (task.reason() != null && task.reason().startsWith("命令启动失败："))
            || Integer.valueOf(127).equals(task.exitCode())
            || (Integer.valueOf(71).equals(task.exitCode()) && completedOutput.contains("No such file"));
        String toolHint = missingBinaryFailure ? RunCommandOutputFormatter.toolNameCommandHint(prepared.command()) : "";
        if (!toolHint.isEmpty()) rendered = toolHint + "\n" + rendered;
        return new ManagedRun(omitDisabledSandboxLabel ? rendered : launch.label() + "\n" + rendered, true);
    }

    private String managedSandboxHint(CommandTaskManager.Task task, boolean unsandboxed) {
        String sandboxHint = CommandToolSupport.nestedSandboxHint(commandTasks, task);
        if (!sandboxHint.isEmpty()) {
            return sandboxHint;
        }
        return unsandboxed ? CommandToolSupport.unsandboxedDockerUnavailableHint(commandTasks, task)
            : CommandToolSupport.sandboxEscalationHint(commandTasks, task, paths.root());
    }

    private CommandTaskManager.Task awaitBackgroundGrace(String taskId, CommandTaskManager.Task task, long graceMs,
        boolean stopOnceOutputSeen) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs);
        CommandTaskManager.Task current = task;
        try {
            while (CommandToolSupport.running(current) && System.nanoTime() < deadline
                && !(stopOnceOutputSeen && commandTasks.logLength(sessionId, taskId) > 0L)) {
                Thread.sleep(50);
                current = commandTasks.get(sessionId, taskId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return current;
    }

    private String launchFailure(List<String> command, List<String> displayTokens, String message) {
        String headline =
            "ERROR: 无法启动命令 " + String.join(" ", displayTokens) + "：" + RunCommandOutputFormatter.redact(message);
        String executable = command.isEmpty() ? "" : RunCommandScriptBuilder.executableName(command.get(0));
        String toolHint = RunCommandOutputFormatter.toolNameCommandHint(command);
        if (!toolHint.isEmpty()) {
            missingCommandFailures = 0;
            return headline + "\n" + toolHint;
        }
        if (!RunCommandOutputFormatter.missingFileCommand(executable, message)) {
            missingCommandFailures = 0;
            return headline;
        }
        missingCommandFailures++;
        return RunCommandOutputFormatter.launchFailureText(headline, executable, missingCommandFailures);
    }

    private static void writeOrCloseStdin(Process process, String stdinText) {
        if (stdinText != null && !stdinText.isEmpty()) {
            byte[] payload = stdinText.getBytes(StandardCharsets.UTF_8);
            Thread.ofVirtual().start(() -> {
                try (OutputStream stdin = process.getOutputStream()) {
                    stdin.write(payload);
                    stdin.flush();
                } catch (IOException e) {
                    log.debug("子进程提前退出，停止写入 stdin：{}", e.getMessage());
                }
            });
            return;
        }
        try {
            process.getOutputStream().close();
        } catch (IOException e) {
            log.debug("关闭子进程 stdin 失败：{}", e.getMessage());
        }
    }

    private static CapturedOutput readLimited(Process process) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        boolean truncated = false;
        try (InputStream stream = process.getInputStream()) {
            truncated = drainLimitedStream(stream, output);
        } catch (IOException ignored) {
            // 流被超时关闭时仍保留已捕获的前缀输出
        }
        return new CapturedOutput(output.toByteArray(), truncated);
    }

    private static boolean drainLimitedStream(InputStream stream, ByteArrayOutputStream output) throws IOException {
        boolean truncated = false;
        byte[] chunk = new byte[8_192];
        int count;
        while ((count = stream.read(chunk)) != -1) {
            int remaining = RunCommandOutputFormatter.MAX_SYNC_OUTPUT_BYTES - output.size();
            if (remaining <= 0) {
                truncated = true;
                continue;
            }
            output.write(chunk, 0, Math.min(count, remaining));
            truncated |= count > remaining;
        }
        return truncated;
    }

    private static CapturedOutput await(CompletableFuture<CapturedOutput> future, Process process) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            closeQuietly(process.getInputStream());
            future.cancel(true);
            return new CapturedOutput(new byte[0], false);
        }
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // 释放超时或异常退出后的管道句柄
        }
    }

    private static int exitCode(Process process) {
        try {
            return process.exitValue();
        } catch (IllegalThreadStateException e) {
            return -1;
        }
    }
}
