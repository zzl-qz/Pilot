package com.pilot.server.run;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.InterruptedRun;
import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.server.settings.AutonomySettingsStore;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 查重启后为什么有的任务会接着跑、有的会停下，先看 {@link #recover}。
 * 服务运行期间也定时核对状态，防止工作线程已经退出，页面还一直显示执行中。
 */
@Component
@DependsOn("historyEditCoordinator")
@Slf4j
public class InterruptedRunRecovery implements SmartInitializingSingleton {

    private static final String MESSAGE = "服务重启导致本次运行中断，对话记忆已保留，可点「继续执行」接着跑。";
    private static final String STALE_HEARTBEAT_MESSAGE = "运行长时间没有心跳，已中断。进度已保存，可点「继续执行」接着跑。";

    @Getter
    private static class AutoResumeSummary {
        static final AutoResumeSummary NONE = new AutoResumeSummary(0, 0);

        private final int resumed; // 本轮触发自动续跑的 Goal 会话数
        private final int circuitBroken; // 命中崩溃环熔断而阻断的会话数

        AutoResumeSummary(int resumed, int circuitBroken) {
            this.resumed = resumed;
            this.circuitBroken = circuitBroken;
        }
    }

    @Getter
    private static class TrackerRecovery {
        private final List<RunStateTracker.RecoveryEntry> entries; // 已接管的遗留运行清单
        private final String failure; // 恢复失败说明（无异常时为 null）

        TrackerRecovery(List<RunStateTracker.RecoveryEntry> entries, String failure) {
            this.entries = entries;
            this.failure = failure;
        }
    }

    private final RunRepository runs; // 运行表仓储
    private final SessionService sessions; // 会话事件与状态服务
    private final RunStateTracker tracker; // 可选运行检查点追踪器
    private final RecoveryReportService report; // 可选启动恢复报告服务
    private DataMaintenance maintenance = new DataMaintenance(); // 存储维护窗口读写锁
    private PilotDataDir dataDir; // 数据根目录（供熔断状态落盘）
    private RunRegistry registry; // 可选进程内活跃运行索引
    private RunSnapshotService snapshots; // 可选运行文件快照服务
    private TaskControlService taskControls; // 可选任务契约服务
    private ObjectMapper mapper; // 可选 JSON 序列化器
    private Consumer<String> resumeLauncher; // 可选 Goal 自动续跑启动器
    private GoalResumeCircuitBreaker circuitBreaker; // 延迟构建的崩溃环熔断器
    private AutonomySettingsStore autonomySettings; // 可选动态无人值守设置
    private Clock clock = Clock.systemUTC(); // 时钟（支持单测注入）
    private boolean autoResumeGoals = true; // 默认是否允许重启后自动续跑 Goal
    private Boolean autoResumeOverride; // 显式覆盖开关（优先于动态配置）
    private int maxAutoResumes = GoalResumeCircuitBreaker.DEFAULT_MAX_AUTO_RESUMES; // 单会话最大自动续跑次数
    private long rapidCrashWindowSeconds = GoalResumeCircuitBreaker.DEFAULT_RAPID_CRASH_WINDOW_SECONDS; // 快速崩溃判定窗口（秒）
    private int rapidCrashThreshold = GoalResumeCircuitBreaker.DEFAULT_RAPID_CRASH_THRESHOLD; // 快速崩溃触发熔断阈值

    /** 兼容测试与无检查点场景。 */
    public InterruptedRunRecovery(RunRepository runs, SessionService sessions) {
        this(runs, sessions, null, null);
    }

    @Autowired
    public InterruptedRunRecovery(RunRepository runs, SessionService sessions, RunStateTracker tracker,
        RecoveryReportService report) {
        this.runs = Checks.isNotNull(runs, "RunRepository 不能为空");
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.tracker = tracker;
        this.report = report;
    }

    @Autowired
    void useMaintenance(PilotDataDir dataDir) {
        this.dataDir = Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        this.maintenance = dataDir.maintenance();
    }

    @Autowired(required = false)
    void useRegistry(RunRegistry registry) {
        this.registry = registry;
    }

    @Autowired(required = false)
    void useSnapshots(RunSnapshotService snapshots) {
        this.snapshots = snapshots;
    }

    @Autowired(required = false)
    void useTaskControls(TaskControlService taskControls) {
        this.taskControls = taskControls;
    }

    @Autowired(required = false)
    void useObjectMapper(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Autowired(required = false)
    void useResumeLauncher(@Qualifier("goalAutoResumeLauncher") Consumer<String> resumeLauncher) {
        this.resumeLauncher = resumeLauncher;
    }

    @Autowired(required = false)
    void useAutonomySettings(AutonomySettingsStore autonomySettings) {
        this.autonomySettings = autonomySettings;
    }

    @Autowired(required = false)
    void configureAutoResume(@Value("${pilot.recovery.auto-resume-goals:true}") boolean autoResumeGoals,
        @Value("${pilot.recovery.max-auto-resumes:3}") int maxAutoResumes,
        @Value("${pilot.recovery.rapid-crash-window-seconds:60}") long rapidCrashWindowSeconds,
        @Value("${pilot.recovery.rapid-crash-threshold:2}") int rapidCrashThreshold) {
        this.autoResumeGoals = autoResumeGoals;
        this.maxAutoResumes = maxAutoResumes;
        this.rapidCrashWindowSeconds = rapidCrashWindowSeconds;
        this.rapidCrashThreshold = rapidCrashThreshold;
    }

    public InterruptedRunRecovery withAutoResumeGoals(boolean enabled) {
        this.autoResumeGoals = enabled;
        this.autoResumeOverride = enabled;
        return this;
    }

    public InterruptedRunRecovery withAutonomySettings(AutonomySettingsStore autonomySettings) {
        this.autonomySettings = autonomySettings;
        return this;
    }

    /** 显式指定的开关优先，其次看用户当前设置，最后才用启动配置。 */
    boolean isAutoResumeGoalsEnabled() {
        if (autoResumeOverride != null) {
            return autoResumeOverride;
        }
        return autonomySettings != null ? autonomySettings.read().autoResumeGoals() : autoResumeGoals;
    }

    public InterruptedRunRecovery withAutoResumeLimits(int maxAutoResumes, long rapidCrashWindowSeconds,
        int rapidCrashThreshold) {
        this.maxAutoResumes = maxAutoResumes;
        this.rapidCrashWindowSeconds = rapidCrashWindowSeconds;
        this.rapidCrashThreshold = rapidCrashThreshold;
        this.circuitBreaker = null;
        return this;
    }

    public InterruptedRunRecovery withTaskControls(TaskControlService taskControls) {
        this.taskControls = taskControls;
        return this;
    }

    public InterruptedRunRecovery withResumeLauncher(Consumer<String> resumeLauncher) {
        this.resumeLauncher = resumeLauncher;
        return this;
    }

    public InterruptedRunRecovery withResumeCircuitBreaker(GoalResumeCircuitBreaker circuitBreaker) {
        this.circuitBreaker = circuitBreaker;
        return this;
    }

    public InterruptedRunRecovery withClock(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
        return this;
    }

    /** 服务开始接收请求前先处理遗留记录，免得把刚启动的新任务也算进去。 */
    @Override
    public void afterSingletonsInstantiated() {
        try (DataMaintenance.Scope activity = maintenance.activity()) {
            recover();
        }
    }

    /**
     * 运行期看门狗：工作线程意外终止且未写终态事件时，仅在内存无活跃运行且检查点租约已过期时补发中断事件。
     */
    @Scheduled(fixedDelayString = "${pilot.recovery.watchdog-ms:30000}",
        initialDelayString = "${pilot.recovery.watchdog-ms:30000}")
    public void sweepStaleRuns() {
        if (tracker == null || registry == null
            || "false".equalsIgnoreCase(System.getProperty("pilot.recovery.watchdog"))) {
            return;
        }
        try {
            Instant now = clock.instant();
            for (Session session : sessions.list()) {
                sweepStaleSession(session, now);
            }
        } catch (RuntimeException e) {
            log.warn("运行期收敛失败", e);
        }
    }

    /** 先确认本机没有在跑，再查有没有其他实例还在按时续租。 */
    private void sweepStaleSession(Session session, Instant now) {
        if (!inFlight(session) || registry.activeRun(session.id()).isPresent()) return;
        Optional<RunCheckpoint> checkpoint = tracker.current(session.id());
        if (checkpoint.isPresent() && checkpoint.get().leaseActive(now)) return;
        String runId = checkpoint.map(RunCheckpoint::runId).orElse("run_recovered-" + UUID.randomUUID());
        recoverInterruptedSnapshotQuietly(runId);
        closeSession(session.id(), runId, STALE_HEARTBEAT_MESSAGE);
    }

    /** 快照恢复失败也要继续结束挂起的会话，避免界面一直显示执行中。 */
    private void recoverInterruptedSnapshotQuietly(String runId) {
        if (snapshots == null) return;
        try {
            snapshots.recoverInterruptedRun(runId);
        } catch (RuntimeException e) {
            log.warn("恢复中断运行 {} 的文件快照失败，将继续收敛会话状态：{}", runId, e.getMessage());
        }
    }

    /** 先处理上次中断留下的状态，最后才尝试重启未完成的目标。 */
    private void recover() {
        Instant now = clock.instant();
        Set<String> interruptedRunIds = new HashSet<>();
        Set<String> runningInterruptedSessions = new LinkedHashSet<>();

        // 找出没写结束记录的运行和还停在进行中的会话。
        convergeInterruptedSessions(now, interruptedRunIds, runningInterruptedSessions);
        if (tracker != null) {
            for (RunCheckpoint checkpoint : tracker.resumable()) {
                interruptedRunIds.add(checkpoint.runId());
            }
        }
        convergeSnapshots(interruptedRunIds);

        // 处理旧检查点留下的租约，记下本次接手了哪些任务。
        TrackerRecovery trackerRecovery = recoverTrackerAfterRestart();

        // 最后才考虑启动新一轮，避免上面清理旧记录时把新任务也当成中断。
        AutoResumeSummary resumeSummary = isAutoResumeGoalsEnabled()
            ? autoResumeInterruptedGoals(runningInterruptedSessions, now) : AutoResumeSummary.NONE;
        recordRecoveryReport(trackerRecovery.getEntries(), trackerRecovery.getFailure(), resumeSummary);
    }

    /** 检查点恢复失败时带回出错原因，报告里不能把失败写成无任务需要恢复。 */
    private TrackerRecovery recoverTrackerAfterRestart() {
        if (tracker == null) return new TrackerRecovery(List.of(), null);
        try {
            return new TrackerRecovery(tracker.recoverAfterRestart(), null);
        } catch (RuntimeException e) {
            log.warn("启动恢复检查点失败", e);
            return new TrackerRecovery(List.of(), "检查点恢复失败：" + e.getMessage());
        }
    }

    /** 运行记录和会话状态可能只来得及写一边，两边都要查。 */
    private void convergeInterruptedSessions(Instant now, Set<String> interruptedRunIds,
        Set<String> runningInterruptedSessions) {
        List<InterruptedRun> interrupted = runs.markInterrupted(now);
        Set<String> handled = new HashSet<>();
        for (InterruptedRun run : interrupted) {
            interruptedRunIds.add(run.runId());
            // 空白或非进行中会话跳过补中断，避免界面凭空出现可继续卡片
            Optional<Session> found = sessions.find(run.sessionId());
            if (found.isEmpty() || !inFlight(found.get())) {
                continue;
            }
            // 等审批的会话也要标为中断，但不能当作用户已经同意而自动继续。
            if (found.get().status() == SessionStatus.RUNNING) {
                runningInterruptedSessions.add(run.sessionId());
            }
            handled.add(run.sessionId());
            closeSession(run.sessionId(), run.runId(), MESSAGE);
        }

        // 可能只写了会话状态，来不及写运行记录，补查时跳过已经处理过的会话。
        for (Session session : sessions.list()) {
            if (session.status().terminal() || handled.contains(session.id()) || !inFlight(session)) {
                continue;
            }
            if (session.status() == SessionStatus.RUNNING) {
                runningInterruptedSessions.add(session.id());
            }
            String runId =
                tracker == null ? null : tracker.current(session.id()).map(RunCheckpoint::runId).orElse(null);
            if (runId != null) {
                interruptedRunIds.add(runId);
            }
            closeSession(session.id(), runId == null ? "run_recovered-" + UUID.randomUUID() : runId, MESSAGE);
        }
    }

    /** 补全中断时没来得及收尾的文件快照，让用户之后仍能回滚。 */
    private void convergeSnapshots(Set<String> interruptedRunIds) {
        if (snapshots == null || interruptedRunIds.isEmpty()) {
            return;
        }
        try {
            int converged = snapshots.recoverAllInterruptedRuns(interruptedRunIds);
            if (converged > 0) {
                log.info("已收敛 {} 个崩溃中断运行的文件快照，检查点可继续回退", converged);
            }
        } catch (RuntimeException e) {
            log.warn("崩溃中断快照收敛失败", e);
        }
    }

    /** 给诊断页留下本次启动的恢复清单和续跑情况。 */
    private void recordRecoveryReport(List<RunStateTracker.RecoveryEntry> entries, String trackerFailure,
        AutoResumeSummary resumeSummary) {
        if (tracker == null || report == null) {
            return;
        }
        // 检查点没读出来时优先展示错误，否则空清单容易让人误以为没发生中断。
        if (trackerFailure != null) {
            report.record(tracker.instanceId(), List.of(), trackerFailure);
            return;
        }
        String note = entries.isEmpty() ? "没有需要接管的遗留运行" : "已收敛 " + entries.size() + " 个遗留运行";
        // 没有触发自动续跑或拦截时，不往报告里追加空统计。
        if (resumeSummary.getResumed() > 0 || resumeSummary.getCircuitBroken() > 0) {
            note += "；Goal 自动续跑 " + resumeSummary.getResumed() + " 个，崩溃环熔断 " + resumeSummary.getCircuitBroken() + " 个";
        }
        report.record(tracker.instanceId(), entries, note);
        log.info("启动恢复完成：{}", note);
    }

    /** 逐个检查上次正在执行的会话，只有符合条件的目标任务才尝试续跑。 */
    private AutoResumeSummary autoResumeInterruptedGoals(Set<String> candidates, Instant now) {
        if (resumeLauncher == null || taskControls == null || candidates.isEmpty()) {
            return AutoResumeSummary.NONE;
        }
        GoalResumeCircuitBreaker breaker = activeCircuitBreaker();
        int resumed = 0;
        int circuitBroken = 0;
        for (String sessionId : candidates) {
            if (!isAutoResumableGoal(sessionId)) {
                continue;
            }
            // 先把这次机会记下来，避免刚发起续跑进程又退出，重启后从零计数。
            GoalResumeCircuitBreaker.Decision decision = breaker.evaluateAndRecord(sessionId, now);
            if (!decision.allowed()) {
                circuitBroken++;
                log.warn("会话 {} 已触发重启自动续跑熔断，保持 INTERRUPTED 等待人工介入：{}", sessionId, decision.reason());
                continue;
            }
            log.info("会话 {} 满足重启后 Goal 自动续跑条件（第 {}/{} 次），正在触发续跑", sessionId, decision.attempt(),
                decision.maxAttempts());
            // 某个会话启动失败只记下这次异常，其他目标仍有机会继续。
            try {
                resumeLauncher.accept(sessionId);
                resumed++;
            } catch (RuntimeException failure) {
                log.warn("触发会话 {} 重启后自动续跑失败：{}", sessionId, failure.getMessage());
            }
        }
        return new AutoResumeSummary(resumed, circuitBroken);
    }

    /** 已完成、暂停、在等用户回答或已无法推进的目标都要留给人处理。 */
    private boolean isAutoResumableGoal(String sessionId) {
        TaskControlService.TaskContract task;
        try {
            task = taskControls.load(sessionId);
        } catch (RuntimeException failure) {
            log.warn("读取会话 {} 任务状态失败，跳过重启自动续跑：{}", sessionId, failure.getMessage());
            return false;
        }
        if (task == null || task.execution() == null || !ExecutionMode.GOAL.is(task.execution().mode())) {
            return false;
        }
        // TaskControlRecovery 可能在同一次启动中先于本组件把 ACTIVE 改为 INTERRUPTED；两者均代表重启前活跃未完成
        if (!WireEnum.in(task.status(), TaskControlStatus.ACTIVE, TaskControlStatus.INTERRUPTED)) {
            return false;
        }
        return !WireEnum.in(task.execution().phase(), ExecutionPhase.VERIFIED, ExecutionPhase.NEED_INPUT,
            ExecutionPhase.WAIT, ExecutionPhase.BLOCKED, ExecutionPhase.IMPOSSIBLE, ExecutionPhase.NO_PROGRESS);
    }

    /** 多个会话共用同一份续跑记录，第一次用到时才按当前限制创建。 */
    private synchronized GoalResumeCircuitBreaker activeCircuitBreaker() {
        if (circuitBreaker == null) {
            circuitBreaker =
                new GoalResumeCircuitBreaker(dataDir == null ? null : dataDir.file("recovery", "goal-auto-resume.json"),
                    mapper, maxAutoResumes, rapidCrashWindowSeconds, rapidCrashThreshold);
        }
        return circuitBreaker;
    }

    /** 仅正在运行或等待审批的非空白会话可能被重启打断。 */
    private static boolean inFlight(Session session) {
        return !session.isBlank()
            && (session.status() == SessionStatus.RUNNING || session.status() == SessionStatus.WAITING_APPROVAL);
    }

    /** 补发一条可恢复的中断事件，让会话和界面一起离开执行中状态。 */
    private void closeSession(String sessionId, String runId, String message) {
        try {
            sessions.publish(sessionId, runId, new RunFailed(RunFailureCode.INTERRUPTED, message, true));
            log.warn("会话 {} 上次运行 {} 未正常结束，已补 run.failed(INTERRUPTED) 收敛为中断", sessionId, runId);
        } catch (RuntimeException e) {
            log.warn("收敛会话 {} 的中断状态失败：{}", sessionId, e.toString());
        }
    }
}
