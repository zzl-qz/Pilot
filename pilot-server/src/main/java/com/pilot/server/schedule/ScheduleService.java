package com.pilot.server.schedule;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.Tool;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.git.GitWorktrees.Created;
import com.pilot.server.git.GitWorktrees.Preview;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 一次性定时任务门面服务：负责任务创建、配置编辑、用户控制与生命周期入口；
 * 隔离工作区管理委托给 {@link ScheduleWorkspaces}，调度状态机与投递恢复委托给 {@link ScheduleDispatcher}。
 */
@Service
@Slf4j
public class ScheduleService {

    private static final String ID_PREFIX = "schedule_"; // 一次性计划默认主键前缀

    private final ScheduleRepository repository; // 定时任务持久化仓储
    private final SessionService sessions; // 会话创建与查询服务
    private final RunStarter runs; // 运行器活跃状态与停止接口
    private final SkillService skills; // 可选技能目录校验服务
    private final Clock clock; // 调度时钟
    private final ScheduleWorkspaces workspaces; // 隔离 worktree 创建、清理与交回协作者
    private final ScheduleDispatcher dispatcher; // 调度推进、恢复、投递与等待唤醒协作者
    private DataMaintenance maintenance = new DataMaintenance(); // 数据维护窗口守卫
    private volatile boolean ready; // 应用就绪标记，就绪后才开始轮询调度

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

    /** 待执行或暂停任务的可编辑选项：允许更新模型档、推理力度与可选未来执行时间。 */
    public record Update(String modelProfileId, String reasoningEffort, Instant runAt) {
        public Update(String modelProfileId, String reasoningEffort) {
            this(modelProfileId, reasoningEffort, null);
        }
    }

    @Autowired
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
        this.repository = Checks.isNotNull(repository, "repository 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runs = Checks.isNotNull(runs, "runs 不能为空");
        Checks.isNotNull(tasks, "tasks 不能为空");
        this.skills = skills;
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
        this.workspaces =
            new ScheduleWorkspaces(this.repository, this.sessions, this.runs, skills, this.clock, worktrees, toolFactory);
        this.dispatcher =
            new ScheduleDispatcher(this.repository, this.sessions, this.runs, tasks, this.clock, this.workspaces);
    }

    @Autowired
    void useMaintenance(PilotDataDir dataDir) {
        this.maintenance = Checks.isNotNull(dataDir, "dataDir 不能为空").maintenance();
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
        return dispatcher.getRequired(id);
    }

    /** 取消和超时先写终态再请求异步停止，旧运行完全退出前不允许启动下一轮。 */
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

    /** 周期触发使用稳定的实例 ID，重启后重复投递只返回原任务。 */
    ScheduledTask createOccurrence(Create request, String occurrenceId) {
        return createOccurrence(request, occurrenceId, false);
    }

    /**
     * 创建并持久化一次计划实例。
     * 周期轮次允许在扫描跨秒时按实际派发时刻入队，人工创建仍严格要求执行时间在未来。
     */
    ScheduledTask createOccurrence(Create request, String occurrenceId, boolean dispatchIfPast) {
        var existing = repository.find(occurrenceId);
        if (existing.isPresent()) {
            return existing.get();
        }
        PreparedOccurrence prepared = validateOccurrence(request, occurrenceId, dispatchIfPast);
        // 隔离 worktree 的外部 Git 调用放在同步锁外执行，避免阻塞其他定时任务与心跳
        Created isolated = null;
        try {
            String path = prepared.getSource().workspace();
            ScheduledTask.Workspace executionWorkspace;
            if (prepared.isIsolated()) {
                isolated = workspaces.createIsolated(path, prepared.getSkill());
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
            return get(prepared.getId());
        } catch (RuntimeException e) {
            removeIsolatedSuppressing(isolated, e);
            throw e;
        }
    }

    /** 创建失败时尽量收回刚建的工作树，清理失败也保留最初的报错。 */
    private void removeIsolatedSuppressing(Created isolated, RuntimeException primary) {
        if (isolated == null) return;
        try {
            workspaces.removeIsolated(isolated);
        } catch (RuntimeException cleanup) {
            primary.addSuppressed(cleanup);
        }
    }

    /** 只允许还没执行或已停下等待的任务调整模型和时间。 */
    public synchronized ScheduledTask update(String id, Update request) {
        Checks.isNotNull(request, "缺少任务更新配置");
        var job = get(id);
        var state = dispatcher.parseReschedulable(job);
        Checks.isTrue(state.isPresent() && runs.activeRun(job.sessionId()).isEmpty(), "执行中或已结束的任务不能修改配置");

        String modelProfileId = ScheduleLimits.normalizeModelProfileId(request.modelProfileId());
        String reasoningEffort = ScheduleLimits.normalizeReasoningEffort(request.reasoningEffort());
        Instant nextRunAt = job.runAt();
        // 只改模型时沿用原计划时间，重新指定时间才要求在未来。
        if (request.runAt() != null) {
            Checks.isTrue(request.runAt().isAfter(clock.instant()), "执行时间必须在未来");
            nextRunAt = request.runAt();
        }
        String nextMessage = Objects.equals(nextRunAt, job.runAt()) ? job.message() : "执行时间与模型配置已更新";
        var updated = job.withOptions(modelProfileId, reasoningEffort, nextRunAt, nextMessage);
        // 检查到写入之间任务可能已经启动，更新时再核对版本。
        Checks.isTrue(repository.replace(job, updated), () -> new IllegalStateException("任务状态已变化，请刷新后重试"));
        return updated;
    }

    /** 控制计划时还要照顾正在执行的步骤，不能误停同一会话里的其他任务。 */
    public synchronized ScheduledTask control(String id, String action, Instant runAt) {
        var job = get(id);
        switch (ScheduleAction.parse(action)) {
            case CANCEL -> {
                Checks.isTrue(!ScheduleState.COMPLETED.is(job.state()), "已完成的任务不能取消");
                // 先记下取消，阻止新一轮派发，再通知当前运行停下。
                dispatcher.transition(job, ScheduleState.CANCELLED, "已取消；正在执行的步骤将在安全边界停止", job.runAt());
                dispatcher.ownedActive(job).ifPresent(runs::cancel);
            }
            case PAUSE -> {
                Checks.isTrue(!ScheduleState.terminal(job.state()), "任务已结束");
                dispatcher.transition(job, ScheduleState.PAUSED, "已暂停", job.runAt());
                dispatcher.ownedActive(job).ifPresent(runs::pause);
            }
            case RESUME -> {
                Checks.isTrue(ScheduleState.PAUSED.is(job.state()), "只有暂停的计划可以恢复");
                // 上一步可能还在收尾，等它真的停下再恢复。
                Checks.isTrue(runs.activeRun(job.sessionId()).isEmpty(), "当前步骤正在暂停，请稍后恢复");
                dispatcher.clearPausedContract(job);
                dispatcher.transition(job, job.taskId() == null ? ScheduleState.SCHEDULED : ScheduleState.WAITING,
                    "等待执行", clock.instant());
            }
            case RESCHEDULE -> {
                // 只改时间时保留原来的等待或暂停状态。
                var state = dispatcher.parseReschedulable(job);
                Checks.isTrue(state.isPresent() && runs.activeRun(job.sessionId()).isEmpty(), "执行中的任务不能修改时间");
                Checks.isTrue(runAt != null && runAt.isAfter(clock.instant()), "执行时间必须在未来");
                dispatcher.transition(job, state.get(), "执行时间已更新", runAt);
            }
            case RUN_NOW -> {
                return runNow(id);
            }
            default -> throw new IllegalArgumentException("不支持的计划操作：" + action);
        }
        return get(id);
    }

    /** 立即触发待执行、暂停或等待中的一次性任务，不受未来 runAt 限制；已派发或运行中保持幂等防重入。 */
    public synchronized ScheduledTask runNow(String id) {
        return dispatcher.runNow(get(id));
    }

    @Scheduled(fixedDelayString = ScheduleLimits.POLL_DELAY)
    public void poll() {
        if (ready) {
            maintenance.whenAvailable(this::tick);
        }
    }

    /** 某条任务调度失败先留给下一轮检查，其余任务照常处理。 */
    public void tick() {
        for (var job : repository.list()) {
            try {
                dispatcher.advance(job);
            } catch (RuntimeException e) {
                log.warn("定时任务 {} 调度失败，保留状态", job.id(), e);
            }
        }
    }

    public Preview handoffPreview(String id) {
        return workspaces.handoffPreview(get(id));
    }

    public ScheduledTask handoff(String id, String revision) {
        return workspaces.handoff(get(id), revision);
    }

    public Tool wakeTool(String sessionId) {
        return new ScheduleWakeTool(this, sessionId);
    }

    synchronized String waitUntil(String sessionId, Instant at, String reason) {
        return dispatcher.waitUntil(sessionId, at, reason);
    }

    /** 在创建隔离目录前核对任务来源、时间和技能是否可用。 */
    private PreparedOccurrence validateOccurrence(Create request, String occurrenceId, boolean dispatchIfPast) {
        Checks.isTrue(request != null && request.content() != null && !request.content().isBlank(), "请填写任务目标");
        Checks.isTrue(request.content().length() <= ScheduleLimits.MAX_CONTENT_CHARS, "任务目标过长");
        String modelProfileId = ScheduleLimits.normalizeModelProfileId(request.modelProfileId());
        String reasoningEffort = ScheduleLimits.normalizeReasoningEffort(request.reasoningEffort());

        Instant now = clock.instant();
        Instant runAt = request.runAt();
        if (runAt == null || !runAt.isAfter(now)) {
            Checks.isTrue(dispatchIfPast, "执行时间必须在未来");
            // 排队瞬间已经到期时按当前时刻立即入队，避免跨秒误差导致整条周期计划停摆
            runAt = now;
        }
        String zone = request.timezone() == null ? ScheduleLimits.DEFAULT_TIMEZONE : request.timezone();
        ZoneId.of(zone);

        Session source = sessions.find(Copies.text(request.sourceSessionId()))
            .orElseThrow(() -> new IllegalArgumentException("请先选择任务所属的对话和工作区"));
        Checks.isTrue(!source.isSide(), "请从主对话创建定时任务");

        String content = request.content().strip();
        String name = request.name() == null || request.name().isBlank()
            ? content.substring(0, Math.min(ScheduleLimits.DEFAULT_NAME_CHARS, content.length()))
            : request.name().strip();
        Checks.isTrue(name.length() <= ScheduleLimits.MAX_NAME_CHARS,
            "任务名称最多 " + ScheduleLimits.MAX_NAME_CHARS + " 个字符");

        String skill = request.skill() == null || request.skill().isBlank() ? null : request.skill().strip();
        Checks.isTrue(skill == null || skills.catalogFor(source.workspace()).find(skill).isPresent(), "指定技能不存在");
        return new PreparedOccurrence(occurrenceId, name, source, content,
            ScheduleLimits.buildRequirements(request, occurrenceId), skill, runAt, zone,
            !Boolean.FALSE.equals(request.isolated()), modelProfileId, reasoningEffort);
    }

    /** 为这一轮单独建执行会话，任务没存进去就把新会话撤掉。 */
    private synchronized ScheduledTask insertOccurrence(PreparedOccurrence prepared, String path,
        ScheduledTask.Workspace executionWorkspace) {
        // 准备目录期间另一条请求可能已经创建了这一轮，直接沿用已有任务。
        var concurrent = repository.find(prepared.getId());
        if (concurrent.isPresent()) {
            return concurrent.get();
        }
        Session target =
            sessions.createSession(prepared.getName(), path, prepared.getSource().projectId(), false);
        try {
            var createdTask = new ScheduledTask(prepared.getId(), prepared.getName(), target.id(), null,
                prepared.getContent(), prepared.getRequirements(), prepared.getSkill(), prepared.getRunAt(),
                prepared.getZone(), ScheduleState.SCHEDULED.name(), null, 0, 0, null, "等待执行", List.of(), 0,
                executionWorkspace, null, prepared.getModelProfileId(), prepared.getReasoningEffort());
            repository.insert(createdTask);
            // 新增成功返回空，调用方据此区分本次创建和复用了已有任务。
            return null;
        } catch (RuntimeException e) {
            sessions.delete(target.id());
            throw e;
        }
    }

    @Getter
    private static class PreparedOccurrence {
        private final String id; // 计划实例主键
        private final String name; // 规范化后的计划名称
        private final Session source; // 来源主会话
        private final String content; // 规范化后的任务目标
        private final TaskControlService.Requirements requirements; // 自动化执行约束与验收要求
        private final String skill; // 可选指定技能名
        private final Instant runAt; // 生效执行时刻
        private final String zone; // 生效时区 ID
        private final boolean isolated; // 是否启用隔离 Git worktree
        private final String modelProfileId; // 模型预设 ID
        private final String reasoningEffort; // 推理力度档位

        PreparedOccurrence(String id, String name, Session source, String content,
            TaskControlService.Requirements requirements, String skill, Instant runAt, String zone, boolean isolated,
            String modelProfileId, String reasoningEffort) {
            this.id = id;
            this.name = name;
            this.source = source;
            this.content = content;
            this.requirements = requirements;
            this.skill = skill;
            this.runAt = runAt;
            this.zone = zone;
            this.isolated = isolated;
            this.modelProfileId = modelProfileId;
            this.reasoningEffort = reasoningEffort;
        }
    }
}
