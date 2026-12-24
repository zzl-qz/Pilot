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
 * 用户发来的消息有两种去处。补充要求交给当前任务，排队消息等上一轮结束再启动。
 * 如果目录正被其他会话占用，先保留队首消息，等对方释放后再试。
 */
@Slf4j
class AgentRunServiceQueueCoordinator {

    private final AgentRunServiceState state; // 核对会话队列、当前任务和工作区占用情况
    private final AgentRunServiceEvents events; // 告诉用户排队消息启动失败，原消息还保留着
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

    /** 把用户刚补充的话交给正在跑的这一轮，不能误发给队列里的下一轮。 */
    boolean steer(String sessionId, String expectedRunId, String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return state.getSessionQueue().withLock(sessionId, () -> {
            // 拿到锁时运行可能已经换了，和用户发送时看到的编号再对一次。
            String runId = state.getRegistry().activeRun(sessionId).orElse(null);
            if (runId == null || !runId.equals(expectedRunId)) {
                return false;
            }
            RunHandle handle = state.getRuns().get(runId);
            if (handle == null || !handle.accepting || handle.cancelled.get()) {
                return false;
            }
            // 先记到任务要求里，再叫醒等待中的工具，让模型读到新的指示。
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

    /** 把一条排队消息改成当前轮的补充，附件和图片位置也要跟过去。 */
    boolean steerQueued(String sessionId, String expectedRunId, int index, String revision) {
        return state.getSessionQueue().withQueue(sessionId, queue -> {
            String runId = state.getRegistry().activeRun(sessionId).orElse(null);
            RunHandle handle = runId == null ? null : state.getRuns().get(runId);
            // 同一个下标现在可能是另一条消息，队列版本也得对得上。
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
            // 两边的变更一起保存，写成功了再更新内存，免得消息丢失或重复执行。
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

    /** 和补充消息共用一把锁，确认没有新要求后才关掉入口。 */
    boolean claimCompletion(String sessionId, RunHandle handle) {
        return state.getSessionQueue().withLock(sessionId, () -> {
            if (handle.cancelled.get() || state.getSessionQueue().hasSteering(sessionId)) {
                return false;
            }
            handle.accepting = false;
            return true;
        });
    }

    /** 排到下一轮的消息可以只带附件，不能只按文字判空。 */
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

    /** 只改文字时保留原来的附件和要求，用户明确传空要求才清除。 */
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

    /** 一次申请这次任务会用到的所有目录，没抢到就不启动。 */
    Optional<String> claimRun(String sessionId, String mode, boolean collaborative) {
        boolean readOnly = "plan".equalsIgnoreCase(mode);
        return state.getSessionQueue().withLock(sessionId, () -> {
            String runId = "run_" + UUID.randomUUID();
            return state.getRegistry().claim(runId, sessionId, state.sessionWorkspaces(sessionId), readOnly,
                collaborative) ? Optional.of(runId) : Optional.empty();
        });
    }

    /** 找到占用目录的操作或会话，界面才能说清楚为什么现在不能写。 */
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
        // 所有项目目录都要查冲突，界面提供的 Git 选项则看主目录。
        Path primary = workspaces.isEmpty() ? state.sessionWorkspace(sessionId) : workspaces.getFirst();
        boolean gitRepo = AgentRunServiceState.hasGitMetadata(primary);
        String message;
        // 回退和切分支也会占住目录，这时没有另一个会话可去协商。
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

    /** 仅当别的会话仍占着工作区时才把消息放进等待队列。 */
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
            if (state.getRegistry().writeOccupier(state.sessionWorkspaces(sessionId), sessionId).isPresent()) {
                return true;
            }
            drainQueue(sessionId, queue);
            if (queue.isEmpty()) state.getWorkspaceWaiters().remove(sessionId);
            return true;
        });
    }

    /** 释放目录时只唤醒也在等这些目录的会话。 */
    void wakeWaitingWorkspaceSessions(String finishedSessionId, List<Path> releasedWorkspaces) {
        if (state.getWorkspaceWaiters().isEmpty()) {
            return;
        }
        // 唤醒过程中等待名单可能缩短，遍历前先拷一份。
        for (String waiterId : List.copyOf(state.getWorkspaceWaiters())) {
            if (waiterId.equals(finishedSessionId)) {
                continue;
            }
            // 不知道释放了哪些目录时不能漏掉等待者，让各自再检查一次。
            List<Path> waiterWorkspaces = state.sessionWorkspaces(waiterId);
            if (releasedWorkspaces != null && !releasedWorkspaces.isEmpty()
                && !RunRegistry.pathsOverlap(releasedWorkspaces, waiterWorkspaces)) {
                continue;
            }
            wakeWaiterSession(waiterId);
        }
    }

    /** 拿到等待会话自己的锁后，重新确认它还要不要启动。 */
    private void wakeWaiterSession(String waiterId) {
        state.getSessionQueue().runWithQueue(waiterId, waiterQueue -> {
            if (waiterQueue.isEmpty()) {
                state.getWorkspaceWaiters().remove(waiterId);
                return;
            }
            // 用户可能已经暂停队列，或者刚刚手动开了另一轮。
            if (state.getRegistry().activeRun(waiterId).isPresent() || state.getSessionQueue().held(waiterId)) {
                return;
            }
            try {
                drainQueue(waiterId, waiterQueue);
                if (waiterQueue.isEmpty()) state.getWorkspaceWaiters().remove(waiterId);
            } catch (RuntimeException e) {
                log.error("唤醒等待工作区的会话 {} 失败，队列已保留", waiterId, e);
            }
        });
    }

    /** 后台命令不一定有对应的运行记录，拿锁前后都要单独查。 */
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

    /** 工作区不能用时，尽量告诉用户是哪条命令或哪次运行占着。 */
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

    /** 恢复队列只表示允许继续，当前任务没结束就先不取下一条。 */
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

    /** 按实际挡住下一条消息的原因提示用户。 */
    String queueWaitingReason(String sessionId) {
        if (state.getSessionQueue().held(sessionId)) {
            return "队列已暂停，恢复后才会开始下一条";
        }
        if (state.getRegistry().activeRun(sessionId).isPresent()) {
            return "等待本轮结束";
        }
        // 当前没在跑任务，也可能是别的会话还在改同一个项目。
        Optional<WorkspaceConflict> conflict = workspaceWriteConflict(sessionId);
        if (conflict.isPresent() && !queued(sessionId).isEmpty()) {
            String owner = conflict.get().occupantSessionTitle();
            return owner.isBlank() ? "等待工作区空闲" : "等待工作区空闲（当前被「" + owner + "」占用）";
        }
        // 目录空闲也要等上一轮完成验收，不能直接切换目标。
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
        // 先看队首，抢不到运行权时让消息留在原位。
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
        // 确认已经交给工作线程，再从队列移除。
        queue.pollFirst();
        state.getSessionQueue().persist(sessionId, queue);
    }

    /** 只有当前运行已退出、上一项任务也确认完成，才轮到下一条。 */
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
