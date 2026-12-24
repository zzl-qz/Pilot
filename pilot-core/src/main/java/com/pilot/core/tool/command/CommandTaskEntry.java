package com.pilot.core.tool.command;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pilot.core.verify.VerifyReport;

import lombok.Getter;
import lombok.Setter;

/**
 * 单个受管命令任务的运行态上下文，持有进程引用、后代进程表、日志滚动状态与同步锁
 */
@Getter
@Setter
class CommandTaskEntry {

    /**
     * 被追踪的后代进程条目，记录启动时间以防系统 PID 复用导致误杀
     */
    @Getter
    static class TrackedProcess {
        private final ProcessHandle handle; // 后代进程句柄
        private final Instant start; // 后代进程启动时刻

        TrackedProcess(ProcessHandle handle, Instant start) {
            this.handle = handle;
            this.start = start;
        }

        // 既要确认进程仍在运行，又要核对启动时刻一致，防止操作系统复用了相同 PID 造成误判
        boolean isAlive() {
            return CommandTaskProcessTree.isProcessRunning(handle)
                && (start == null || handle.info().startInstant().map(start::equals).orElse(false));
        }
    }

    private final List<String> secrets; // 需在命令日志与错误信息中脱敏的敏感值
    private final Object logLock = new Object(); // 串行化日志读写与滚动刷新
    private final Object inputLock = new Object(); // 串行化标准输入的写入与关闭，避免交错
    private final Map<Long, TrackedProcess> descendants = new ConcurrentHashMap<>(); // 活跃后代进程表
    private final long startedNanos = System.nanoTime(); // 启动时刻纳秒基准
    private final AtomicBoolean completionNotified = new AtomicBoolean(false); // 保证终态完成通知只触发一次

    private volatile CommandTaskManager.Task task; // 最新已发布的不可变任务快照
    private volatile CommandTaskStatus stopStatus; // 已请求的终态原因分类
    private volatile VerifyReport testReport; // 关联构建命令的 Surefire 测试报告
    private volatile String stopReason; // 停止或终止说明
    private long stoppingAt; // 进入 STOPPING 状态的纳秒时间
    private long logBytes; // 当前日志文件占用的 UTF-8 字节数
    private long logPoints; // 当前日志包含的 Unicode 码点总数
    private volatile boolean logRolled; // 是否已切入滚动保留模式
    private String rolledHead = ""; // 滚动模式下保留的开头片段
    private String rolledMarker = ""; // 滚动截断提示分隔文案
    private long rolledTailBudget; // 滚动尾部允许的最大字节预算
    private long rolledTailBytes; // 当前滚动尾部缓冲区字节数
    private int rolledTailStart; // 滚动尾部逻辑起始偏移，用于延迟压缩
    private StringBuilder rolledTail; // 滚动尾部字符缓冲
    private long lastRolledFlushNanos; // 上次滚动落盘的纳秒时间
    private long lastOutputNanos; // 最近一次产生输出的纳秒时间
    private Process process; // 关联操作系统子进程
    private Future<?> reader; // 异步日志读取任务句柄
    private boolean stdinOpen; // 标准输入通道是否仍处于可写状态

    CommandTaskEntry(CommandTaskManager.Task task, List<String> secrets, boolean interactive) {
        this.task = task;
        this.secrets = secrets;
        this.stdinOpen = interactive;
    }

    // 累加日志字节数与码点数，并刷新最近一次产生输出的时间戳（供静默挂起检测用）
    void addLogUsage(long bytesDelta, long pointsDelta, long outputNanos) {
        this.logBytes += bytesDelta;
        this.logPoints += pointsDelta;
        this.lastOutputNanos = outputNanos;
    }

    void addRolledTailBytes(long delta) {
        this.rolledTailBytes += delta;
    }

    void advanceRolledTailStart(int charDelta, long byteDelta) {
        this.rolledTailStart += charDelta;
        this.rolledTailBytes -= byteDelta;
    }

    // CAS 抢占终态完成通知发送权，确保只回调一次
    boolean markCompletionNotified() {
        return completionNotified.compareAndSet(false, true);
    }

    // 返回最近活跃时刻（还没产生过任何输出时以启动时刻为准）
    long lastActivityNanos() {
        return lastOutputNanos > 0 ? lastOutputNanos : startedNanos;
    }
}
