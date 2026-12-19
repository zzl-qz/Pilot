package com.pilot.server.run;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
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
import com.pilot.server.settings.AutonomySettingsStore;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 启动时的状态收敛：进程重启后，上一次运行不可能继续，必须把「运行」和「会话」一起收敛。
 *
 * <p>只改 runs 表是不够的——会话状态由事件驱动，缺了 {@code run.failed} 事件，
 * 会话会永远停在 RUNNING，客户端回放历史后一直显示「正在处理」。
 * 这里对每个被中断的运行补一条 {@code RunFailed("INTERRUPTED")}，事件驱动状态迁移到
 * {@code SessionStatus.INTERRUPTED}，界面即可显示「已中断 · 可继续」。
 *
 * <p>第二轮收敛检查点：释放上次遗留的租约、把状态标成 INTERRUPTED，并记录「停在第几步、
 * 下一步是什么」。默认只做安全接管准备，不自动重放工具调用；当显式开启
 * {@code pilot.recovery.auto-resume-goals=true} 且注入了 {@code resumeLauncher} 时，
 * 才对活跃未完成的 {@code GOAL} 会话在持久化崩溃环熔断保护下触发有界自动续跑。
 */
@Component
@org.springframework.context.annotation.DependsOn("historyEditCoordinator")
@Slf4j
public class InterruptedRunRecovery implements SmartInitializingSingleton {
    private com.pilot.server.store.DataMaintenance maintenance = new com.pilot.server.store.DataMaintenance();
    private PilotDataDir dataDir;

    @Autowired
    void useMaintenance(PilotDataDir dataDir) {
        this.dataDir = dataDir;
        this.maintenance = dataDir.maintenance();
    }

    private static final String MESSAGE = "服务重启导致本次运行中断，对话记忆已保留，可点「继续执行」接着跑。";

    private final RunRepository runs;
    private final SessionService sessions;
    private final RunStateTracker tracker;
    private final RecoveryReportService report;
    private RunRegistry registry;
    private com.pilot.server.workspace.RunSnapshotService snapshots;
    private TaskControlService taskControls;
    private ObjectMapper mapper;
    private Consumer<String> resumeLauncher;
    private GoalResumeCircuitBreaker circuitBreaker;
    private AutonomySettingsStore autonomySettings;
    private Clock clock = Clock.systemUTC();
    private boolean autoResumeGoals = true;
    private Boolean autoResumeOverride;
    private int maxAutoResumes = GoalResumeCircuitBreaker.DEFAULT_MAX_AUTO_RESUMES;
    private long rapidCrashWindowSeconds = GoalResumeCircuitBreaker.DEFAULT_RAPID_CRASH_WINDOW_SECONDS;
    private int rapidCrashThreshold = GoalResumeCircuitBreaker.DEFAULT_RAPID_CRASH_THRESHOLD;

    @Autowired(required = false)
    void useRegistry(RunRegistry registry) {
        this.registry = registry;
    }

    @Autowired(required = false)
    void useSnapshots(com.pilot.server.workspace.RunSnapshotService snapshots) {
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

    /** 兼容测试与无检查点场景。 */
    public InterruptedRunRecovery(RunRepository runs, SessionService sessions) {
        this(runs, sessions, null, null);
    }

    @Autowired
    public InterruptedRunRecovery(RunRepository runs, SessionService sessions, RunStateTracker tracker,
        RecoveryReportService report) {
        this.runs = runs;
        this.sessions = sessions;
        this.tracker = tracker;
        this.report = report;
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

    /** 在 Web 服务开始接收请求前处理旧状态，避免把刚刚续跑的任务也标为中断。 */
    @Override
    public void afterSingletonsInstantiated() {
        try (var activity = maintenance.activity()) {
            recover();
        }
    }

    private record AutoResumeSummary(int resumed, int circuitBroken) {
        static final AutoResumeSummary NONE = new AutoResumeSummary(0, 0);
    }

    private void recover() {
        Instant now = clock.instant();
        List<InterruptedRun> interrupted = runs.markInterrupted(now);
        Set<String> handled = new HashSet<>();
        Set<String> interruptedRunIds = new HashSet<>();
        Set<String> runningInterruptedSessions = new LinkedHashSet<>();
        for (InterruptedRun run : interrupted) {
            interruptedRunIds.add(run.runId());
            // 空白会话（从未发过消息）没有被中断的运行可言：给它补 run.failed 只会在界面上
            // 凭空造出一张「运行已中断 · 继续执行」的卡片，所以直接跳过，状态留原样。
            if (skippable(run.sessionId())) {
                continue;
            }
            if (isRunningSession(run.sessionId())) {
                runningInterruptedSessions.add(run.sessionId());
            }
            handled.add(run.sessionId());
            closeSession(run.sessionId(), run.runId());
        }
        // runs 表可能压根没有对应记录（例如 run 行没写成或事件丢失），仍要收敛会话状态
        for (Session session : sessions.list()) {
            if (session.status().terminal() || handled.contains(session.id()) || !inFlight(session)) {
                continue;
            }
            if (session.status() == SessionStatus.RUNNING) {
                runningInterruptedSessions.add(session.id());
            }
            // 有检查点时用检查点里的 runId，界面才能把「继续」关联到同一次运行
            String runId =
                tracker == null ? null : tracker.current(session.id()).map(RunCheckpoint::runId).orElse(null);
            if (runId != null) {
                interruptedRunIds.add(runId);
            }
            closeSession(session.id(), runId == null ? "run_recovered-" + UUID.randomUUID() : runId);
        }
        if (tracker != null) {
            for (RunCheckpoint checkpoint : tracker.resumable()) {
                interruptedRunIds.add(checkpoint.runId());
            }
        }
        if (snapshots != null && !interruptedRunIds.isEmpty()) {
            try {
                int converged = snapshots.recoverAllInterruptedRuns(interruptedRunIds);
                if (converged > 0) {
                    log.info("已收敛 {} 个崩溃中断运行的文件快照，检查点可继续回退", converged);
                }
            } catch (RuntimeException e) {
                log.warn("崩溃中断快照收敛失败", e);
            }
        }
        List<RunStateTracker.RecoveryEntry> entries = List.of();
        String trackerFailure = null;
        if (tracker != null) {
            try {
                entries = tracker.recoverAfterRestart();
            } catch (RuntimeException e) {
                log.warn("启动恢复检查点失败", e);
                trackerFailure = "检查点恢复失败：" + e.getMessage();
            }
        }
        // 必须在租约、快照和会话状态全部收敛完成后，再评估是否触发有界 Goal 自动续跑。
        AutoResumeSummary resumeSummary = isAutoResumeGoalsEnabled()
            ? autoResumeInterruptedGoals(runningInterruptedSessions, now) : AutoResumeSummary.NONE;
        if (tracker == null || report == null) {
            return;
        }
        if (trackerFailure != null) {
            report.record(tracker.instanceId(), List.of(), trackerFailure);
            return;
        }
        String note = entries.isEmpty() ? "没有需要接管的遗留运行" : "已收敛 " + entries.size() + " 个遗留运行";
        if (resumeSummary.resumed() > 0 || resumeSummary.circuitBroken() > 0) {
            note += "；Goal 自动续跑 " + resumeSummary.resumed() + " 个，崩溃环熔断 " + resumeSummary.circuitBroken() + " 个";
        }
        report.record(tracker.instanceId(), entries, note);
        log.info("启动恢复完成：{}", note);
    }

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
            GoalResumeCircuitBreaker.Decision decision = breaker.evaluateAndRecord(sessionId, now);
            if (!decision.allowed()) {
                circuitBroken++;
                log.warn("会话 {} 已触发重启自动续跑熔断，保持 INTERRUPTED 等待人工介入：{}", sessionId, decision.reason());
                continue;
            }
            log.info("会话 {} 满足重启后 Goal 自动续跑条件（第 {}/{} 次），正在触发续跑", sessionId, decision.attempt(),
                decision.maxAttempts());
            try {
                resumeLauncher.accept(sessionId);
                resumed++;
            } catch (RuntimeException failure) {
                log.warn("触发会话 {} 重启后自动续跑失败：{}", sessionId, failure.getMessage());
            }
        }
        return new AutoResumeSummary(resumed, circuitBroken);
    }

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
        // TaskControlRecovery 可能在同一次启动中先于本组件把 ACTIVE 改为 INTERRUPTED；两者均代表重启前活跃未完成。
        if (!WireEnum.in(task.status(), TaskControlStatus.ACTIVE, TaskControlStatus.INTERRUPTED)) {
            return false;
        }
        return !WireEnum.in(task.execution().phase(), ExecutionPhase.VERIFIED, ExecutionPhase.NEED_INPUT,
            ExecutionPhase.WAIT, ExecutionPhase.BLOCKED, ExecutionPhase.IMPOSSIBLE, ExecutionPhase.NO_PROGRESS);
    }

    private synchronized GoalResumeCircuitBreaker activeCircuitBreaker() {
        if (circuitBreaker == null) {
            circuitBreaker =
                new GoalResumeCircuitBreaker(dataDir == null ? null : dataDir.file("recovery", "goal-auto-resume.json"),
                    mapper, maxAutoResumes, rapidCrashWindowSeconds, rapidCrashThreshold);
        }
        return circuitBreaker;
    }

    /**
     * 运行期看门狗。启动收敛只跑一次；工作线程中途死掉、又没写终态事件时，界面会一直转圈。
     * 内存里已经没有这个会话的运行，而且租约也过期了，才补中断。正在跑的任务租约还在，不会被误关。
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
                if (!inFlight(session) || registry.activeRun(session.id()).isPresent()) {
                    continue;
                }
                var checkpoint = tracker.current(session.id());
                if (checkpoint.isPresent() && checkpoint.get().leaseActive(now)) {
                    continue;
                }
                String runId = checkpoint.map(RunCheckpoint::runId).orElse("run_recovered-" + UUID.randomUUID());
                if (snapshots != null) {
                    try {
                        snapshots.recoverInterruptedRun(runId);
                    } catch (RuntimeException ignored) {
                    }
                }
                closeSession(session.id(), runId, "运行长时间没有心跳，已中断。进度已保存，可点「继续执行」接着跑。");
            }
        } catch (RuntimeException e) {
            log.warn("运行期收敛失败", e);
        }
    }

    /** 会话有没有「正在进行中」的一轮：只有这种状态才可能被重启打断。 */
    private static boolean inFlight(Session session) {
        if (session.isBlank()) {
            return false;
        }
        return session.status() == SessionStatus.RUNNING || session.status() == SessionStatus.WAITING_APPROVAL;
    }

    private boolean isRunningSession(String sessionId) {
        return sessions.find(sessionId).map(session -> !session.isBlank() && session.status() == SessionStatus.RUNNING)
            .orElse(false);
    }

    /** 空白会话（或状态本来就不在进行中）跳过收敛：避免给从没跑过的对话补中断事件。 */
    private boolean skippable(String sessionId) {
        return sessions.find(sessionId).map(session -> !inFlight(session)).orElse(true);
    }

    private void closeSession(String sessionId, String runId) {
        closeSession(sessionId, runId, MESSAGE);
    }

    private void closeSession(String sessionId, String runId, String message) {
        try {
            sessions.publish(sessionId, runId, new RunFailed(RunFailureCode.INTERRUPTED, message, true));
            log.warn("会话 {} 上次运行 {} 未正常结束，已补 run.failed(INTERRUPTED) 收敛为中断", sessionId, runId);
        } catch (RuntimeException e) {
            log.warn("收敛会话 {} 的中断状态失败：{}", sessionId, e.toString());
        }
    }
}
