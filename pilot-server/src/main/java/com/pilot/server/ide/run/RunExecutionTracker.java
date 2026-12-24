package com.pilot.server.ide.run;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.CommandTaskStatus;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 运行配置进程执行与活跃任务追踪器：负责子进程拉起、按会话维护活跃运行列表、调试端口占用查询、停止回滚与重启等待。
 */
@Slf4j
class RunExecutionTracker {

    private static final long RESTART_WAIT_MILLIS = 2_500L; // 重启时等待旧进程退出的最大时长
    private static final long RESTART_POLL_MILLIS = 40L; // 重启轮询间隔

    private final CommandTaskManager commands; // 受管命令任务管理器
    private final Map<String, CopyOnWriteArrayList<TrackedRun>> runsBySession =
        new ConcurrentHashMap<>(); // 会话 ID -> 活跃追踪记录列表

    RunExecutionTracker(CommandTaskManager commands) {
        this.commands = Checks.isNotNull(commands, "commands 不能为空");
    }

    /** 拉起单个已准备好的运行计划并登记到会话活跃列表。 */
    RunConfigurationService.ActiveRun start(String sessionId, RunLaunchPlanner.PreparedLaunch prepared) {
        ProcessBuilder builder =
            new ProcessBuilder(RunLaunchPlanner.shellCommand(prepared.getCommand(), HostOs.isWindows()));
        builder.directory(prepared.getWorkdir().toFile());
        try {
            RunLaunchPlanner.prepareEnvironment(builder.environment(), prepared.getConfig().env());
        } catch (IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage());
        }

        // 只有后台确实创建了任务，才把它列进运行列表。
        CommandTaskManager.Task task;
        try {
            task = commands.start(sessionId, prepared.getCommand(), builder, true, 0L, null, true);
        } catch (IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage());
        } catch (IllegalStateException error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, error.getMessage());
        }

        // 保存组合 ID 和实际任务 ID，之后无论停整组还是停单项都能找到进程。
        TrackedRun tracked = new TrackedRun(prepared.getConfig().id(), prepared.getParentCompoundId(), task.taskId(),
            prepared.getMode(), prepared.getDebugPort(), prepared.getDebugKind(), task.startedAt());
        runsBySession.computeIfAbsent(sessionId, key -> new CopyOnWriteArrayList<>()).add(tracked);
        log.info("已启动运行配置 id={}, mode={}, taskId={}, debugKind={}", prepared.getConfig().id(), prepared.getMode(),
            task.taskId(), prepared.getDebugKind());
        return toActiveRun(tracked, task);
    }

    /** 收集指定会话当前所有仍在运行的任务，并顺带清理已退出记录。 */
    List<RunConfigurationService.ActiveRun> activeRuns(String sessionId) {
        CopyOnWriteArrayList<TrackedRun> trackedList = runsBySession.get(sessionId);
        if (trackedList == null || trackedList.isEmpty()) {
            return List.of();
        }
        List<RunConfigurationService.ActiveRun> active = new ArrayList<>();
        List<TrackedRun> stale = new ArrayList<>();
        // 进程可能自己退出，展示前以后台最新状态为准，顺便收走过期记录。
        for (TrackedRun tracked : trackedList) {
            CommandTaskManager.Task task = commands.get(sessionId, tracked.getTaskId());
            if (task == null || !CommandTaskStatus.active(task.status())) {
                stale.add(tracked);
            } else {
                active.add(toActiveRun(tracked, task));
            }
        }
        pruneStale(sessionId, trackedList, stale);
        return List.copyOf(active);
    }

    /** 汇总全部会话中活跃调试任务正在占用的端口号，并清理已退出记录。 */
    Set<Integer> activeDebugPorts() {
        Set<Integer> ports = new HashSet<>();
        for (Map.Entry<String, CopyOnWriteArrayList<TrackedRun>> entry : runsBySession.entrySet()) {
            collectSessionDebugPorts(entry.getKey(), entry.getValue(), ports);
        }
        return ports;
    }

    /** 只把还在运行的任务端口算作占用，避免重启后一直挑不到原端口。 */
    private void collectSessionDebugPorts(String sessionId, CopyOnWriteArrayList<TrackedRun> list, Set<Integer> ports) {
        List<TrackedRun> stale = new ArrayList<>();
        for (TrackedRun run : list) {
            CommandTaskManager.Task task = commands.get(sessionId, run.getTaskId());
            if (task == null || !CommandTaskStatus.active(task.status())) {
                stale.add(run);
            } else if (run.getDebugPort() != null) {
                ports.add(run.getDebugPort());
            }
        }
        pruneStale(sessionId, list, stale);
    }

    /** 停止匹配目标配置 ID（或其父级复合配置 ID）的全部活跃运行任务。 */
    List<RunConfigurationService.ActiveRun> stop(String sessionId, String targetId) {
        CopyOnWriteArrayList<TrackedRun> trackedList = runsBySession.get(sessionId);
        if (trackedList == null || trackedList.isEmpty()) {
            return List.of();
        }
        List<RunConfigurationService.ActiveRun> stopped = new ArrayList<>();
        List<TrackedRun> stale = new ArrayList<>();
        for (TrackedRun tracked : trackedList) {
            CommandTaskManager.Task current = commands.get(sessionId, tracked.getTaskId());
            if (current == null || !CommandTaskStatus.active(current.status())) {
                stale.add(tracked);
                continue;
            }
            // 传组合 ID 就停整组，传子配置 ID 则只停匹配的子项。
            if (!targetId.equals(tracked.getConfigId()) && !targetId.equals(tracked.getParentCompoundId())) {
                continue;
            }
            CommandTaskManager.Task result = commands.stop(sessionId, tracked.getTaskId());
            if (result != null) {
                stopped.add(toActiveRun(tracked, result));
            }
        }
        pruneStale(sessionId, trackedList, stale);
        return List.copyOf(stopped);
    }

    /** 复合配置部分启动失败时，尽力停止已经拉起的前置任务。 */
    void rollback(String sessionId, List<RunConfigurationService.ActiveRun> started) {
        for (RunConfigurationService.ActiveRun run : started) {
            commands.stop(sessionId, run.taskId());
        }
    }

    /** 重启前有界等待刚刚发出停止指令的任务退出，降低端口残留冲突概率。 */
    void awaitStopped(String sessionId, List<RunConfigurationService.ActiveRun> stoppedRuns) {
        if (stoppedRuns.isEmpty()) {
            return;
        }
        // 多个进程共用一次重启的等待时间，不能给每个子项都等一遍超时。
        long deadline = System.nanoTime() + RESTART_WAIT_MILLIS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            boolean anyAlive = stoppedRuns.stream().map(run -> commands.get(sessionId, run.taskId()))
                .anyMatch(task -> task != null && CommandTaskStatus.active(task.status()));
            if (!anyAlive) {
                return;
            }
            try {
                Thread.sleep(RESTART_POLL_MILLIS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "重启等待进程停止被中断");
            }
        }
    }

    /** 清完最后一条记录时，再看一眼有没有新任务刚好加进来。 */
    private void pruneStale(String sessionId, CopyOnWriteArrayList<TrackedRun> list, List<TrackedRun> stale) {
        if (!stale.isEmpty()) {
            list.removeAll(stale);
        }
        if (list.isEmpty()) {
            runsBySession.compute(sessionId, (key, current) -> current == null || current.isEmpty() ? null : current);
        }
    }

    private static RunConfigurationService.ActiveRun toActiveRun(TrackedRun tracked, CommandTaskManager.Task task) {
        return new RunConfigurationService.ActiveRun(tracked.getConfigId(), tracked.getTaskId(), tracked.getMode(),
            tracked.getDebugPort(), tracked.getDebugKind(), task.status(), task.startedAt());
    }

    @Getter
    private static class TrackedRun {
        private final String configId; // 实际执行的叶子运行配置 ID
        private final String parentCompoundId; // 所属复合配置 ID（独立运行时为 null）
        private final String taskId; // CommandTaskManager 分配的任务 ID
        private final String mode; // 启动模式（run / debug）
        private final Integer debugPort; // 占用的调试端口
        private final String debugKind; // 调试协议类型
        private final Instant startedAt; // 启动时间

        TrackedRun(String configId, String parentCompoundId, String taskId, String mode, Integer debugPort,
            String debugKind, Instant startedAt) {
            this.configId = configId;
            this.parentCompoundId = parentCompoundId;
            this.taskId = taskId;
            this.mode = mode;
            this.debugPort = debugPort;
            this.debugKind = debugKind;
            this.startedAt = startedAt;
        }
    }
}
