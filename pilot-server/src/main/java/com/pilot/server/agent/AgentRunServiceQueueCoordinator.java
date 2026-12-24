package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Message;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.kit.util.Checks;
import com.pilot.server.agent.AgentRunService.LaunchOptions;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunStarter.QueueRequirements;
import com.pilot.server.run.RunStarter.QueuedMessage;
import com.pilot.server.run.RunStarter.WorkspaceConflict;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;

import lombok.extern.slf4j.Slf4j;

/**
 * 会话队列与工作区占用协调器：负责实时纠偏、排队消息增删改移、工作区写冲突排队唤醒与 FIFO 交接启动。
 */
@Slf4j
class AgentRunServiceQueueCoordinator {

    private final AgentRunServiceState state; // 共享运行态与依赖容器
    private final AgentRunServiceEvents events; // 运行事件发布协作者
    private AgentRunServiceState.RunLauncher launcher; // 启动下一轮运行的回调

    AgentRunServiceQueueCoordinator(AgentRunServiceState state, AgentRunServiceEvents events) {
        this.state = Checks.isNotNull(state, "state 不能为空");
        this.events = Checks.isNotNull(events, "events 不能为空");
    }

    void bindLauncher(AgentRunServiceState.RunLauncher launcher) {
        this.launcher = Checks.isNotNull(launcher, "launcher 不能为空");
    }

    boolean steer(String sessionId, String text) {
        return steer(sessionId, state.getRegistry().activeRun(sessionId).orElse(null), text);
    }

    boolean steer(String sessionId, String expectedRunId, String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return state.getSessionQueue().withLock(sessionId, () -> {
            String runId = state.getRegistry().activeRun(sessionId).orElse(null);
            if (runId == null || !runId.equals(expectedRunId)) {
                return false;
            }
            RunHandle handle = state.getRuns().get(runId);
            if (handle == null || !handle.accepting || handle.cancelled.get()) {
                return false;
            }
            state.getTaskControls().correct(sessionId, text.strip());
            state.getSessionQueue().appendSteering(sessionId,
                QueuedMessageCodec.encode(new QueuedMessage(text.strip(), List.of(), List.of())));
            state.releaseWaiters(handle, null);
            return true;
        });
    }

    void discardSteering(String sessionId) {
        state.getSessionQueue().clearSteering(sessionId);
    }

    boolean steerQueued(String sessionId, String expectedRunId, int index, String revision) {
        return state.getSessionQueue().withQueue(sessionId, queue -> {
            String runId = state.getRegistry().activeRun(sessionId).orElse(null);
            RunHandle handle = runId == null ? null : state.getRuns().get(runId);
            if (runId == null || !runId.equals(expectedRunId) || handle == null || !handle.accepting
                || handle.cancelled.get() || index < 0 || index >= queue.size()
                || !RunStarter.queueRevision(queuedMessages(sessionId)).equals(revision)) {
                return false;
            }
            ArrayList<String> remaining = new ArrayList<>(queue);
            String raw = remaining.remove(index);
            QueuedMessage item = QueuedMessageCodec.decode(raw);
            ArrayList<String> pending = new ArrayList<>(state.getSessionQueue().steering(sessionId));
            pending.add(raw);
            state.getSessionQueue().saveAll(sessionId, remaining, pending);
            queue.clear();
            queue.addAll(remaining);
            state.getTaskControls().correct(sessionId, item.content().isBlank() ? "请参考补充的图片" : item.content());
            state.releaseWaiters(handle, null);
            return true;
        });
    }

    Message pollSteering(String sessionId) {
        String raw = state.getSessionQueue().pollSteeringRaw(sessionId);
        if (raw == null) {
            return null;
        }
        QueuedMessage item = QueuedMessageCodec.decode(raw);
        return Message.user(item.content(), item.attachments(), item.imagePositions());
    }

    boolean claimCompletion(String sessionId, RunHandle handle) {
        return state.getSessionQueue().withLock(sessionId, () -> {
            if (handle.cancelled.get() || state.getSessionQueue().hasSteering(sessionId)) {
                return false;
            }
            handle.accepting = false;
            return true;
        });
    }

    boolean followup(String sessionId, QueuedMessage message) {
        if (message.content().isBlank() && message.attachments().isEmpty()) {
            return false;
        }
        String encoded = QueuedMessageCodec.encode(message.withContent(message.content().strip()));
        // 与运行结束后的队列交接共用同一把队列锁，避免检查完活动运行后才入队导致消息无人接走
        return state.getSessionQueue().enqueue(sessionId, encoded);
    }

    List<String> queued(String sessionId) {
        return state.getSessionQueue().contents(sessionId);
    }

    List<QueuedMessage> queuedMessages(String sessionId) {
        return state.getSessionQueue().messages(sessionId);
    }

    boolean editQueued(String sessionId, int index, String text, QueueRequirements requirements, String revision) {
        return state.getSessionQueue().update(sessionId, revision, items -> {
            if (text == null || text.isBlank() || index < 0 || index >= items.size()) {
                return false;
            }
            // 只改文字与要求，图片附件跟着这条消息走；requirements 为 null 表示保留原要求
            QueuedMessage current = QueuedMessageCodec.decode(items.get(index));
            QueuedMessage next = current.withContent(text.strip());
            if (requirements != null) {
                next = next.withRequirements(requirements.empty() ? null : requirements);
            }
            items.set(index, QueuedMessageCodec.encode(next));
            return true;
        });
    }

    boolean moveQueued(String sessionId, int from, int to, String revision) {
        return state.getSessionQueue().update(sessionId, revision, items -> {
            if (from < 0 || from >= items.size() || to < 0 || to >= items.size() || from == to) {
                return false;
            }
            items.add(to, items.remove(from));
            return true;
        });
    }

    boolean removeQueued(String sessionId, int index, String revision) {
        return state.getSessionQueue().update(sessionId, revision, items -> {
            if (index < 0 || index >= items.size()) {
                return false;
            }
            items.remove(index);
            return true;
        });
    }

    Optional<String> claimRun(String sessionId, String mode, boolean collaborative) {
        boolean readOnly = "plan".equalsIgnoreCase(mode);
        return state.getSessionQueue().withLock(sessionId, () -> {
            String runId = "run_" + UUID.randomUUID();
            return state.getRegistry().claim(runId, sessionId, state.sessionWorkspaces(sessionId), readOnly,
                collaborative) ? Optional.of(runId) : Optional.empty();
        });
    }

    Optional<WorkspaceConflict> workspaceWriteConflict(String sessionId) {
        List<Path> workspaces = state.sessionWorkspaces(sessionId);
        Optional<RunRegistry.Occupant> found = state.getRegistry().writeOccupier(workspaces, sessionId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        RunRegistry.Occupant occupant = found.get();
        String occupantId = occupant.sessionId() == null ? "" : occupant.sessionId();
        String title =
            occupantId.isBlank() ? "" : state.getSessions().find(occupantId).map(Session::title).orElse(occupantId);
        Path primary = workspaces.isEmpty() ? state.sessionWorkspace(sessionId) : workspaces.getFirst();
        boolean gitRepo = AgentRunServiceState.hasGitMetadata(primary);
        String message;
        if (occupant.operation()) {
            message = "工作区正在执行回退、切换分支或 Git 写操作，暂不能同时修改同一目录";
        } else if (!title.isBlank()) {
            message = "工作区正被会话「" + title + "」写入，不能同时修改同一目录";
        } else {
            message = "工作区正被其他会话写入，不能同时修改同一目录";
        }
        return Optional.of(new WorkspaceConflict(WorkspaceConflict.CODE, occupantId, title, occupant.runId(),
            primary.toString(), gitRepo, occupant.operation(), message));
    }

    boolean enqueueWaitingForWorkspace(String sessionId, QueuedMessage message) {
        if (message.content().isBlank() && message.attachments().isEmpty()) {
            return false;
        }
        String encoded = QueuedMessageCodec.encode(message.withContent(message.content().strip()));
        return state.getSessionQueue().withQueue(sessionId, queue -> {
            if (state.getRegistry().activeRun(sessionId).isPresent()) {
                return false;
            }
            if (state.getRegistry().writeOccupier(state.sessionWorkspaces(sessionId), sessionId).isEmpty()) {
                return false;
            }
            queue.offer(encoded);
            state.getSessionQueue().persist(sessionId, queue);
            state.getWorkspaceWaiters().add(sessionId);
            // 双重检查：若入队瞬间对方刚好释放锁，立刻拉起避免漏唤醒
            if (state.getRegistry().writeOccupier(state.sessionWorkspaces(sessionId), sessionId).isEmpty()) {
                drainQueue(sessionId, queue);
                if (queue.isEmpty()) {
                    state.getWorkspaceWaiters().remove(sessionId);
                }
            }
            return true;
        });
    }

    void wakeWaitingWorkspaceSessions(String finishedSessionId, List<Path> releasedWorkspaces) {
        if (state.getWorkspaceWaiters().isEmpty()) {
            return;
        }
        for (String waiterId : List.copyOf(state.getWorkspaceWaiters())) {
            if (waiterId.equals(finishedSessionId)) {
                continue;
            }
            List<Path> waiterWorkspaces = state.sessionWorkspaces(waiterId);
            if (releasedWorkspaces != null && !releasedWorkspaces.isEmpty()
                && !RunRegistry.pathsOverlap(releasedWorkspaces, waiterWorkspaces)) {
                continue;
            }
            state.getSessionQueue().runWithQueue(waiterId, waiterQueue -> {
                if (waiterQueue.isEmpty()) {
                    state.getWorkspaceWaiters().remove(waiterId);
                    return;
                }
                if (state.getRegistry().activeRun(waiterId).isPresent() || state.getSessionQueue().held(waiterId)) {
                    return;
                }
                try {
                    drainQueue(waiterId, waiterQueue);
                    if (waiterQueue.isEmpty()) {
                        state.getWorkspaceWaiters().remove(waiterId);
                    }
                } catch (RuntimeException e) {
                    log.error("唤醒等待工作区的会话 {} 失败，队列已保留", waiterId, e);
                }
            });
        }
    }

    boolean lockWorkspace(String operationId, Path workspace) {
        CommandTaskManager commandTasks = state.getCommandTasks();
        if ((commandTasks != null && commandTasks.hasRunningInWorkspace(workspace))
            || !state.getRegistry().lockWorkspace(operationId, workspace)) {
            return false;
        }
        if (commandTasks != null && commandTasks.hasRunningInWorkspace(workspace)) {
            state.getRegistry().unregister(operationId);
            return false;
        }
        return true;
    }

    Optional<String> workspaceOccupant(Path workspace) {
        CommandTaskManager commandTasks = state.getCommandTasks();
        List<CommandTaskManager.Task> commands =
            commandTasks == null ? List.of() : commandTasks.runningInWorkspace(workspace);
        if (!commands.isEmpty()) {
            String owners = commands.stream().map(task -> task.taskId() + "（会话 " + task.sessionId() + "）")
                .collect(Collectors.joining("、"));
            return Optional.of("后台命令 " + owners);
        }
        return state.getRegistry().occupier(workspace)
            .map(occupant -> "会话 " + occupant.sessionId() + " 的运行 " + occupant.runId());
    }

    void abandon(String runId) {
        state.getRegistry().unregister(runId);
        wakeWaitingWorkspaceSessions(null, List.of());
    }

    boolean queueHeld(String sessionId) {
        return state.getSessionQueue().held(sessionId);
    }

    boolean setQueueHeld(String sessionId, boolean held) {
        return state.getSessionQueue().withQueue(sessionId, queue -> {
            if (state.getSessionQueue().held(sessionId) == held) {
                return true;
            }
            state.getSessionQueue().setHeld(sessionId, held);
            if (!held) {
                // 空闲且验收已满足时启动队首一次；运行中则等它结束由 drainQueue 接手
                drainQueueIfIdle(sessionId, queue, "恢复队列后启动队首失败，队列已保留：{}");
            }
            return true;
        });
    }

    String queueWaitingReason(String sessionId) {
        if (state.getSessionQueue().held(sessionId)) {
            return "队列已暂停，恢复后才会开始下一条";
        }
        if (state.getRegistry().activeRun(sessionId).isPresent()) {
            return "等待本轮结束";
        }
        Optional<WorkspaceConflict> conflict = workspaceWriteConflict(sessionId);
        if (conflict.isPresent() && !queued(sessionId).isEmpty()) {
            String owner = conflict.get().occupantSessionTitle();
            return owner.isBlank() ? "等待工作区空闲" : "等待工作区空闲（当前被「" + owner + "」占用）";
        }
        TaskControlService.TaskContract task = state.getTaskControls().load(sessionId);
        if (task == null || !TaskControlStatus.COMPLETED.is(task.status())) {
            return "等待验收";
        }
        return "";
    }

    void requirementsUpdated(String sessionId) {
        state.getSessionQueue().runWithQueue(sessionId,
            queue -> drainQueueIfIdle(sessionId, queue, "验收后的排队消息启动失败，队列已保留：{}"));
    }

    // 当前任务完整结束后，在队列锁内按严格 FIFO 顺序启动队首下一条；失败或暂停时不消费
    void drainQueue(String sessionId, Deque<String> queue) {
        if (state.getSessionQueue().held(sessionId) || queue.isEmpty()) {
            return;
        }
        QueuedMessage next = QueuedMessageCodec.decode(queue.peekFirst());
        String runId = claimRun(sessionId, next.mode(), false).orElse(null);
        if (runId == null) {
            if (workspaceWriteConflict(sessionId).isPresent()) {
                state.getWorkspaceWaiters().add(sessionId);
            }
            return;
        }
        try {
            state.getSessions().publish(sessionId, runId,
                new RunStarted(next.content(), next.attachments(), next.imagePositions()));
            TaskControlService.Requirements requirements =
                next.requirements() == null ? null : next.requirements().toRequirements();
            AgentRunServiceState.RunLauncher activeLauncher = Checks.isNotNull(launcher, "launcher 尚未绑定");
            activeLauncher.launch(sessionId, runId, next.content(), next.attachments(), next.imagePositions(),
                requirements, LaunchOptions.begin().skill(next.skill()).planMode("plan".equalsIgnoreCase(next.mode()))
                    .reasoningEffort(next.reasoningEffort()).modelProfileId(next.modelProfileId()).boost(next.boost()));
        } catch (RuntimeException e) {
            state.getRegistry().unregister(runId);
            events.publish(sessionId, runId, new RunFailed(RunFailureCode.QUEUE_START_FAILED, "排队消息启动失败，消息已保留", false));
            throw e;
        }
        queue.pollFirst();
        state.getSessionQueue().persist(sessionId, queue);
    }

    private void drainQueueIfIdle(String sessionId, Deque<String> queue, String failureLog) {
        if (state.getRegistry().activeRun(sessionId).isPresent()) {
            return;
        }
        TaskControlService.TaskContract task = state.getTaskControls().load(sessionId);
        if (task == null || !TaskControlStatus.COMPLETED.is(task.status())) {
            return;
        }
        try {
            drainQueue(sessionId, queue);
        } catch (RuntimeException e) {
            log.error(failureLog, sessionId, e);
        }
    }
}
