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
    static class CapturedOutput {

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

        // 1. 装配沙箱 profile 和进程启动器，失败直接返回原因
        CommandLaunch launch = RunCommandLauncher.launch(paths, planner.resolveConfiguredSandboxMode(),
            planner.isManagedServiceMode(), command, workdir, prepared.env(), unsandboxed, prepared.discardStderr(),
            prepared.toolHintTokens(), prepared.pendingPowerShellScript());
        if (launch.builder() == null) {
            return "ERROR: " + launch.label();
        }

        // 2. 启动子进程并异步排空输出（防写满管道死锁），超时或中断立刻杀整棵进程树，finally 清理临时文件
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

            // 3. 收齐已捕获的输出字节、解码脱敏并拼装最终返回文本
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
        // 1. 装配启动器并交给 CommandTaskManager 拉起进程，同时挂上进程退出清理钩子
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

        // 2. 后台启动先短等几秒宽限（短单测跑完了就直接给终态，省一次查状态往返）
        boolean longCommand = ForegroundPace.expectsLong(displayCommand);
        boolean devServer = RunCommandOutputFormatter.isDevServerCommand(displayCommand);
        ManagedRun bgResult = prepared.background() && CommandToolSupport.running(task)
            ? tryReturnBackgroundTask(task, prepared, displayCommand, longCommand, devServer, backgroundTestGraceMs)
            : null;
        if (bgResult != null) return bgResult;
        if (prepared.background() && CommandToolSupport.running(task)) task = commandTasks.get(sessionId, task.taskId());

        // 3. 前台轮询等待：长时间静默或超过 2 分钟自动转后台，否则等到自然结束并渲染结果
        ManagedRun handoff = awaitManagedForeground(task, displayCommand, longCommand, silenceLimitMs, holdLimitMs);
        if (handoff != null) {
            return handoff;
        }
        return renderCompletedManagedRun(task.taskId(), prepared, launch);
    }

    // 后台任务宽限期结束后如果还在跑，就附带当前尾日志直接以非终态返回给模型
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

    // 包装前台轮询，如果当前调用线程被中断（如用户点取消）则立刻停掉子任务
    private ManagedRun awaitManagedForeground(CommandTaskManager.Task initial, String displayCommand,
        boolean longCommand, long silenceLimitMs, long holdLimitMs) {
        try {
            return pollManagedForeground(initial, displayCommand, longCommand, silenceLimitMs, holdLimitMs);
        } catch (InterruptedException e) {
            return handleManagedInterrupt(initial.taskId(), commandTasks.get(sessionId, initial.taskId()));
        }
    }

    // 每 50ms 轮询前台托管任务：静默超 5 秒后每秒探一次嵌套沙箱卡死，触发静默/总时长阈值则转入后台
    private ManagedRun pollManagedForeground(CommandTaskManager.Task initial, String displayCommand,
        boolean longCommand, long silenceLimitMs, long holdLimitMs) throws InterruptedException {
        CommandTaskManager.Task task = initial;
        String taskId = initial.taskId();
        long heldFrom = System.nanoTime();
        long lastSandboxProbe = heldFrom;

        // 进程一退出就立刻跳出循环；仍在跑时按节拍检查嵌套沙箱卡死与前台转后台阈值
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

    // 日志里已经出现嵌套沙箱拒绝时提前转后台并报警，避免傻等超时
    private ManagedRun handoffIfLiveSandboxDenied(String taskId, CommandTaskManager.Task task) {
        String liveHint = CommandToolSupport.liveNestedSandboxHint(commandTasks, task, null);
        if (liveHint.isEmpty()) return null;
        commandTasks.markBackground(sessionId, taskId);
        CommandTaskManager.Task updated = commandTasks.get(sessionId, taskId);
        return new ManagedRun(liveHint + "\n" + RunCommandOutputFormatter.handoff(updated, ForegroundPace.Release.SILENT),
            false);
    }

    // 把运行中的前台任务标记成后台，拼上转场说明和当前尾日志返回给模型
    private ManagedRun handoffToBackground(String taskId, String displayCommand, ForegroundPace.Release release) {
        commandTasks.markBackground(sessionId, taskId);
        CommandTaskManager.Task updated = commandTasks.get(sessionId, taskId);
        String liveHint = CommandToolSupport.liveNestedSandboxHint(commandTasks, updated, null);
        String body = RunCommandOutputFormatter.handoff(updated, release)
            + RunCommandOutputFormatter.backgroundTailAndDevHint(commandTasks, sessionId, taskId, displayCommand);
        return new ManagedRun(liveHint.isEmpty() ? body : liveHint + "\n" + body, false);
    }

    // 同步命令超时后终止进程树，并最多等 2 秒让进程收敛以便读完最后一点输出
    private static void terminateTimedOutSyncProcess(Process process, boolean finished) {
        if (finished) return;
        ProcessSupport.terminate(process);
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // 前台等待被打断时主动停止托管任务，最多等 3 秒收齐终态再恢复当前线程中断位
    private ManagedRun handleManagedInterrupt(String taskId, CommandTaskManager.Task task) {
        commandTasks.stop(sessionId, taskId);
        CommandTaskManager.Task current = task;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);

        // 短轮询等子进程树落入终态，期间即使再次收到中断也要恢复中断标志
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

    // 渲染已结束的托管命令结果：紧凑成功卡片、沙箱诊断提示、日志首尾节选、测试失败摘要和误写工具名提醒
    private ManagedRun renderCompletedManagedRun(String taskId, Prepared prepared, CommandLaunch launch) {
        CommandTaskManager.Task task = commandTasks.get(sessionId, taskId);
        if (task == null) {
            return new ManagedRun("ERROR: 命令记录已清理，无法确认最终结果：" + taskId, true);
        }

        // 1. 判定是否走精简成功输出格式，并读取完整或首尾裁剪后的日志内容
        boolean compactSuccess =
            !CommandToolSupport.running(task) && CommandTaskStatus.COMPLETED.is(task.status()) && !task.background()
                && Integer.valueOf(0).equals(task.exitCode()) && (task.reason() == null || task.reason().isBlank());
        String completedOutput = RunCommandOutputFormatter.formatCompletedOutput(commandTasks, sessionId, taskId);
        boolean outputCompleteInline = !completedOutput.contains("command_logs");
        String rendered = RunCommandOutputFormatter.quickFailure(task)
            + (compactSuccess ? CommandToolSupport.renderCompletedForeground(task, outputCompleteInline)
                : CommandToolSupport.render(task));

        // 2. 拼上沙箱诊断提示、日志正文以及多语言编译/单测失败摘要
        String hintPrefix = managedSandboxHint(task, prepared.unsandboxed());
        if (!hintPrefix.isEmpty()) {
            rendered = hintPrefix + "\n" + rendered;
        }
        rendered += completedOutput;
        String failureDigest = BuildTestFailureDigest.formatForTask(commandTasks, task, null);
        if (!failureDigest.isEmpty()) {
            rendered += failureDigest;
        }

        // 3. 缺可执行文件时检查是不是把内置工具名（如 git_status）当成 shell 命令了，最后决定是否带沙箱头标签
        boolean omitDisabledSandboxLabel =
            compactSuccess && !prepared.unsandboxed() && launch.label() != null && launch.label().startsWith("隔离：已关闭");
        boolean missingBinaryFailure = (task.reason() != null && task.reason().startsWith("命令启动失败："))
            || Integer.valueOf(127).equals(task.exitCode())
            || (Integer.valueOf(71).equals(task.exitCode()) && completedOutput.contains("No such file"));
        String toolHint = missingBinaryFailure ? RunCommandOutputFormatter.toolNameCommandHint(prepared.command()) : "";
        if (!toolHint.isEmpty()) rendered = toolHint + "\n" + rendered;
        return new ManagedRun(omitDisabledSandboxLabel ? rendered : launch.label() + "\n" + rendered, true);
    }

    // 按优先级提取托管任务的沙箱提示：嵌套沙箱 > 无沙箱 Docker 不可用 > 可申请出沙箱提示
    private String managedSandboxHint(CommandTaskManager.Task task, boolean unsandboxed) {
        String sandboxHint = CommandToolSupport.nestedSandboxHint(commandTasks, task);
        if (!sandboxHint.isEmpty()) {
            return sandboxHint;
        }
        return unsandboxed ? CommandToolSupport.unsandboxedDockerUnavailableHint(commandTasks, task)
            : CommandToolSupport.sandboxEscalationHint(commandTasks, task, paths.root());
    }

    // 后台启动后的短宽限等待：命令提前退出或开发服务已吐出首条日志就立刻返回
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

    // 拼装进程启动失败文案，并统计连续缺 Unix 文件命令的次数以升级纠偏提示
    private String launchFailure(List<String> command, List<String> displayTokens, String message) {
        String headline =
            "ERROR: 无法启动命令 " + String.join(" ", displayTokens) + "：" + RunCommandOutputFormatter.redact(message);
        String executable = command.isEmpty() ? "" : RunCommandScriptBuilder.executableName(command.get(0));

        // 优先纠正把内置工具名当 shell 命令的情况；其次统计常见缺失文件命令的连续失败次数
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

    // 有标准输入内容时起虚拟线程写入并关流防阻塞，没有则立刻关 stdin 给子进程发 EOF
    private static void writeOrCloseStdin(Process process, String stdinText) {
        if (stdinText != null && !stdinText.isEmpty()) {
            // 异步写入避免大段 heredoc 把 OS 管道缓冲区写满而与主线程死锁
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
        // 无输入时主动关闭 stdin，防止交互命令干等键盘输入卡死
        try {
            process.getOutputStream().close();
        } catch (IOException e) {
            log.debug("关闭子进程 stdin 失败：{}", e.getMessage());
        }
    }

    // 捕获同步子进程最多 MAX_SYNC_OUTPUT_BYTES 字节输出，超过上限只丢弃不塞死管道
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

    // 持续排空子进程输出流：前 1 MiB 写入内存，超限后仍继续读完丢弃防止子进程因管道满而卡死
    private static boolean drainLimitedStream(InputStream stream, ByteArrayOutputStream output) throws IOException {
        boolean truncated = false;
        byte[] chunk = new byte[8_192];
        int count;
        while ((count = stream.read(chunk)) != -1) {
            int remaining = RunCommandOutputFormatter.MAX_SYNC_OUTPUT_BYTES - output.size();
            if (remaining <= 0) {
                // 超出的内容丢掉，但要继续读。否则管道一满，子进程就写不下去了。
                truncated = true;
                continue;
            }
            output.write(chunk, 0, Math.min(count, remaining));
            truncated |= count > remaining;
        }
        return truncated;
    }

    // 最多等 5 秒收完输出读线程结果，超时或中断则关流取消防无限挂起
    static CapturedOutput await(CompletableFuture<CapturedOutput> future, Process process) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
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
