package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.verify.MavenSurefireAdapter;
import com.pilot.core.verify.VerifyReport;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * 受管命令任务管理器：对外统一暴露命令启动、交互输入/中断、状态查询、日志分页、会话隔离与终态通知，
 * 持久化、日志读写、运行监督与进程树治理分别委托给同包 {@code CommandTask*} 协作者
 */
@Slf4j
public class CommandTaskManager implements AutoCloseable {

    public record Task(String taskId, String sessionId, String command, String workdir, String status, Long pid,
        Integer exitCode, Instant startedAt, Instant finishedAt, boolean background, long timeoutSeconds, String reason,
        CommandChangeTracker.Handle changeTracking) {
        /** 兼容无变更追踪句柄的历史构造签名 */
        public Task(String taskId, String sessionId, String command, String workdir, String status, Long pid,
            Integer exitCode, Instant startedAt, Instant finishedAt, boolean background, long timeoutSeconds,
            String reason) {
            this(taskId, sessionId, command, workdir, status, pid, exitCode, startedAt, finishedAt, background,
                timeoutSeconds, reason, null);
        }
    }

    /** 偏移量与上限按 Unicode 码点计数，调用方应原样复用 nextOffset */
    public record LogChunk(String taskId, long offset, long nextOffset, String text, boolean eof, boolean truncated) {
    }

    /** 后台/前台命令进入终态时的完成通知载荷 */
    public record CompletionEvent(Task task, String tailOutput) {
        public CompletionEvent {
            Checks.isNotNull(task, "task 不能为空");
            tailOutput = tailOutput == null ? "" : tailOutput;
        }
    }

    /** 发送 SIGINT/Ctrl+C 中断信号后的回执 */
    public record InterruptResult(Task task, String note) {
    }

    private static final long DEFAULT_OUTPUT_LIMIT = 10L * 1024 * 1024; // 默认单日志磁盘上限 10 MiB
    private static final int DEFAULT_CONCURRENCY_LIMIT = 16; // 默认并发运行任务上限
    private static final int DEFAULT_RETAINED_LIMIT = 128; // 默认保留历史任务数
    private static final int COMPLETION_TAIL_CHARS = 1_200; // 完成事件附带的尾日志字符数
    private static final int MAX_COMMAND_CHARS = 8192; // 显示命令最大长度
    static final int MAX_INPUT_CHARS = 8192; // 单次写入标准输入上限，避免写满管道阻塞

    private final CommandTaskStore store; // 任务元数据持久化与恢复仓储
    private final CommandTaskLogStore logStore; // 日志增量读取、脱敏与滚动存储
    private final CommandTaskSupervisor supervisor; // 管道、交互输入与进程生命周期监督器
    private final int concurrencyLimit; // 同时运行任务上限
    private final int retainedLimit; // 最多保留任务条数
    private final Map<String, CommandTaskEntry> entries = new ConcurrentHashMap<>(); // 活跃与历史任务索引
    private final CopyOnWriteArrayList<Consumer<CompletionEvent>> completionListeners = new CopyOnWriteArrayList<>(); // 终态完成监听器
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor(); // 读输出与监督虚拟线程池
    private volatile boolean closed; // 管理器是否已关闭

    public CommandTaskManager(Path storage, ObjectMapper mapper) {
        this(storage, mapper, DEFAULT_OUTPUT_LIMIT, DEFAULT_CONCURRENCY_LIMIT, DEFAULT_RETAINED_LIMIT, true);
    }

    CommandTaskManager(Path storage, ObjectMapper mapper, long outputLimit, int concurrencyLimit, int retainedLimit) {
        this(storage, mapper, outputLimit, concurrencyLimit, retainedLimit, false);
    }

    // 初始化存储、日志读写和进程监督器，启动时立刻从磁盘恢复上次遗留的任务状态
    CommandTaskManager(Path storage, ObjectMapper mapper, long outputLimit, int concurrencyLimit, int retainedLimit,
        boolean rollingLogs) {
        Checks.isNotNull(storage, "任务存储目录不能为空");
        Checks.isNotNull(mapper, "JSON 序列化器不能为空");
        Checks.isTrue(outputLimit >= 1 && concurrencyLimit >= 1 && retainedLimit >= concurrencyLimit,
            "命令任务配额参数无效");
        this.concurrencyLimit = concurrencyLimit;
        this.retainedLimit = retainedLimit;
        this.store = new CommandTaskStore(storage, mapper, outputLimit, retainedLimit);
        this.logStore = new CommandTaskLogStore(this.store, outputLimit, rollingLogs);
        this.supervisor = new CommandTaskSupervisor(this.store);
        this.store.recoverAll(entries);
    }

    /**
     * 设置单一命令终态监听器；传 null 时清空现有监听
     */
    public void setCompletionListener(Consumer<CompletionEvent> listener) {
        completionListeners.clear();
        if (listener != null) {
            completionListeners.add(listener);
        }
    }

    /**
     * 注册命令终态监听器，返回可注销句柄
     */
    public AutoCloseable addCompletionListener(Consumer<CompletionEvent> listener) {
        Checks.isNotNull(listener, "命令完成监听器不能为空");
        completionListeners.add(listener);
        return () -> completionListeners.remove(listener);
    }

    public synchronized Task start(String sessionId, String displayCommand, ProcessBuilder builder, boolean background,
        long timeoutMillis) {
        return start(sessionId, displayCommand, builder, background, timeoutMillis, null);
    }

    public synchronized Task start(String sessionId, String displayCommand, ProcessBuilder builder, boolean background,
        long timeoutMillis, CommandChangeTracker.Handle changeTracking) {
        return start(sessionId, displayCommand, builder, background, timeoutMillis, changeTracking, false);
    }

    public synchronized Task start(String sessionId, String displayCommand, ProcessBuilder builder, boolean background,
        long timeoutMillis, CommandChangeTracker.Handle changeTracking, boolean interactive) {
        return start(sessionId, displayCommand, builder, background, timeoutMillis, changeTracking, interactive, null);
    }

    /**
     * 启动受管命令进程；interactive 为 true 时保留 stdin 供 {@link #input} 持续写入，
     * 否则若提供 stdinText 则异步写入后关闭 EOF
     */
    public synchronized Task start(String sessionId, String displayCommand, ProcessBuilder builder, boolean background,
        long timeoutMillis, CommandChangeTracker.Handle changeTracking, boolean interactive, String stdinText) {
        validateStartPreconditions(sessionId, displayCommand, builder, background, timeoutMillis);
        store.prune(entries, retainedLimit - 1);

        List<String> secrets = CommandToolSupport.secretEnvValues(builder.environment(), 1);
        Path workdir = CommandTaskStore.canonical(builder.directory() == null ? Path.of("") : builder.directory().toPath());
        String id = "cmd_" + UUID.randomUUID();
        long timeoutSeconds = timeoutMillis / 1000 + (timeoutMillis % 1000 == 0 ? 0 : 1);
        Task initial = new Task(id, sessionId, CommandTaskLogStore.redact(displayCommand, secrets), workdir.toString(),
            CommandTaskStatus.RUNNING.name(), null, null, Instant.now(), null, background, timeoutSeconds, "",
            changeTracking);
        CommandTaskEntry entry = new CommandTaskEntry(initial, secrets, interactive);

        try {
            // 元数据先于进程落盘，确保崩溃恢复不会漏掉已启动进程
            store.persist(entry.getTask());
            supervisor.configurePipes(builder, workdir);
            Supplier<VerifyReport> reports = MavenSurefireAdapter.trackReports(workdir, displayCommand);
            entry.setProcess(builder.start());

            // 立刻回写 PID 并落盘，再向外部可见集合发布
            entry.setTask(CommandTaskStore.withState(entry.getTask(), CommandTaskStatus.RUNNING,
                CommandTaskProcessTree.pid(entry.getProcess()), null, null, ""));
            store.persist(entry.getTask());
            CommandTaskProcessTree.discoverDescendants(entry);
            entries.put(id, entry);

            supervisor.setupInitialStdin(entry, interactive, stdinText, workers);
            entry.setReader(workers.submit(() -> logStore.drainProcessOutput(entry,
                (status, reason) -> supervisor.requestStop(entry, status, reason))));
            CommandTaskProcessTree.discoverDescendants(entry);
            workers.submit(() -> supervisor.supervise(entry, timeoutMillis, reports, this::notifyCompletion));
        } catch (IOException | RuntimeException failure) {
            handleStartFailure(id, displayCommand, entry, secrets, failure);
        }
        return entry.getTask();
    }

    /**
     * 向以 interactive 启动且仍在运行的命令写标准输入；endInput 为 true 时写完关闭 EOF
     */
    public Task input(String sessionId, String taskId, String text, boolean endInput, String ownerSessionId) {
        CommandTaskEntry entry = owned(ownerOf(sessionId, ownerSessionId), taskId);
        return entry == null ? null : supervisor.writeInput(entry, text, endInput);
    }

    /**
     * 向仍在运行的命令发送 SIGINT（Ctrl+C）
     */
    public InterruptResult interrupt(String sessionId, String taskId, String ownerSessionId) {
        CommandTaskEntry entry = owned(ownerOf(sessionId, ownerSessionId), taskId);
        return entry == null ? null : supervisor.sendInterrupt(entry);
    }

    /**
     * 距离最近一次新输出经过的毫秒数；尚无输出时从进程启动算起
     */
    public long quietMillis(String sessionId, String taskId) {
        return quietMillis(sessionId, taskId, null);
    }

    // 按指定归属会话查询命令距离上次吐日志已经安静了多久
    public long quietMillis(String sessionId, String taskId, String ownerSessionId) {
        CommandTaskEntry entry = owned(ownerOf(sessionId, ownerSessionId), taskId);
        if (entry == null) {
            return 0L;
        }
        long mark;
        synchronized (entry.getLogLock()) {
            mark = entry.lastActivityNanos();
        }
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - mark));
    }

    /** 前台任务转入后台继续运行 */
    public void markBackground(String sessionId, String taskId) {
        CommandTaskEntry entry = owned(sessionId, taskId);
        if (entry == null) {
            return;
        }
        // 在条目锁内把 background 翻成 true 并落盘发布，已经退出或本来就在后台就跳过
        synchronized (entry) {
            Task current = entry.getTask();
            if (current.background() || !running(current)) {
                return;
            }
            supervisor.publish(entry, new Task(current.taskId(), current.sessionId(), current.command(),
                current.workdir(), current.status(), current.pid(), current.exitCode(), current.startedAt(),
                current.finishedAt(), true, current.timeoutSeconds(), current.reason(), current.changeTracking()));
        }
    }

    public Task get(String sessionId, String taskId) {
        return get(sessionId, taskId, null);
    }

    /**
     * 查询命令任务；ownerSessionId 非空时跨会话按归属会话查找，否则仅限当前会话
     */
    public Task get(String sessionId, String taskId, String ownerSessionId) {
        CommandTaskEntry entry = owned(ownerOf(sessionId, ownerSessionId), taskId);
        return entry == null ? null : entry.getTask();
    }

    public long logLength(String sessionId, String taskId) {
        return logLength(sessionId, taskId, null);
    }

    // 查询任务当前累计输出的日志总码点数
    public long logLength(String sessionId, String taskId, String ownerSessionId) {
        CommandTaskEntry entry = owned(ownerOf(sessionId, ownerSessionId), taskId);
        if (entry == null) {
            return 0L;
        }
        synchronized (entry.getLogLock()) {
            return entry.getLogPoints();
        }
    }

    // 列出当前会话下所有受管命令，按启动时间从新到旧排
    public List<Task> list(String sessionId) {
        store.sessionDirectory(sessionId);
        return entries.values().stream().map(CommandTaskEntry::getTask)
            .filter(task -> task.sessionId().equals(sessionId))
            .sorted(Comparator.comparing(Task::startedAt).reversed()).toList();
    }

    /**
     * 跨会话列出全部命令任务，运行中的排在前面，同组按启动时间倒序
     */
    public List<Task> listAll() {
        return entries.values().stream().map(CommandTaskEntry::getTask).sorted(Comparator
            .comparing((Task task) -> !running(task)).thenComparing(Task::startedAt, Comparator.reverseOrder()))
            .toList();
    }

    public LogChunk logs(String sessionId, String taskId, long offset, int limit) {
        return logs(sessionId, taskId, offset, limit, null);
    }

    public LogChunk logs(String sessionId, String taskId, long offset, int limit, String ownerSessionId) {
        return logStore.readLogs(owned(ownerOf(sessionId, ownerSessionId), taskId), taskId, offset, limit);
    }

    public LogChunk tail(String sessionId, String taskId, int limit, String ownerSessionId) {
        return logStore.readTail(owned(ownerOf(sessionId, ownerSessionId), taskId), taskId, limit);
    }

    public Task stop(String sessionId, String taskId) {
        return stop(sessionId, taskId, null);
    }

    // 请求停止单个受管命令（标记 CANCELLED 并回收进程树）
    public Task stop(String sessionId, String taskId, String ownerSessionId) {
        CommandTaskEntry entry = owned(ownerOf(sessionId, ownerSessionId), taskId);
        if (entry == null) {
            return null;
        }
        supervisor.requestStop(entry, CommandTaskStatus.CANCELLED, "用户停止了命令");
        return entry.getTask();
    }

    /**
     * 关闭会话并停止该会话下的全部运行中命令，阻止后续再为该会话启动新命令
     */
    public synchronized void stopSession(String sessionId) {
        store.markSessionClosed(sessionId);
        entries.values().stream().filter(entry -> entry.getTask().sessionId().equals(sessionId))
            .forEach(entry -> supervisor.requestStop(entry, CommandTaskStatus.CANCELLED, "会话已关闭"));
    }

    /**
     * 返回正在占用指定工作区（含父子目录）的运行中任务
     */
    public List<Task> runningInWorkspace(Path workspace) {
        Path path = CommandTaskStore.canonical(workspace);
        return entries.values().stream().map(CommandTaskEntry::getTask).filter(CommandTaskManager::running)
            .filter(task -> Path.of(task.workdir()).startsWith(path) || path.startsWith(Path.of(task.workdir())))
            .toList();
    }

    public boolean hasRunningInWorkspace(Path workspace) {
        return !runningInWorkspace(workspace).isEmpty();
    }

    public boolean hasRunningTasks() {
        return entries.values().stream().anyMatch(entry -> running(entry.getTask()));
    }

    VerifyReport testReport(String sessionId, String taskId) {
        CommandTaskEntry entry = owned(sessionId, taskId);
        return entry == null ? null : entry.getTestReport();
    }

    int trackedDescendantCount(String taskId) {
        CommandTaskEntry entry = entries.get(taskId);
        return entry == null ? 0 : entry.getDescendants().size();
    }

    static boolean isProcessRunning(ProcessHandle handle) {
        return CommandTaskProcessTree.isProcessRunning(handle);
    }

    static boolean isZombieStatus(String status) {
        return CommandTaskProcessTree.isZombieStatus(status);
    }

    // 幂等优雅关闭：锁内把所有还在跑的任务标停并关线程池，锁外等虚拟线程收尾（超时强杀）
    @Override
    public void close() {
        synchronized (this) { // 先置关闭标记并给所有任务发停止信号，阻止新任务再进来
            if (closed) {
                return;
            }
            closed = true;
            entries.values().forEach(
                entry -> supervisor.requestStop(entry, CommandTaskStatus.INTERRUPTED, "服务停止，命令已终止"));
            workers.shutdown();
        }
        // 等输出读取和监督线程有序退出，5 秒没退完再 shutdownNow 强行收场
        try {
            if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
                workers.shutdownNow();
                workers.awaitTermination(3, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // 启动前硬校验：会话未关闭、超时合法、命令非空且不超长、并发数没撞天花板
    private void validateStartPreconditions(String sessionId, String displayCommand, ProcessBuilder builder,
        boolean background, long timeoutMillis) {
        store.sessionDirectory(sessionId);
        Checks.isNotNull(builder, "进程构建器不能为空");
        Checks.isTrue(!closed && !store.isSessionClosed(sessionId),
            () -> new IllegalStateException("命令任务所属会话已关闭"));
        Checks.isTrue(timeoutMillis > 0 || (timeoutMillis == 0 && background),
            "前台命令超时必须大于零；后台命令可设为零以持续运行");
        Checks.isTrue(displayCommand != null && !displayCommand.isBlank() && displayCommand.length() <= MAX_COMMAND_CHARS,
            "命令不能为空且不能超过 " + MAX_COMMAND_CHARS + " 字符");
        Checks.isTrue(entries.values().stream().filter(entry -> running(entry.getTask())).count() < concurrencyLimit,
            () -> new IllegalStateException("后台命令并发数已达上限 " + concurrencyLimit));
    }

    // 进程拉起中途失败时的收尾：杀掉可能已起半截的进程、把脱敏失败态落盘并补发完成通知
    private void handleStartFailure(String id, String displayCommand, CommandTaskEntry entry, List<String> secrets,
        Exception failure) {
        log.warn("命令启动失败（{}）：{}", displayCommand, failure.toString());
        if (entry.getProcess() != null) {
            ProcessSupport.terminate(entry.getProcess());
        }
        Task failed = CommandTaskStore.withState(entry.getTask(), CommandTaskStatus.FAILED,
            CommandTaskProcessTree.pid(entry.getProcess()), null, Instant.now(),
            CommandTaskLogStore.redact("命令启动失败：" + failure.getMessage(), secrets));
        store.persist(failed);
        entry.setTask(failed);
        entries.putIfAbsent(id, entry);
        notifyCompletion(entry, failed);
    }

    // 仅在任务首次进入终态时广播一次完成事件（附带尾日志）；单个监听器抛异常不影响其他监听器
    private void notifyCompletion(CommandTaskEntry entry, Task terminal) {
        if (terminal == null || running(terminal) || completionListeners.isEmpty()
            || !entry.markCompletionNotified()) {
            return;
        }
        // 尽量顺手带一段尾日志，读失败就退化为空串不阻塞通知
        String tailText = "";
        try {
            LogChunk tailChunk = tail(terminal.sessionId(), terminal.taskId(), COMPLETION_TAIL_CHARS, null);
            if (tailChunk != null && tailChunk.text() != null) {
                tailText = tailChunk.text();
            }
        } catch (RuntimeException e) {
            log.debug("读取命令完成尾日志失败 {}（{}）", terminal.taskId(), e.getClass().getSimpleName());
        }
        // 逐个通知订阅方，隔离单个回调异常
        CompletionEvent event = new CompletionEvent(terminal, tailText);
        for (Consumer<CompletionEvent> listener : completionListeners) {
            try {
                listener.accept(event);
            } catch (RuntimeException e) {
                log.warn("命令完成监听器执行异常：{}（{}）", terminal.taskId(), e.toString());
            }
        }
    }

    // 校验会话合法并做归属隔离，防止跨会话越权查停别人的任务
    private CommandTaskEntry owned(String session, String id) {
        store.sessionDirectory(session);
        CommandTaskEntry entry = id == null ? null : entries.get(id);
        return entry != null && entry.getTask().sessionId().equals(session) ? entry : null;
    }

    private static String ownerOf(String sessionId, String ownerSessionId) {
        return ownerSessionId == null || ownerSessionId.isBlank() ? sessionId : ownerSessionId;
    }

    private static boolean running(Task task) {
        return CommandTaskStatus.active(task.status());
    }
}
