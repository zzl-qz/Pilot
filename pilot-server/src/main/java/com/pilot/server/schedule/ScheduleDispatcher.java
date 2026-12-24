package com.pilot.server.schedule;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.pilot.core.session.SessionService;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunSubmissionService;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;

/**
 * 定时任务调度执行状态机：负责扫描推进、崩溃恢复、立即运行、运行认领投递、状态迁移与等待唤醒。
 */
class ScheduleDispatcher {

    // 进入这些状态时，将调用历史中仍为 RUNNING 的记录同步收尾
    private static final Set<ScheduleState> ENDS_INVOCATION = Set.of(ScheduleState.COMPLETED, ScheduleState.CANCELLED,
        ScheduleState.PAUSED, ScheduleState.NEEDS_ATTENTION, ScheduleState.WAITING);

    // 只有尚未运行、已暂停或等待中的计划允许改时间、改配置或立即触发
    private static final Set<ScheduleState> RESCHEDULABLE =
        Set.of(ScheduleState.SCHEDULED, ScheduleState.PAUSED, ScheduleState.WAITING);

    private final ScheduleRepository repository; // 定时任务持久化仓储
    private final SessionService sessions; // 会话与事件查询服务
    private final RunStarter runs; // 运行器认领、启动与停止接口
    private final TaskControlService tasks; // 任务契约读取与状态写入服务
    private final Clock clock; // 调度时钟
    private final ScheduleWorkspaces workspaces; // 隔离工作区健康检查协作者

    ScheduleDispatcher(ScheduleRepository repository, SessionService sessions, RunStarter runs,
        TaskControlService tasks, Clock clock, ScheduleWorkspaces workspaces) {
        this.repository = Checks.isNotNull(repository, "repository 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runs = Checks.isNotNull(runs, "runs 不能为空");
        this.tasks = Checks.isNotNull(tasks, "tasks 不能为空");
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
        this.workspaces = Checks.isNotNull(workspaces, "workspaces 不能为空");
    }

    Optional<ScheduleState> parseReschedulable(ScheduledTask job) {
        return WireEnum.parse(ScheduleState.class, job.state()).filter(RESCHEDULABLE::contains);
    }

    ScheduledTask getRequired(String id) {
        return repository.find(id).orElseThrow(() -> new IllegalArgumentException("定时任务不存在"));
    }

    /** 立即触发待执行、暂停或等待中的一次性任务，已派发或运行中保持幂等。 */
    ScheduledTask runNow(ScheduledTask job) {
        if (ScheduleState.dispatched(job.state())) {
            return job;
        }
        Checks.isTrue(!ScheduleState.terminal(job.state()), () -> new IllegalStateException("任务已结束，不能立即运行"));
        var state = parseReschedulable(job);
        Checks.isTrue(state.isPresent(), () -> new IllegalStateException("当前状态不支持立即运行"));

        // 提前执行也要检查目录和会话，不能抢占正在跑的步骤。
        Instant now = clock.instant();
        String envError = checkRunnableEnvironment(job, now);
        Checks.isTrue(envError == null, () -> new IllegalStateException(envError));
        Checks.isTrue(runs.activeRun(job.sessionId()).isEmpty(),
            () -> new IllegalStateException("当前执行对话已有运行中的步骤，请稍后重试"));
        if (ScheduleState.PAUSED.is(job.state())) {
            clearPausedContract(job);
        }

        var task = tasks.load(job.sessionId());
        String dispatchError = checkDispatchable(job, task, isOwnedTask(job, task));
        Checks.isTrue(dispatchError == null, () -> new IllegalStateException(dispatchError));

        // 未来的任务提前到现在，已到期的仍记原来的时间。
        Instant effectiveRunAt = job.runAt().isAfter(now) ? now : job.runAt();
        boolean dispatched = dispatchTask(job, now, effectiveRunAt);
        var latest = getRequired(job.id());
        if (!dispatched && !ScheduleState.dispatched(latest.state())) {
            throw new IllegalStateException("任务状态已变化，请刷新后重试");
        }
        return latest;
    }

    /** 每次轮询都先看执行环境，已派发的任务要检查上次执行到了哪。 */
    void advance(ScheduledTask job) {
        if (ScheduleState.terminal(job.state()) || ScheduleState.PAUSED.is(job.state())) {
            return;
        }
        Instant now = clock.instant();
        if (checkRunnableEnvironment(job, now) != null || runs.activeRun(job.sessionId()).isPresent()) {
            return;
        }
        var task = tasks.load(job.sessionId());
        boolean owned = isOwnedTask(job, task);
        // 已派发却找不到活跃运行，可能是服务重启了，先恢复再考虑新一轮。
        if (ScheduleState.dispatched(job.state())) {
            recoverDispatchedTask(job, task, owned, now);
            return;
        }
        advanceDueTask(job, task, owned, now);
    }

    /** 只解除这份计划留下的暂停状态，不能碰同一会话后来接手的新任务。 */
    void clearPausedContract(ScheduledTask job) {
        var task = tasks.load(job.sessionId());
        if (task != null && Objects.equals(task.taskId(), job.taskId()) && TaskControlStatus.PAUSED.is(task.status())) {
            tasks.status(job.sessionId(), TaskControlStatus.INTERRUPTED);
        }
    }

    Optional<String> ownedActive(ScheduledTask job) {
        var task = tasks.load(job.sessionId());
        return isOwnedTask(job, task) && (job.taskId() == null || job.taskId().equals(task.taskId()))
            ? runs.activeRun(job.sessionId()) : Optional.empty();
    }

    /** 分开记这次唤醒何时结束和整条计划何时结束。 */
    void transition(ScheduledTask job, ScheduleState state, String message, Instant at) {
        var history = ENDS_INVOCATION.contains(state) ? finishHistory(job, state) : job.history();
        var next = job.change(state, job.taskId(), job.runId(), at, job.deadline(), job.attempts(), job.recoveries(),
            message, history);
        if (state.terminal()) {
            next = next.ended(clock.instant());
        }
        Checks.isTrue(repository.replace(job, next), () -> new IllegalStateException("任务状态已变化，请刷新后重试"));
    }

    /** 让正在执行的任务先停下，把下一次唤醒时间交给调度器。 */
    String waitUntil(String sessionId, Instant at, String reason) {
        var task = tasks.load(sessionId);
        Checks.isTrue(task != null && task.automation() != null && reason != null && !reason.isBlank(), "缺少任务或等待原因");
        var job = getRequired(task.automation().scheduleId());
        // 同一会话可能已经换过目标，不能让旧任务替新任务安排等待。
        Checks.isTrue(job.sessionId().equals(sessionId) && (job.taskId() == null || job.taskId().equals(task.taskId())),
            () -> new IllegalStateException("计划与当前任务不匹配"));
        Checks.isTrue(ScheduleState.dispatched(job.state()), () -> new IllegalStateException("计划已暂停或结束"));
        Checks.isTrue(
            !at.isBefore(clock.instant().plusSeconds(ScheduleLimits.MIN_WAIT_SECONDS))
                && (job.deadline() == null || at.isBefore(job.deadline())),
            "唤醒时间须在 " + ScheduleLimits.MIN_WAIT_SECONDS + " 秒以后且不超过总执行期限");
        // 先把唤醒时间和等待原因存好，确认计划没变才让当前任务进入等待。
        var next = job.change(ScheduleState.WAITING, task.taskId(), job.runId(), at, job.deadline(), job.attempts(),
            job.recoveries(), reason, finishHistory(job, ScheduleState.WAITING));
        Checks.isTrue(repository.replace(job, next), () -> new IllegalStateException("计划已变化"));
        tasks.status(sessionId, TaskControlStatus.WAITING);
        return "已保存，将在 " + at + " 唤醒。停止本轮执行。";
    }

    /** 检查还有没有可以安全继续的会话和目录，条件变了就给计划留下具体原因。 */
    private String checkRunnableEnvironment(ScheduledTask job, Instant now) {
        if (sessions.find(job.sessionId()).isEmpty()) {
            transition(job, ScheduleState.CANCELLED, "目标对话已删除", job.runAt());
            return "目标对话已删除";
        }
        // 隔离目录失效时不能悄悄回到原目录继续改文件。
        if (workspaces.isBroken(job)) {
            transition(job, ScheduleState.NEEDS_ATTENTION, "独立工作区已移动或缺失，未切回原目录执行", job.runAt());
            return "独立工作区已移动或缺失，未切回原目录执行";
        }
        // 总时限跨多次唤醒计算，到点只暂停属于这条计划的运行。
        if (job.deadline() != null && !now.isBefore(job.deadline())) {
            String message = "已达 " + ScheduleLimits.TOTAL_EXECUTION_LIMIT.toHours() + " 小时总执行时限，进度已保存";
            transition(job, ScheduleState.NEEDS_ATTENTION, message, job.runAt());
            ownedActive(job).ifPresent(runs::pause);
            return message;
        }
        // 区分旧任务被替换和计划还没开始就有人占用了会话。
        var task = tasks.load(job.sessionId());
        boolean owned = isOwnedTask(job, task);
        if (job.taskId() != null && (!owned || !job.taskId().equals(task.taskId()))) {
            transition(job, ScheduleState.NEEDS_ATTENTION, "会话目标已变化，未续跑其他任务", job.runAt());
            return "会话目标已变化，未续跑其他任务";
        }
        if (job.taskId() == null && task != null && !owned) {
            transition(job, ScheduleState.NEEDS_ATTENTION, "计划对话中已有其他目标，未覆盖该任务", job.runAt());
            return "计划对话中已有其他目标，未覆盖该任务";
        }
        return null;
    }

    /** 任务本身已经停下或无法续跑时，更新计划状态，别再发起下一次唤醒。 */
    private String checkDispatchable(ScheduledTask job, TaskControlService.TaskContract task, boolean owned) {
        if (owned && isStoppedTaskStatus(task.status())) {
            String message = "任务状态：" + task.status();
            transition(job,
                TaskControlStatus.COMPLETED.is(task.status()) ? ScheduleState.COMPLETED : ScheduleState.NEEDS_ATTENTION,
                message, job.runAt());
            return message;
        }
        // 第一次执行还没有历史，只有续跑才要求保留对话记忆。
        if (job.taskId() != null && !runs.resumable(job.sessionId())) {
            transition(job, ScheduleState.NEEDS_ATTENTION, "没有可续跑的对话记忆", job.runAt());
            return "没有可续跑的对话记忆";
        }
        // 达到次数上限后等用户处理，避免下一次轮询又唤醒同一任务。
        if (job.attempts() >= ScheduleLimits.MAX_WAKE_ATTEMPTS) {
            String message = "已达到 " + ScheduleLimits.MAX_WAKE_ATTEMPTS + " 次唤醒上限";
            transition(job, ScheduleState.NEEDS_ATTENTION, message, job.runAt());
            return message;
        }
        return null;
    }

    // 已派发但当前没有活动运行：先收敛原任务状态，避免未知投递状态下盲目重发
    private void recoverDispatchedTask(ScheduledTask job, TaskControlService.TaskContract task, boolean owned,
        Instant now) {
        if (!owned) {
            // 仅在会话中无对应 RunStarted 事件时才可判定领取后未投递
            String expectedRun = job.runId();
            boolean started =
                sessions.events(job.sessionId()).stream().anyMatch(e -> Objects.equals(e.runId(), expectedRun));
            transition(job, started ? ScheduleState.NEEDS_ATTENTION : ScheduleState.SCHEDULED,
                started ? "上次投递未完整启动，请检查执行记录" : "恢复未投递的计划", now);
            return;
        }
        job = ensureTaskIdBound(job, task.taskId());
        if (job == null) return;

        String status = task.status();
        if (TaskControlStatus.COMPLETED.is(status)) {
            transition(job, ScheduleState.COMPLETED, "目标已核验完成", job.runAt());
            return;
        }
        if (TaskControlStatus.PAUSED.is(status)) {
            transition(job, ScheduleState.PAUSED, "执行已暂停", job.runAt());
            return;
        }
        if (TaskControlStatus.WAITING.is(status)) {
            transition(job, ScheduleState.WAITING, "等待外部条件，稍后再次检查",
                now.plusSeconds(ScheduleLimits.WAITING_DELAY_SECONDS));
            return;
        }
        if (TaskControlStatus.INTERRUPTED.is(status) && job.recoveries() < ScheduleLimits.MAX_RECOVERY_ATTEMPTS
            && runs.resumable(job.sessionId())) {
            var next = job.change(ScheduleState.WAITING, job.taskId(), job.runId(),
                now.plusSeconds(ScheduleLimits.RECOVERY_DELAY_SECONDS << job.recoveries()), job.deadline(),
                job.attempts(), job.recoveries() + 1, "执行中断，保留进度后重试",
                finishHistory(job, TaskControlStatus.INTERRUPTED));
            repository.replace(job, next);
            return;
        }
        transition(job, ScheduleState.NEEDS_ATTENTION, "任务停止：" + status + "，请打开执行记录查看原因", job.runAt());
    }

    /** 首次绑定执行任务时核对计划版本，期间有人改过计划就不能继续用旧值。 */
    private ScheduledTask ensureTaskIdBound(ScheduledTask job, String taskId) {
        if (job.taskId() != null) return job;
        var bound = job.change(job.state(), taskId, job.runId(), job.runAt(), job.deadline(), job.attempts(),
            job.recoveries(), job.message(), job.history());
        return repository.replace(job, bound) ? bound : null;
    }

    /** 到了计划时间也要尊重执行对话里单独做过的暂停操作。 */
    private void advanceDueTask(ScheduledTask job, TaskControlService.TaskContract task, boolean owned, Instant now) {
        if (job.runAt().isAfter(now)) {
            return;
        }
        if (owned && TaskControlStatus.PAUSED.is(task.status())) {
            transition(job, ScheduleState.PAUSED, "执行已暂停", job.runAt());
            return;
        }
        // 任务自身已停下时直接收敛，不再重复唤醒
        if (checkDispatchable(job, task, owned) != null) {
            return;
        }
        dispatchTask(job, now, job.runAt());
    }

    // 领取运行后再次核对归属，严格保持 CAS 占位与异常释放顺序，并透传模型预设与推理力度
    private boolean dispatchTask(ScheduledTask job, Instant now, Instant effectiveRunAt) {
        String runId = runs.claimRun(job.sessionId()).orElse(null);
        if (runId == null) {
            return false;
        }
        List<ScheduledTask.Invocation> history = new ArrayList<>(finishHistory(job, ScheduleState.WAITING));
        history.add(new ScheduledTask.Invocation(runId, now, ScheduleState.RUNNING.name()));
        var claimed = job.change(ScheduleState.DISPATCHING, job.taskId(), runId, effectiveRunAt,
            job.deadline() == null ? now.plus(ScheduleLimits.TOTAL_EXECUTION_LIMIT) : job.deadline(),
            job.attempts() + 1, job.recoveries(), "正在执行", history);
        try {
            if (!repository.replace(job, claimed)) {
                runs.abandon(runId);
                return false;
            }
            // 占位落库后再核对会话任务归属，阻断外部新任务插入造成的竞态
            var current = tasks.load(job.sessionId());
            boolean targetChanged =
                (job.taskId() != null && (current == null || !job.taskId().equals(current.taskId())))
                    || (job.taskId() == null && current != null && !isOwnedTask(job, current));
            Checks.isTrue(!targetChanged, () -> new IllegalStateException("目标已变更"));

            if (job.taskId() == null) {
                var options = new RunStarter.StartOptions(List.of(), List.of(), job.requirements(), job.skill(), null)
                    .withModelProfileId(job.modelProfileId()).withReasoningEffort(job.reasoningEffort());
                RunSubmissionService.start(sessions, runs, job.sessionId(), runId, job.content(), options);
            } else {
                RunSubmissionService.resume(sessions, runs, job.sessionId(), runId);
            }

            current = tasks.load(job.sessionId());
            // wakeTool 可能在启动期间已更新版本，CAS 失败时保留模型设置的等待状态
            repository.replace(claimed,
                claimed.change(ScheduleState.RUNNING, current == null ? null : current.taskId(), runId, claimed.runAt(),
                    claimed.deadline(), claimed.attempts(), claimed.recoveries(), "正在执行", claimed.history()));
            return true;
        } catch (RuntimeException e) {
            runs.abandon(runId);
            var latest = getRequired(job.id());
            transition(latest, ScheduleState.NEEDS_ATTENTION, "投递失败：" + e.getMessage(), latest.runAt());
            return true;
        }
    }

    private static boolean isOwnedTask(ScheduledTask job, TaskControlService.TaskContract task) {
        return task != null && task.automation() != null && job.id().equals(task.automation().scheduleId());
    }

    private static boolean isStoppedTaskStatus(String status) {
        return WireEnum.in(status, TaskControlStatus.BUDGET_LIMITED, TaskControlStatus.NEED_INPUT,
            TaskControlStatus.BLOCKED, TaskControlStatus.COMPLETED, TaskControlStatus.NO_PROGRESS,
            TaskControlStatus.VERIFICATION_FAILED);
    }

    private static List<ScheduledTask.Invocation> finishHistory(ScheduledTask job, WireEnum status) {
        return job.history().stream().map(h -> ScheduleState.RUNNING.is(h.status())
            ? new ScheduledTask.Invocation(h.runId(), h.startedAt(), status.name()) : h).toList();
    }
}
