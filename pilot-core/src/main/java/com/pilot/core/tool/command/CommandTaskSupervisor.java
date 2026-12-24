package com.pilot.core.tool.command;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.verify.VerifyReport;
import com.pilot.kit.util.Checks;

/**
 * 受管命令运行监督器：负责管道装配、交互标准输入与 SIGINT 投递、超时/退出轮询监督及状态原子发布
 */
class CommandTaskSupervisor {

    private static final long SUPERVISE_POLL_MILLIS = 25L; // 进程与后代树监督轮询间隔（毫秒）

    private final CommandTaskStore store; // 状态落盘仓储

    CommandTaskSupervisor(CommandTaskStore store) {
        this.store = Checks.isNotNull(store, "任务仓储不能为空");
    }

    void configurePipes(ProcessBuilder builder, Path workdir) {
        builder.directory(workdir.toFile()).redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectInput(ProcessBuilder.Redirect.PIPE);
        // 仅在调用方未显式丢弃 stderr（如 2>/dev/null）时才合并 stderr 到 stdout
        if (builder.redirectError() != ProcessBuilder.Redirect.DISCARD) {
            builder.redirectErrorStream(true);
        }
    }

    void setupInitialStdin(CommandTaskEntry entry, boolean interactive, String stdinText, ExecutorService workers)
        throws IOException {
        if (interactive) {
            return;
        }
        if (stdinText != null && !stdinText.isEmpty()) {
            byte[] payload = stdinText.getBytes(StandardCharsets.UTF_8);
            workers.submit(() -> {
                try (OutputStream stdin = entry.getProcess().getOutputStream()) {
                    stdin.write(payload);
                    stdin.flush();
                } catch (IOException ignored) {
                    // 子进程提前退出时停止写入
                }
            });
            return;
        }
        entry.getProcess().getOutputStream().close();
    }

    /**
     * 向已开启交互通道的运行中进程写入标准输入；endInput 为 true 时同步关闭 EOF
     */
    CommandTaskManager.Task writeInput(CommandTaskEntry entry, String text, boolean endInput) {
        Checks.isTrue(text == null || text.length() <= CommandTaskManager.MAX_INPUT_CHARS,
            "单次输入不能超过 " + CommandTaskManager.MAX_INPUT_CHARS + " 字符");
        synchronized (entry.getInputLock()) {
            Checks.isTrue(CommandTaskStatus.active(entry.getTask().status()),
                () -> new IllegalStateException("命令已结束（" + entry.getTask().status() + "），不能再写输入"));
            Checks.isTrue(entry.isStdinOpen(),
                () -> new IllegalStateException("该命令没有打开的输入通道：启动时未带 interactive=true，或输入已关闭"));
            try {
                OutputStream stdin = entry.getProcess().getOutputStream();
                if (text != null && !text.isEmpty()) {
                    stdin.write(text.getBytes(StandardCharsets.UTF_8));
                }
                stdin.flush();
                if (endInput) {
                    // 先置关闭再 close，避免 close 抛错时通道停留在打开状态
                    entry.setStdinOpen(false);
                    stdin.close();
                }
            } catch (IOException e) {
                entry.setStdinOpen(false);
                throw new IllegalStateException("写入命令输入失败：" + e.getMessage());
            }
        }
        return entry.getTask();
    }

    /**
     * 向运行中进程投递 SIGINT（Ctrl+C）；POSIX 使用原生信号，Windows 交互通道写入 0x03
     */
    CommandTaskManager.InterruptResult sendInterrupt(CommandTaskEntry entry) {
        Checks.isTrue(CommandTaskStatus.active(entry.getTask().status()),
            () -> new IllegalStateException("命令已结束（" + entry.getTask().status() + "），无法发送 SIGINT"));
        if (ProcessSupport.sendInterrupt(entry.getProcess())) {
            return new CommandTaskManager.InterruptResult(entry.getTask(),
                "已向进程发送 SIGINT（Ctrl+C）；用 command_status / command_logs 观察响应。");
        }
        synchronized (entry.getInputLock()) {
            if (!entry.isStdinOpen() || entry.getProcess() == null || !entry.getProcess().isAlive()) {
                throw new IllegalStateException("当前平台/管道模式无法直接投递 SIGINT（未打开交互输入）；请改用 stop_command 终止命令。");
            }
            try {
                OutputStream stdin = entry.getProcess().getOutputStream();
                stdin.write(0x03);
                stdin.flush();
                return new CommandTaskManager.InterruptResult(entry.getTask(),
                    "已向交互标准输入发送 Ctrl+C（0x03）；Windows 管道模式下若目标进程未响应，请使用 stop_command 终止进程树。");
            } catch (IOException e) {
                entry.setStdinOpen(false);
                throw new IllegalStateException("发送 Ctrl+C 失败：" + e.getMessage());
            }
        }
    }

    /**
     * 持续监督主进程及其后代树直至退出或超时终止，排空输出后原子发布终态并回调完成监听
     */
    void supervise(CommandTaskEntry entry, long timeoutMillis, Supplier<VerifyReport> reports,
        BiConsumer<CommandTaskEntry, CommandTaskManager.Task> onTerminal) {
        long started = System.nanoTime();
        try {
            awaitProcessTreeExit(entry, started, timeoutMillis);
            // 先排空读线程再发布终态，避免丢失退出前最后一批输出
            CommandTaskProcessTree.awaitReader(entry);
            int exit = entry.getProcess().exitValue();
            if (exit == 0 && entry.getStopStatus() == null) {
                entry.setTestReport(reports.get());
            }
            CommandTaskManager.Task terminal;
            synchronized (entry) {
                CommandTaskStatus status = entry.getStopStatus() != null ? entry.getStopStatus()
                    : exit == 0 ? CommandTaskStatus.COMPLETED : CommandTaskStatus.FAILED;
                String reason = entry.getStopReason() != null ? entry.getStopReason()
                    : exit == 0 ? "" : "命令退出码 " + exit;
                terminal = CommandTaskStore.withState(entry.getTask(), status, entry.getTask().pid(), exit,
                    Instant.now(), reason);
                publish(entry, terminal);
            }
            onTerminal.accept(entry, terminal);
        } catch (InterruptedException e) {
            requestStop(entry, CommandTaskStatus.INTERRUPTED, "服务停止，命令已终止");
            CommandTaskProcessTree.forceTerminateTree(entry);
            CommandTaskProcessTree.awaitReader(entry);
            CommandTaskManager.Task terminal;
            synchronized (entry) {
                Integer exit = entry.getProcess().isAlive() ? null : entry.getProcess().exitValue();
                terminal = CommandTaskStore.withState(entry.getTask(), entry.getStopStatus(), entry.getTask().pid(),
                    exit, Instant.now(), entry.getStopReason());
                publish(entry, terminal);
            }
            onTerminal.accept(entry, terminal);
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            CommandTaskProcessTree.forceTerminateTree(entry);
            CommandTaskManager.Task terminal;
            synchronized (entry) {
                terminal = CommandTaskStore.withState(entry.getTask(), CommandTaskStatus.FAILED, entry.getTask().pid(),
                    null, Instant.now(), CommandTaskLogStore.redact("命令监控失败：" + e.getMessage(), entry.getSecrets()));
                publish(entry, terminal);
            }
            onTerminal.accept(entry, terminal);
        }
    }

    private void awaitProcessTreeExit(CommandTaskEntry entry, long started, long timeoutMillis)
        throws InterruptedException {
        while (true) {
            CommandTaskProcessTree.discoverDescendants(entry);
            if (!entry.getProcess().isAlive() && !CommandTaskProcessTree.hasLiveDescendants(entry)) break;
            if (timeoutMillis > 0 && entry.getStopStatus() == null
                && System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)) {
                requestStop(entry, CommandTaskStatus.TIMED_OUT, "命令超过运行时限，已终止进程树");
            }
            if (entry.getStopStatus() != null) CommandTaskProcessTree.terminateStep(entry);
            Thread.sleep(SUPERVISE_POLL_MILLIS);
        }
    }

    void requestStop(CommandTaskEntry entry, CommandTaskStatus status, String reason) {
        synchronized (entry) {
            if (!CommandTaskStatus.active(entry.getTask().status()) || entry.getStopStatus() != null) {
                return;
            }
            entry.setStopReason(reason);
            entry.setStoppingAt(System.nanoTime());
            entry.setStopStatus(status);
            publish(entry, CommandTaskStore.withState(entry.getTask(), CommandTaskStatus.STOPPING,
                entry.getTask().pid(), null, null, reason));
        }
    }

    /**
     * 先落盘、后发布：保证外部观察者看到的状态必然已持久化完成
     */
    void publish(CommandTaskEntry entry, CommandTaskManager.Task next) {
        store.persist(next);
        entry.setTask(next);
    }
}
