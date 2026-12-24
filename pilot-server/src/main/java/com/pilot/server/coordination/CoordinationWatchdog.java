package com.pilot.server.coordination;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.pilot.core.coordination.DelegationPatrolRecord;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.coordination.SessionDelegation;
import com.pilot.core.coordination.SessionDelegationService;
import com.pilot.core.coordination.SessionDelegationStatus;
import com.pilot.core.coordination.WorkspaceEventDraft;
import com.pilot.core.coordination.WorkspaceEventPublisher;
import com.pilot.core.coordination.WorkspaceEventType;
import com.pilot.kit.util.Checks;
import com.pilot.server.coordination.SessionDelegationOrchestrator.PatrolSummary;
import com.pilot.server.settings.AutonomySettingsStore;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 定时查看有没有会话互相等待、占用过期或派出去的任务长时间没有动静。
 * 最近 50 次检查留在这里供排查，具体怎样催办和重试看 {@link DelegationPatrolEngine}。
 */
@Slf4j
@Component
public class CoordinationWatchdog {

    public static final int MAX_RECENT_PATROLS = 50; // 环形缓冲区保留的巡检记录上限
    public static final long DEFAULT_INTERVAL_MS = 15_000L; // 默认定时巡检间隔（毫秒）
    public static final long DEFAULT_STALL_TIMEOUT_SECONDS = 180L; // 默认停滞判定阈值（秒）

    /** 与前端 {@code WatchdogStatusPayload} 精确对齐的 11 字段状态快照。 */
    public record WatchdogStatus(boolean enabled, long intervalMs, long stallTimeoutSeconds, String lastPatrolAt,
        long totalPatrols, int activeDelegations, int stalledDelegations, long totalNudges, long totalAutoRetries,
        long totalMasterWakeups, List<DelegationPatrolRecord> recentPatrols) {
    }

    private final SessionCoordinationService coordination; // 跨会话协调服务
    private final SessionDelegationOrchestrator orchestrator; // 可选和页面共用同一套委派规则
    private final SessionDelegationService delegations; // 可选委派状态服务
    private final WorkspaceEventPublisher events; // 可选工作区事件发布器
    private final long intervalMs; // 兜底巡检间隔（毫秒）
    private final long stallTimeoutSeconds; // 兜底停滞阈值（秒）
    private final Clock clock; // 时钟来源
    private volatile AutonomySettingsStore autonomySettings; // 可选动态自治配置存储

    private final Object stateLock = new Object(); // 巡检统计与环形队列锁
    private final Deque<DelegationPatrolRecord> recentPatrols = new ArrayDeque<>(); // 最近巡检记录环形队列
    private Instant lastPatrolAt; // 最近一次完整巡检时间
    private Instant lastScheduledPatrolAt; // 最近一次定时巡检触发时间
    private long totalPatrols; // 累计巡检次数
    private long totalNudges; // 累计停滞催办次数
    private long totalAutoRetries; // 累计自动重试次数
    private long totalMasterWakeups; // 累计主会话唤醒次数

    @Autowired
    public CoordinationWatchdog(SessionCoordinationService coordination, SessionDelegationOrchestrator orchestrator,
        SessionDelegationService delegations, WorkspaceEventPublisher events,
        @Value("${pilot.coordination.watchdog-ms:15000}") long intervalMs,
        @Value("${pilot.coordination.stall-timeout-seconds:180}") long stallTimeoutSeconds) {
        this(coordination, orchestrator, delegations, events, intervalMs, stallTimeoutSeconds, Clock.systemUTC());
    }

    /** 兼容旧单测：仅检查跨会话协调状态。 */
    public CoordinationWatchdog(SessionCoordinationService coordination) {
        this(coordination, null, null, null, DEFAULT_INTERVAL_MS, DEFAULT_STALL_TIMEOUT_SECONDS, Clock.systemUTC());
    }

    public CoordinationWatchdog(SessionCoordinationService coordination, SessionDelegationOrchestrator orchestrator,
        SessionDelegationService delegations, WorkspaceEventPublisher events, long intervalMs, long stallTimeoutSeconds,
        Clock clock) {
        this.coordination = Checks.isNotNull(coordination, "coordination 不能为空");
        this.orchestrator = orchestrator;
        this.delegations = delegations;
        this.events = events;
        this.intervalMs = AutonomySettingsStore.clampWatchdogIntervalMs(intervalMs);
        this.stallTimeoutSeconds = AutonomySettingsStore.clampStallTimeoutSeconds(stallTimeoutSeconds);
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Autowired(required = false)
    void useAutonomySettings(AutonomySettingsStore autonomySettings) {
        this.autonomySettings = autonomySettings;
    }

    public CoordinationWatchdog withAutonomySettings(AutonomySettingsStore autonomySettings) {
        this.autonomySettings = autonomySettings;
        return this;
    }

    /** 定时器会频繁唤醒，是否真要检查由用户当前设定的间隔决定。 */
    @Scheduled(fixedDelayString = "${pilot.coordination.watchdog-tick-ms:5000}",
        initialDelayString = "${pilot.coordination.watchdog-tick-ms:5000}")
    public void patrol() {
        if (!isEnabled()) {
            return;
        }
        Instant now = clock.instant();
        long effectiveIntervalMs = currentIntervalMs();
        // 查询和记录本次开始时间放在一起，避免重复触发。
        synchronized (stateLock) {
            if (withinPatrolCooldown(now, effectiveIntervalMs)) return;
            lastScheduledPatrolAt = now;
        }
        // 巡检期间可能要查会话或发消息，不能一直占着读状态的锁。
        try {
            runPatrol(false);
        } catch (RuntimeException e) {
            log.warn("协调看门狗巡检失败", e);
        }
    }

    /** 系统时间往回调过时允许立即再查，免得一直等到旧时间点。 */
    private boolean withinPatrolCooldown(Instant now, long effectiveIntervalMs) {
        if (lastScheduledPatrolAt == null) return false;
        Duration elapsed = Duration.between(lastScheduledPatrolAt, now);
        return !elapsed.isNegative() && elapsed.toMillis() < effectiveIntervalMs;
    }

    /** 立即触发一次完整巡检并返回最新巡检记录。 */
    public DelegationPatrolRecord patrolNow() {
        return runPatrol(true);
    }

    /** 页面需要同时看到当前设置、仍在执行的委派数和最近几轮的巡检结果。 */
    public WatchdogStatus status() {
        int activeCount = 0;
        int stalledCount = 0;
        // 当前有多少委派停滞要从最新列表里查，不能拿历史巡检的累计数代替。
        if (delegations != null) {
            List<SessionDelegation> active = delegations.listActive();
            activeCount = active.size();
            stalledCount = (int)active.stream().filter(d -> d.status() == SessionDelegationStatus.STALLED).count();
        }
        boolean enabled = isEnabled();
        long effectiveIntervalMs = currentIntervalMs();
        long effectiveStallTimeoutSeconds = currentStallTimeoutSeconds();
        // 一次取出最近记录和累计次数，避免两者分属不同轮次。
        synchronized (stateLock) {
            return new WatchdogStatus(enabled, effectiveIntervalMs, effectiveStallTimeoutSeconds,
                lastPatrolAt == null ? null : lastPatrolAt.toString(), totalPatrols, activeCount, stalledCount,
                totalNudges, totalAutoRetries, totalMasterWakeups, List.copyOf(recentPatrols));
        }
    }

    /** 系统属性显式关闭时优先，否则跟随界面里的开关。 */
    public boolean isEnabled() {
        if ("false".equalsIgnoreCase(System.getProperty("pilot.coordination.watchdog"))) {
            return false;
        }
        AutonomySettingsStore store = autonomySettings;
        return store == null || store.read().watchdogEnabled();
    }

    private long currentIntervalMs() {
        AutonomySettingsStore store = autonomySettings;
        return store != null ? store.read().watchdogIntervalMs() : intervalMs;
    }

    private long currentStallTimeoutSeconds() {
        AutonomySettingsStore store = autonomySettings;
        return store != null ? store.read().stallTimeoutSeconds() : stallTimeoutSeconds;
    }

    private boolean currentAutoWakeMaster() {
        AutonomySettingsStore store = autonomySettings;
        return store == null || store.read().autoWakeMaster();
    }

    /** 把跨会话占用和已派出任务一起检查，汇成一条巡检记录。 */
    private DelegationPatrolRecord runPatrol(boolean manualTrigger) {
        long startedNanos = System.nanoTime();
        // 先清理过期占用并检查相互等待，再看执行中的委派是否需要催办或重试。
        SessionCoordinationService.WatchdogReport coordReport = coordination.patrol();
        PatrolSummary delReport = orchestrator == null ? PatrolSummary.empty()
            : orchestrator.patrolDelegations(Duration.ofSeconds(currentStallTimeoutSeconds()), currentAutoWakeMaster());
        long durationMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
        Instant now = clock.instant();
        String summary = formatSummary(coordReport, delReport, manualTrigger);
        DelegationPatrolRecord record = new DelegationPatrolRecord(now, durationMs, coordReport.sweptCount(),
            coordReport.deadlockCount(), coordReport.stalledSessionCount(), delReport.delegationsChecked(),
            delReport.nudgesSent(), delReport.autoRetriesTriggered(), delReport.masterWakeupsTriggered(), summary);

        // 每次都留记录用于排查，定时检查没发现变化就不反复推送。
        recordPatrol(record);
        boolean hasActivity = record.sweptClaimsAndRequests() > 0 || record.deadlocksDetected() > 0
            || record.stalledSessionsDetected() > 0 || record.nudgesSent() > 0 || record.autoRetriesTriggered() > 0
            || record.masterWakeupsTriggered() > 0;
        if (hasActivity) {
            log.info("协调看门狗巡检：{}", summary);
        }
        // 用户主动点了巡检，即便一切正常也要给出反馈。
        if (manualTrigger || hasActivity) {
            publishPatrolEvents(record, delReport.affectedWorkspaces());
        }
        return record;
    }

    /** 累计次数一直保留，明细只留最近几次，新记录排在最前。 */
    private void recordPatrol(DelegationPatrolRecord record) {
        synchronized (stateLock) {
            lastPatrolAt = record.timestamp();
            totalPatrols++;
            totalNudges += record.nudgesSent();
            totalAutoRetries += record.autoRetriesTriggered();
            totalMasterWakeups += record.masterWakeupsTriggered();
            recentPatrols.addFirst(record);
            while (recentPatrols.size() > MAX_RECENT_PATROLS) {
                recentPatrols.removeLast();
            }
        }
    }

    /** 把同一轮的统计发给有关工作区，方便页面及时更新。 */
    private void publishPatrolEvents(DelegationPatrolRecord record, List<String> affectedWorkspaces) {
        if (events == null) {
            return;
        }
        Map<String, String> details = Map.of("delegationsChecked", Integer.toString(record.delegationsChecked()),
            "nudgesSent", Integer.toString(record.nudgesSent()), "autoRetriesTriggered",
            Integer.toString(record.autoRetriesTriggered()), "masterWakeupsTriggered",
            Integer.toString(record.masterWakeupsTriggered()), "swept",
            Integer.toString(record.sweptClaimsAndRequests()));
        Set<ScopeTarget> targets = collectEventTargets(affectedWorkspaces);
        // 没有关联目录时仍然留一条不绑定项目的巡检消息。
        if (targets.isEmpty()) {
            publishQuietly(new WorkspaceEventDraft(WorkspaceEventType.WATCHDOG_PATROL, null, "watchdog", null,
                record.summary(), details));
            return;
        }
        // 有明确归属时分别带上项目和目录，订阅方才能按范围筛选。
        for (ScopeTarget target : targets) {
            publishQuietly(new WorkspaceEventDraft(WorkspaceEventType.WATCHDOG_PATROL, target.getProjectId(),
                target.getSessionId(), target.getDirectory(), record.summary(), details));
        }
    }

    /** 先找当前仍在执行的委派，再补上本轮有变化却已不在活跃列表里的工作区。 */
    private Set<ScopeTarget> collectEventTargets(List<String> affectedWorkspaces) {
        Set<ScopeTarget> targets = new LinkedHashSet<>();
        Set<String> coveredDirs = new LinkedHashSet<>();
        collectActiveDelegationTargets(targets, coveredDirs);
        for (String workspace : affectedWorkspaces) {
            if (workspace != null && !workspace.isBlank() && !coveredDirs.contains(workspace)) {
                targets.add(new ScopeTarget(null, "watchdog", workspace));
            }
        }
        return targets;
    }

    /** 已知执行中的委派归属时，用主会话的项目和会话号通知它。 */
    private void collectActiveDelegationTargets(Set<ScopeTarget> targets, Set<String> coveredDirs) {
        if (delegations == null) return;
        for (SessionDelegation item : delegations.listActive()) {
            String dir = item.workspace().isBlank() ? null : item.workspace();
            targets.add(new ScopeTarget(item.projectId(), item.masterSessionId(), dir));
            if (dir != null) coveredDirs.add(dir);
        }
    }

    private void publishQuietly(WorkspaceEventDraft draft) {
        try {
            events.publish(draft);
        } catch (RuntimeException e) {
            log.debug("发布看门狗巡检事件失败：{}", e.getMessage());
        }
    }

    /** 同一段统计会写进巡检历史和通知，开头标清是谁触发的。 */
    private static String formatSummary(SessionCoordinationService.WatchdogReport coord, PatrolSummary del,
        boolean manual) {
        String prefix = manual ? "手动巡检" : "定时巡检";
        return prefix + "：检查委派 " + del.delegationsChecked() + " 项，催办 " + del.nudgesSent() + " 次，重试 "
            + del.autoRetriesTriggered() + " 次，唤醒主会话 " + del.masterWakeupsTriggered() + " 次，清理协调 " + coord.sweptCount()
            + " 条，死锁 " + coord.deadlockCount() + " 项，停滞会话 " + coord.stalledSessionCount() + " 个";
    }

    @Getter
    @EqualsAndHashCode
    private static class ScopeTarget {
        private final String projectId; // 项目主键
        private final String sessionId; // 目标会话主键
        private final String directory; // 工作区目录路径

        ScopeTarget(String projectId, String sessionId, String directory) {
            this.projectId = projectId;
            this.sessionId = sessionId;
            this.directory = directory;
        }
    }
}
