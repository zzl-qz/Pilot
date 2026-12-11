package com.pilot.server.schedule;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.Tool;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.git.GitWorktrees.Created;
import com.pilot.server.git.GitWorktrees.Preview;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunSubmissionService;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.extern.slf4j.Slf4j;

/** 持久计划只负责投递；所有模型工作仍由 RunStarter 执行。服务就绪后才收敛/调度。 */
@Service
@Slf4j
public class ScheduleService {
    private final ScheduleRepository repository;
    private final SessionService sessions;
    private final RunStarter runs;
    private final TaskControlService tasks;
    private final SkillService skills;
    private final Clock clock;
    private final ScheduleWorkspaces workspaces;
    private DataMaintenance maintenance = new DataMaintenance();
    private volatile boolean ready;

    private static final String ID_PREFIX = "schedule_";
    /** 进入这些状态时，把历史里还在 RUNNING 的那次调用收尾。 */
    private static final Set<ScheduleState> ENDS_INVOCATION = Set.of(ScheduleState.COMPLETED, ScheduleState.CANCELLED,
        ScheduleState.PAUSED, ScheduleState.NEEDS_ATTENTION, ScheduleState.WAITING);
    /** 只有还没开始跑或暂停/等待中的计划可以改时间、改模型配置或立即运行。 */
    private static final Set<ScheduleState> RESCHEDULABLE =
        Set.of(ScheduleState.SCHEDULED, ScheduleState.PAUSED, ScheduleState.WAITING);

    @org.springframework.beans.factory.annotation.Autowired
    void useMaintenance(PilotDataDir dataDir) {
        this.maintenance = dataDir.maintenance();
    }

    public record Create(String name, String sourceSessionId, String content, Instant runAt, String timezone,
        TaskControlService.Requirements requirements, String skill, Boolean fullAccess, Boolean isolated,
        Boolean requireResearch, String modelProfileId, String reasoningEffort) {
        public Create(String name, String sourceSessionId, String content, Instant runAt, String timezone,
            TaskControlService.Requirements requirements, String skill, Boolean fullAccess, Boolean isolated,
            Boolean requireResearch) {
            this(name, sourceSessionId, content, runAt, timezone, requirements, skill, fullAccess, isolated,
                requireResearch, null, null);
        }

        public Create(String name, String sourceSessionId, String content, Instant runAt, String timezone,
            TaskControlService.Requirements requirements, String skill, Boolean fullAccess, Boolean isolated) {
            this(name, sourceSessionId, content, runAt, timezone, requirements, skill, fullAccess, isolated, null, null,
                null);
        }

        public Create(String name, String sourceSessionId, String content, Instant runAt, String timezone,
            TaskControlService.Requirements requirements, String skill, Boolean fullAccess) {
            this(name, sourceSessionId, content, runAt, timezone, requirements, skill, fullAccess, false, null, null,
                null);
        }
    }

    /** 待执行/暂停任务的可编辑选项：允许更新模型档、推理力度与可选的未来执行时间。 */
    public record Update(String modelProfileId, String reasoningEffort, Instant runAt) {
        public Update(String modelProfileId, String reasoningEffort) {
            this(modelProfileId, reasoningEffort, null);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ScheduleService(ScheduleRepository repository, SessionService sessions, RunStarter runs,
        TaskControlService tasks, SkillService skills, GitWorktrees worktrees, WorkspaceToolFactory toolFactory) {
        this(repository, sessions, runs, tasks, skills, Clock.systemUTC(), worktrees, toolFactory);
    }

    public ScheduleService(ScheduleRepository repository, SessionService sessions, RunStarter runs,
        TaskControlService tasks, SkillService skills, Clock clock) {
        this(repository, sessions, runs, tasks, skills, clock, null, null);
    }

    public ScheduleService(ScheduleRepository repository, SessionService sessions, RunStarter runs,
        TaskControlService tasks, SkillService skills, Clock clock, GitWorktrees worktrees,
        WorkspaceToolFactory toolFactory) {
        this.repository = repository;
        this.sessions = sessions;
        this.runs = runs;
        this.tasks = tasks;
        this.skills = skills;
        this.clock = clock;
        this.workspaces = new ScheduleWorkspaces(repository, sessions, runs, skills, clock, worktrees, toolFactory);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void ready() {
        ready = true;
    }

    public List<ScheduledTask> list() {
        return repository.list();
    }

    public Optional<ScheduledTask> findOccurrence(String id) {
        return repository.find(id);
    }

    public ScheduledTask get(String id) {
        return repository.find(id).orElseThrow(() -> new IllegalArgumentException("定时任务不存在"));
    }

    /** 取消和超时先写终态，再请求异步停止；旧运行退出前不能启动下一轮。 */
    boolean occurrenceFinished(String id) {
        var job = get(id);
        return ScheduleState.terminal(job.state()) && runs.activeRun(job.sessionId()).isEmpty();
    }

    void cleanupOccurrenceWorkspace(String id) {
        workspaces.cleanup(get(id));
    }

    public ScheduledTask create(Create request) {
        return createOccurrence(request, ID_PREFIX + UUID.randomUUID());
    }

    /** 周期触发使用稳定的实例 ID；重启后重复投递只返回原任务。 */
    ScheduledTask createOccurrence(Create request, String occurrenceId) {
        return createOccurrence(request, occurrenceId, false);
    }

    private record PreparedOccurrence(String id, String name, Session source, String content,
        TaskControlService.Requirements requirements, String skill, Instant runAt, String zone, boolean isolated,
        String modelProfileId, String reasoningEffort) {
    }

    /**
     * @param dispatchIfPast 周期轮次专用：扫描到派发之间跨过了一秒窗口时，按实际派发时点入队，
     *                       而不是把「执行时间必须在未来」当成周期配置错误。人工创建仍要求未来时间。
     */
    ScheduledTask createOccurrence(Create request, String occurrenceId, boolean dispatchIfPast) {
        var existing = repository.find(occurrenceId);
        if (existing.isPresent()) {
            return existing.get();
        }
        PreparedOccurrence prepared = validateOccurrence(request, occurrenceId, dispatchIfPast);
        // 隔离 worktree 的外部 git 调用放在同步锁外执行，避免阻塞其他定时任务与心跳。
        Created isolated = null;
        try {
            String path = prepared.source().workspace();
            ScheduledTask.Workspace executionWorkspace;
            if (prepared.isolated()) {
                isolated = workspaces.createIsolated(path, prepared.skill());
                path = isolated.path();
                executionWorkspace = new ScheduledTask.Workspace(WorkspaceMode.ISOLATED.name(), path, isolated.base(),
                    isolated.branch(), isolated.commit(), null);
            } else {
                executionWorkspace = new ScheduledTask.Workspace(WorkspaceMode.SHARED.name(), path, path, "", "", null);
            }
            ScheduledTask raced = insertOccurrence(prepared, path, executionWorkspace);
            if (raced != null) {
                workspaces.removeIsolated(isolated);
                return raced;
            }
            return get(prepared.id());
        } catch (RuntimeException e) {
            if (isolated != null) {
                try {
                    workspaces.removeIsolated(isolated);
                } catch (RuntimeException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        }
    }

    private PreparedOccurrence validateOccurrence(Create request, String occurrenceId, boolean dispatchIfPast) {
        Checks.isTrue(request != null && request.content() != null && !request.content().isBlank(),
            () -> new IllegalArgumentException("请填写任务目标"));
        Checks.isTrue(request.content().length() <= ScheduleLimits.MAX_CONTENT_CHARS,
            () -> new IllegalArgumentException("任务目标过长"));
        String modelProfileId = ScheduleLimits.normalizeModelProfileId(request.modelProfileId());
        String reasoningEffort = ScheduleLimits.normalizeReasoningEffort(request.reasoningEffort());
        Instant now = clock.instant();
        Instant runAt = request.runAt();
        if (runAt == null || !runAt.isAfter(now)) {
            Checks.isTrue(dispatchIfPast, () -> new IllegalArgumentException("执行时间必须在未来"));
            // 排队瞬间已经到期：立即派发，不能因为差几秒就永久停掉整个周期
            runAt = now;
        }
        String zone = request.timezone() == null ? ScheduleLimits.DEFAULT_TIMEZONE : request.timezone();
        ZoneId.of(zone);
        Session source = sessions.find(Copies.text(request.sourceSessionId()))
            .orElseThrow(() -> new IllegalArgumentException("请先选择任务所属的对话和工作区"));
        Checks.isTrue(!source.isSide(), () -> new IllegalArgumentException("请从主对话创建定时任务"));
        String content = request.content().strip();
        String name = request.name() == null || request.name().isBlank()
            ? content.substring(0, Math.min(ScheduleLimits.DEFAULT_NAME_CHARS, content.length()))
            : request.name().strip();
        Checks.isTrue(name.length() <= ScheduleLimits.MAX_NAME_CHARS,
            () -> new IllegalArgumentException("任务名称最多 " + ScheduleLimits.MAX_NAME_CHARS + " 个字符"));
        String skill = request.skill() == null || request.skill().isBlank() ? null : request.skill().strip();
        Checks.isTrue(skill == null || skills.catalogFor(source.workspace()).find(skill).isPresent(),
            () -> new IllegalArgumentException("指定技能不存在"));
        return new PreparedOccurrence(occurrenceId, name, source, content,
            ScheduleLimits.buildRequirements(request, occurrenceId), skill, runAt, zone,
            !Boolean.FALSE.equals(request.isolated()), modelProfileId, reasoningEffort);
    }

    private synchronized ScheduledTask insertOccurrence(PreparedOccurrence prepared, String path,
        ScheduledTask.Workspace executionWorkspace) {
        var concurrent = repository.find(prepared.id());
        if (concurrent.isPresent()) {
            return concurrent.get();
        }
        Session target = sessions.createSession(prepared.name(), path, prepared.source().projectId(), false);
        try {
            var createdTask = new ScheduledTask(prepared.id(), prepared.name(), target.id(), null, prepared.content(),
                prepared.requirements(), prepared.skill(), prepared.runAt(), prepared.zone(),
                ScheduleState.SCHEDULED.name(), null, 0, 0, null, "等待执行", List.of(), 0, executionWorkspace, null,
                prepared.modelProfileId(), prepared.reasoningEffort());
            repository.insert(createdTask);
            return null;
        } catch (RuntimeException e) {
            sessions.delete(target.id());
            throw e;
        }
    }

    public synchronized ScheduledTask update(String id, Update request) {
        Checks.isNotNull(request, () -> new IllegalArgumentException("缺少任务更新配置"));
        var job = get(id);
        var state = WireEnum.parse(ScheduleState.class, job.state()).filter(RESCHEDULABLE::contains);
        Checks.isTrue(state.isPresent() && runs.activeRun(job.sessionId()).isEmpty(),
            () -> new IllegalArgumentException("执行中或已结束的任务不能修改配置"));
        String modelProfileId = ScheduleLimits.normalizeModelProfileId(request.modelProfileId());
        String reasoningEffort = ScheduleLimits.normalizeReasoningEffort(request.reasoningEffort());
        Instant nextRunAt = job.runAt();
        if (request.runAt() != null) {
            Checks.isTrue(request.runAt().isAfter(clock.instant()), () -> new IllegalArgumentException("执行时间必须在未来"));
            nextRunAt = request.runAt();
        }
        String nextMessage = Objects.equals(nextRunAt, job.runAt()) ? job.message() : "执行时间与模型配置已更新";
        var updated = job.withOptions(modelProfileId, reasoningEffort, nextRunAt, nextMessage);
        Checks.isTrue(repository.replace(job, updated), () -> new IllegalStateException("任务状态已变化，请刷新后重试"));
        return updated;
    }

    public synchronized ScheduledTask control(String id, String action, Instant runAt) {
        var job = get(id);
        switch (ScheduleAction.parse(action)) {
            case CANCEL -> {
                Checks.isTrue(!ScheduleState.COMPLETED.is(job.state()),
                    () -> new IllegalArgumentException("已完成的任务不能取消"));
                change(job, ScheduleState.CANCELLED, "已取消；正在执行的步骤将在安全边界停止", job.runAt());
                ownedActive(job).ifPresent(runs::cancel);
            }
            case PAUSE -> {
                Checks.isTrue(!ScheduleState.terminal(job.state()), () -> new IllegalArgumentException("任务已结束"));
                change(job, ScheduleState.PAUSED, "已暂停", job.runAt());
                ownedActive(job).ifPresent(runs::pause);
            }
            case RESUME -> {
                Checks.isTrue(ScheduleState.PAUSED.is(job.state()), () -> new IllegalArgumentException("只有暂停的计划可以恢复"));
                Checks.isTrue(runs.activeRun(job.sessionId()).isEmpty(),
                    () -> new IllegalArgumentException("当前步骤正在暂停，请稍后恢复"));
                clearPausedContract(job);
                change(job, job.taskId() == null ? ScheduleState.SCHEDULED : ScheduleState.WAITING, "等待执行",
                    clock.instant());
            }
            case RESCHEDULE -> {
                var state = WireEnum.parse(ScheduleState.class, job.state()).filter(RESCHEDULABLE::contains);
                Checks.isTrue(state.isPresent() && runs.activeRun(job.sessionId()).isEmpty(),
                    () -> new IllegalArgumentException("执行中的任务不能修改时间"));
                Checks.isTrue(runAt != null && runAt.isAfter(clock.instant()),
                    () -> new IllegalArgumentException("执行时间必须在未来"));
                change(job, state.get(), "执行时间已更新", runAt);
            }
            case RUN_NOW -> {
                return runNow(id);
            }
            default -> throw new IllegalArgumentException("不支持的计划操作：" + action);
        }
        return get(id);
    }

    /** 立即触发待执行/暂停/等待中的一次性任务，不受未来 runAt 限制；已派发或运行中保持幂等防重入。 */
    public synchronized ScheduledTask runNow(String id) {
        var job = get(id);
        if (ScheduleState.dispatched(job.state())) {
            return job;
        }
        Checks.isTrue(!ScheduleState.terminal(job.state()), () -> new IllegalStateException("任务已结束，不能立即运行"));
        var state = WireEnum.parse(ScheduleState.class, job.state()).filter(RESCHEDULABLE::contains);
        Checks.isTrue(state.isPresent(), () -> new IllegalStateException("当前状态不支持立即运行"));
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
        Instant effectiveRunAt = job.runAt().isAfter(now) ? now : job.runAt();
        boolean dispatched = dispatchTask(job, now, effectiveRunAt);
        var latest = get(id);
        if (!dispatched && !ScheduleState.dispatched(latest.state())) {
            throw new IllegalStateException("任务状态已变化，请刷新后重试");
        }
        return latest;
    }

    private String checkRunnableEnvironment(ScheduledTask job, Instant now) {
        if (sessions.find(job.sessionId()).isEmpty()) {
            change(job, ScheduleState.CANCELLED, "目标对话已删除", job.runAt());
            return "目标对话已删除";
        }
        if (workspaces.isBroken(job)) {
            change(job, ScheduleState.NEEDS_ATTENTION, "独立工作区已移动或缺失，未切回原目录执行", job.runAt());
            return "独立工作区已移动或缺失，未切回原目录执行";
        }
        if (job.deadline() != null && !now.isBefore(job.deadline())) {
            String message = "已达 " + ScheduleLimits.TOTAL_EXECUTION_LIMIT.toHours() + " 小时总执行时限，进度已保存";
            change(job, ScheduleState.NEEDS_ATTENTION, message, job.runAt());
            ownedActive(job).ifPresent(runs::pause);
            return message;
        }
        var task = tasks.load(job.sessionId());
        boolean owned = isOwnedTask(job, task);
        if (job.taskId() != null && (!owned || !job.taskId().equals(task.taskId()))) {
            change(job, ScheduleState.NEEDS_ATTENTION, "会话目标已变化，未续跑其他任务", job.runAt());
            return "会话目标已变化，未续跑其他任务";
        }
        if (job.taskId() == null && task != null && !owned) {
            change(job, ScheduleState.NEEDS_ATTENTION, "计划对话中已有其他目标，未覆盖该任务", job.runAt());
            return "计划对话中已有其他目标，未覆盖该任务";
        }
        return null;
    }

    private String checkDispatchable(ScheduledTask job, TaskControlService.TaskContract task, boolean owned) {
        if (owned && isStoppedTaskStatus(task.status())) {
            String message = "任务状态：" + task.status();
            change(job,
                TaskControlStatus.COMPLETED.is(task.status()) ? ScheduleState.COMPLETED : ScheduleState.NEEDS_ATTENTION,
                message, job.runAt());
            return message;
        }
        if (job.taskId() != null && !runs.resumable(job.sessionId())) {
            change(job, ScheduleState.NEEDS_ATTENTION, "没有可续跑的对话记忆", job.runAt());
            return "没有可续跑的对话记忆";
        }
        if (job.attempts() >= ScheduleLimits.MAX_WAKE_ATTEMPTS) {
            String message = "已达到 " + ScheduleLimits.MAX_WAKE_ATTEMPTS + " 次唤醒上限";
            change(job, ScheduleState.NEEDS_ATTENTION, message, job.runAt());
            return message;
        }
        return null;
    }

    private void clearPausedContract(ScheduledTask job) {
        var task = tasks.load(job.sessionId());
        if (task != null && Objects.equals(task.taskId(), job.taskId()) && TaskControlStatus.PAUSED.is(task.status())) {
            tasks.status(job.sessionId(), TaskControlStatus.INTERRUPTED);
        }
    }

    @Scheduled(fixedDelayString = ScheduleLimits.POLL_DELAY)
    public void poll() {
        if (ready) {
            maintenance.whenAvailable(this::tick);
        }
    }

    public void tick() {
        for (var job : repository.list()) {
            try {
                advance(job);
            } catch (RuntimeException e) {
                log.warn("定时任务 {} 调度失败，保留状态", job.id(), e);
            }
        }
    }

    private Optional<String> ownedActive(ScheduledTask job) {
        var task = tasks.load(job.sessionId());
        return isOwnedTask(job, task) && (job.taskId() == null || job.taskId().equals(task.taskId()))
            ? runs.activeRun(job.sessionId()) : Optional.empty();
    }

    private static boolean isOwnedTask(ScheduledTask job, TaskControlService.TaskContract task) {
        return task != null && task.automation() != null && job.id().equals(task.automation().scheduleId());
    }

    private static boolean isStoppedTaskStatus(String status) {
        return WireEnum.in(status, TaskControlStatus.BUDGET_LIMITED, TaskControlStatus.NEED_INPUT,
            TaskControlStatus.BLOCKED, TaskControlStatus.COMPLETED, TaskControlStatus.NO_PROGRESS,
            TaskControlStatus.VERIFICATION_FAILED);
    }

    private void advance(ScheduledTask job) {
        if (ScheduleState.terminal(job.state()) || ScheduleState.PAUSED.is(job.state())) {
            return;
        }
        Instant now = clock.instant();
        if (checkRunnableEnvironment(job, now) != null || runs.activeRun(job.sessionId()).isPresent()) {
            return;
        }
        var task = tasks.load(job.sessionId());
        boolean owned = isOwnedTask(job, task);
        if (ScheduleState.dispatched(job.state())) {
            recoverDispatchedTask(job, task, owned, now);
            return;
        }
        advanceDueTask(job, task, owned, now);
    }

    /** 已派发但当前没有活动运行：先收敛原任务状态，不能盲目重发。 */
    private void recoverDispatchedTask(ScheduledTask job, TaskControlService.TaskContract task, boolean owned,
        Instant now) {
        if (!owned) {
            // 无 RunStarted 事件才可断定领取后未投递；投递到一半的未知状态不盲目重发。
            String expectedRun = job.runId();
            boolean started =
                sessions.events(job.sessionId()).stream().anyMatch(e -> Objects.equals(e.runId(), expectedRun));
            change(job, started ? ScheduleState.NEEDS_ATTENTION : ScheduleState.SCHEDULED,
                started ? "上次投递未完整启动，请检查执行记录" : "恢复未投递的计划", now);
            return;
        }
        if (job.taskId() == null) {
            var bound = job.change(job.state(), task.taskId(), job.runId(), job.runAt(), job.deadline(), job.attempts(),
                job.recoveries(), job.message(), job.history());
            if (!repository.replace(job, bound)) {
                return;
            }
            job = bound;
        }
        String status = task.status();
        if (TaskControlStatus.COMPLETED.is(status)) {
            change(job, ScheduleState.COMPLETED, "目标已核验完成", job.runAt());
            return;
        }
        if (TaskControlStatus.PAUSED.is(status)) {
            change(job, ScheduleState.PAUSED, "执行已暂停", job.runAt());
            return;
        }
        if (TaskControlStatus.WAITING.is(status)) {
            change(job, ScheduleState.WAITING, "等待外部条件，稍后再次检查", now.plusSeconds(ScheduleLimits.WAITING_DELAY_SECONDS));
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
        change(job, ScheduleState.NEEDS_ATTENTION, "任务停止：" + status + "，请打开执行记录查看原因", job.runAt());
    }

    private void advanceDueTask(ScheduledTask job, TaskControlService.TaskContract task, boolean owned, Instant now) {
        if (job.runAt().isAfter(now)) {
            return;
        }
        if (owned && TaskControlStatus.PAUSED.is(task.status())) {
            change(job, ScheduleState.PAUSED, "执行已暂停", job.runAt());
            return;
        }
        // 任务自己已经停下：完成就收尾，其余交给人处理，不再唤醒。
        if (checkDispatchable(job, task, owned) != null) {
            return;
        }
        dispatchTask(job, now, job.runAt());
    }

    /** 领取运行后再次核对任务归属，保留原来的 CAS 和失败释放顺序；透传任务级模型档与推理力度。 */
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
            // 占位后再核对身份，阻断用户新任务恰好插入的竞态。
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
            // wakeTool 可能已更新版本；CAS 失败时保留模型设置的等待状态。
            repository.replace(claimed,
                claimed.change(ScheduleState.RUNNING, current == null ? null : current.taskId(), runId, claimed.runAt(),
                    claimed.deadline(), claimed.attempts(), claimed.recoveries(), "正在执行", claimed.history()));
            return true;
        } catch (RuntimeException e) {
            runs.abandon(runId);
            var latest = get(job.id());
            change(latest, ScheduleState.NEEDS_ATTENTION, "投递失败：" + e.getMessage(), latest.runAt());
            return true;
        }
    }

    public Preview handoffPreview(String id) {
        return workspaces.handoffPreview(get(id));
    }

    public ScheduledTask handoff(String id, String revision) {
        return workspaces.handoff(get(id), revision);
    }

    /** 把还在 RUNNING 的调用记成 status；status 可以是计划状态，也可以是任务的 INTERRUPTED。 */
    private List<ScheduledTask.Invocation> finishHistory(ScheduledTask job, WireEnum status) {
        return job.history().stream().map(h -> ScheduleState.RUNNING.is(h.status())
            ? new ScheduledTask.Invocation(h.runId(), h.startedAt(), status.name()) : h).toList();
    }

    private void change(ScheduledTask job, ScheduleState state, String message, Instant at) {
        var history = ENDS_INVOCATION.contains(state) ? finishHistory(job, state) : job.history();
        var next = job.change(state, job.taskId(), job.runId(), at, job.deadline(), job.attempts(), job.recoveries(),
            message, history);
        if (state.terminal()) {
            next = next.ended(clock.instant());
        }
        Checks.isTrue(repository.replace(job, next), () -> new IllegalStateException("任务状态已变化，请刷新后重试"));
    }

    public Tool wakeTool(String sessionId) {
        return new ScheduleWakeTool(this, sessionId);
    }

    synchronized String waitUntil(String sessionId, Instant at, String reason) {
        var task = tasks.load(sessionId);
        Checks.isTrue(task != null && task.automation() != null && reason != null && !reason.isBlank(),
            () -> new IllegalArgumentException("缺少任务或等待原因"));
        var job = get(task.automation().scheduleId());
        Checks.isTrue(job.sessionId().equals(sessionId) && (job.taskId() == null || job.taskId().equals(task.taskId())),
            () -> new IllegalStateException("计划与当前任务不匹配"));
        Checks.isTrue(ScheduleState.dispatched(job.state()), () -> new IllegalStateException("计划已暂停或结束"));
        Checks.isTrue(
            !at.isBefore(clock.instant().plusSeconds(ScheduleLimits.MIN_WAIT_SECONDS))
                && (job.deadline() == null || at.isBefore(job.deadline())),
            () -> new IllegalArgumentException("唤醒时间须在 " + ScheduleLimits.MIN_WAIT_SECONDS + " 秒以后且不超过总执行期限"));
        var next = job.change(ScheduleState.WAITING, task.taskId(), job.runId(), at, job.deadline(), job.attempts(),
            job.recoveries(), reason, finishHistory(job, ScheduleState.WAITING));
        Checks.isTrue(repository.replace(job, next), () -> new IllegalStateException("计划已变化"));
        tasks.status(sessionId, TaskControlStatus.WAITING);
        return "已保存，将在 " + at + " 唤醒。停止本轮执行。";
    }
}
