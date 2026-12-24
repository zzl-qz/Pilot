package com.pilot.core.tool.command;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * 受管命令任务持久化仓储：负责元数据原子落盘、崩溃恢复、会话关闭标记与历史记录淘汰
 */
@Slf4j
class CommandTaskStore {

    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,160}"); // 合法会话 ID 格式
    private static final Pattern TASK_ID_PATTERN = Pattern.compile("cmd_[A-Za-z0-9_-]{1,160}"); // 合法命令任务 ID 格式
    private static final long MAX_METADATA_BYTES = 128L * 1024; // 单条任务元数据大小上限
    private static final int PERSIST_MAX_ATTEMPTS = 4; // 遇到锁文件冲突时的重试次数
    private static final long PERSIST_RETRY_BASE_MILLIS = 25L; // 落盘重试线性退避基数（毫秒）

    private final Path storage; // 任务持久化根目录
    private final ObjectMapper mapper; // JSON 编解码器
    private final long outputLimit; // 单个日志文件大小上限
    private final int retainedLimit; // 最多保留的历史任务数

    CommandTaskStore(Path storage, ObjectMapper mapper, long outputLimit, int retainedLimit) {
        this.storage = Checks.isNotNull(storage, "任务存储目录不能为空").toAbsolutePath().normalize();
        this.mapper = Checks.isNotNull(mapper, "JSON 序列化器不能为空");
        this.outputLimit = outputLimit;
        this.retainedLimit = retainedLimit;
    }

    // 校验会话 ID 白名单格式并返回对应存储子目录，防止路径穿越
    Path sessionDirectory(String sessionId) {
        Checks.isTrue(sessionId != null && SESSION_ID_PATTERN.matcher(sessionId).matches(), "非法会话标识符");
        return storage.resolve(sessionId);
    }

    boolean isSessionClosed(String sessionId) {
        return Files.exists(sessionDirectory(sessionId).resolve(".closed"));
    }

    // 写入 .closed 标记文件，防止会话关闭后又被旧调用重新拉起后台命令
    void markSessionClosed(String sessionId) {
        try {
            Path directory = sessionDirectory(sessionId);
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(".closed"), "closed", StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // 校验任务 ID 格式并定位其元数据 JSON 文件路径
    Path metadataFile(CommandTaskManager.Task task) {
        Checks.isTrue(task.taskId() != null && TASK_ID_PATTERN.matcher(task.taskId()).matches(), "非法命令标识符");
        return sessionDirectory(task.sessionId()).resolve(task.taskId() + ".json");
    }

    Path logFile(CommandTaskManager.Task task) {
        return metadataFile(task).resolveSibling(task.taskId() + ".log");
    }

    /**
     * 原子写入任务元数据；Windows 杀软或短时锁冲突时自动退避重试，失败仅告警而不中断进程生命周期
     */
    void persist(CommandTaskManager.Task task) {
        Path target = metadataFile(task);
        IOException failure = null;
        for (int attempt = 0; attempt < PERSIST_MAX_ATTEMPTS; attempt++) {
            failure = tryWriteMetadata(target, task);
            if (failure == null) return;
            if (!(failure instanceof FileSystemException) || !sleepPersistRetry(attempt)) break;
        }
        log.warn("命令状态持久化失败，继续保持进程生命周期：{}（{}）", task.taskId(),
            failure == null ? "interrupted" : failure.toString());
    }

    // 原子替换写入 JSON 元数据，避免崩溃时留下半截文件
    private IOException tryWriteMetadata(Path target, CommandTaskManager.Task task) {
        try {
            FileTrees.writeAtomic(target, mapper.writeValueAsString(task));
            return null;
        } catch (IOException e) {
            return e;
        }
    }

    // 线性退避等待锁释放（25ms/50ms/75ms），被中断时立刻恢复中断标志并停止重试
    private static boolean sleepPersistRetry(int attempt) {
        if (attempt >= PERSIST_MAX_ATTEMPTS - 1) return true;
        try {
            Thread.sleep(PERSIST_RETRY_BASE_MILLIS * (attempt + 1));
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 启动时扫描持久化目录恢复任务；单条损坏记录仅跳过告警，绝不阻塞其它会话或服务启动
     */
    void recoverAll(Map<String, CommandTaskEntry> entries) {
        try {
            Files.createDirectories(storage);
            recoverAllSessions(entries);
            prune(entries, retainedLimit);
        } catch (IOException e) {
            throw new UncheckedIOException("恢复命令任务失败", e);
        }
    }

    private void recoverAllSessions(Map<String, CommandTaskEntry> entries) throws IOException {
        try (DirectoryStream<Path> sessions = Files.newDirectoryStream(storage)) {
            for (Path directory : sessions) {
                recoverSessionIfDirectory(directory, entries);
            }
        }
    }

    private void recoverSessionIfDirectory(Path directory, Map<String, CommandTaskEntry> entries) {
        if (!Files.isDirectory(directory) || Files.isSymbolicLink(directory)) return;
        recoverSessionDirectory(directory, entries);
    }

    /**
     * 淘汰最老的非活跃任务及其落盘文件，保留上限为 keep 条
     */
    void prune(Map<String, CommandTaskEntry> entries, int keep) {
        // 只挑已经结束的任务按开始时间从旧到新排队，运行中的任务绝不会被淘汰
        List<CommandTaskEntry> oldest = entries.values().stream()
            .filter(entry -> !CommandTaskStatus.active(entry.getTask().status()))
            .sorted(Comparator.comparing(entry -> entry.getTask().startedAt())).toList();

        // 逐条删掉磁盘上的元数据和日志文件，再从内存表移除，直到总数降回 keep 以内
        for (CommandTaskEntry entry : oldest) {
            if (entries.size() <= keep) {
                break;
            }
            try {
                Files.deleteIfExists(metadataFile(entry.getTask()));
                Files.deleteIfExists(logFile(entry.getTask()));
                entries.remove(entry.getTask().taskId(), entry);
            } catch (IOException e) {
                throw new UncheckedIOException("清理旧命令任务失败", e);
            }
        }
    }

    // 解析路径的真实规范路径，文件尚不存在时退回绝对归一化路径
    static Path canonical(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    // 复制任务记录并替换状态、PID、退出码、结束时间与原因，保持不可变快照风格
    static CommandTaskManager.Task withState(CommandTaskManager.Task previous, CommandTaskStatus status, Long pid,
        Integer exitCode, Instant finishedAt, String reason) {
        return new CommandTaskManager.Task(previous.taskId(), previous.sessionId(), previous.command(),
            previous.workdir(), status.name(), pid, exitCode, previous.startedAt(), finishedAt, previous.background(),
            previous.timeoutSeconds(), reason, previous.changeTracking());
    }

    // 扫描单个会话目录下的 cmd_*.json 记录并逐条容错恢复
    private void recoverSessionDirectory(Path directory, Map<String, CommandTaskEntry> entries) {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "cmd_*.json")) {
            for (Path file : files) {
                recoverTaskSafely(file, entries);
            }
        } catch (IOException e) {
            log.warn("无法读取会话命令目录 {}（{}）", directory, e.getClass().getSimpleName());
        }
    }

    private void recoverTaskSafely(Path file, Map<String, CommandTaskEntry> entries) {
        try {
            recoverTask(file, entries);
        } catch (IOException | RuntimeException e) {
            log.warn("跳过无法恢复的命令记录 {}（{}）", file, e.getClass().getSimpleName());
        }
    }

    // 校验并恢复单条任务元数据：核对文件位置与体积防篡改，活跃任务统一改标 INTERRUPTED
    private void recoverTask(Path file, Map<String, CommandTaskEntry> entries) throws IOException {
        Checks.isTrue(Files.size(file) <= MAX_METADATA_BYTES && !Files.isSymbolicLink(file),
            () -> new IOException("Invalid task metadata file"));
        CommandTaskManager.Task task = mapper.readValue(Files.readString(file), CommandTaskManager.Task.class);
        Checks.isTrue(
            task != null && task.startedAt() != null && task.command() != null && task.workdir() != null
                && WireEnum.parse(CommandTaskStatus.class, task.status()).isPresent()
                && file.equals(metadataFile(task)),
            () -> new IOException("Invalid task metadata"));
        Path.of(task.workdir());

        // 重启后原进程所有权失效：标为 INTERRUPTED 并保留旧 PID 供排查，绝不按旧 PID 发送信号
        if (CommandTaskStatus.active(task.status())) {
            task = withState(task, CommandTaskStatus.INTERRUPTED, task.pid(), null, Instant.now(),
                "服务重启，原进程所有权已失效；未按旧 PID 操作进程");
        }

        CommandTaskEntry entry = new CommandTaskEntry(task, List.of(), false);
        restoreLogMetrics(entry, logFile(task));
        persist(task);
        entries.put(task.taskId(), entry);
    }

    // 恢复历史日志文件的字节数和 Unicode 码点数，让重启后仍能按 offset 精确续读日志
    private void restoreLogMetrics(CommandTaskEntry entry, Path logPath) throws IOException {
        if (!Files.exists(logPath)) return;
        long logSize = Files.size(logPath);
        Checks.isTrue(logSize <= outputLimit && !Files.isSymbolicLink(logPath),
            () -> new IOException("Invalid task log"));
        entry.setLogBytes(logSize);
        long points = 0L;
        try (Reader reader = Files.newBufferedReader(logPath, StandardCharsets.UTF_8)) {
            while (CommandTaskLogStore.readCodePoint(reader) >= 0) {
                points++;
            }
        }
        entry.setLogPoints(points);
    }
}
