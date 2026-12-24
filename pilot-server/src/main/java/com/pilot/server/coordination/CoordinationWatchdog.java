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
 * 跨会话协调与多会话委派主动看门狗。
 *
 * <p>按周期联合执行协调清理与委派巡检，维护最近 50 条巡检环形记录，
 * 并仅在有实质动作或手动触发时发布 {@code watchdog.patrol} 事件避免刷屏。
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
    private final SessionDelegationOrchestrator orchestrator; // 可选多会话委派编排器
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

    @Scheduled(fixedDelayString = "${pilot.coordination.watchdog-tick-ms:5000}",
        initialDelayString = "${pilot.coordination.watchdog-tick-ms:5000}")
    public void patrol() {
        if (!isEnabled()) {
            return;
        }
        Instant now = clock.instant();
        long effectiveIntervalMs = currentIntervalMs();
        synchronized (stateLock) {
            if (withinPatrolCooldown(now, effectiveIntervalMs)) return;
            lastScheduledPatrolAt = now;
        }
        try {
            runPatrol(false);
        } catch (RuntimeException e) {
            log.warn("协调看门狗巡检失败", e);
        }
    }

    private boolean withinPatrolCooldown(Instant now, long effectiveIntervalMs) {
        if (lastScheduledPatrolAt == null) return false;
        Duration elapsed = Duration.between(lastScheduledPatrolAt, now);
        return !elapsed.isNegative() && elapsed.toMillis() < effectiveIntervalMs;
    }

    /** 立即触发一次完整巡检并返回最新巡检记录。 */
    public DelegationPatrolRecord patrolNow() {
        return runPatrol(true);
    }

    /** 返回与前端 {@code WatchdogStatusPayload} 对齐的 11 字段健康快照。 */
    public WatchdogStatus status() {
        int activeCount = 0;
        int stalledCount = 0;
        if (delegations != null) {
            List<SessionDelegation> active = delegations.listActive();
            activeCount = active.size();
            stalledCount = (int)active.stream().filter(d -> d.status() == SessionDelegationStatus.STALLED).count();
        }
        boolean enabled = isEnabled();
        long effectiveIntervalMs = currentIntervalMs();
        long effectiveStallTimeoutSeconds = currentStallTimeoutSeconds();
        synchronized (stateLock) {
            return new WatchdogStatus(enabled, effectiveIntervalMs, effectiveStallTimeoutSeconds,
                lastPatrolAt == null ? null : lastPatrolAt.toString(), totalPatrols, activeCount, stalledCount,
                totalNudges, totalAutoRetries, totalMasterWakeups, List.copyOf(recentPatrols));
        }
    }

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

    private DelegationPatrolRecord runPatrol(boolean manualTrigger) {
        long startedNanos = System.nanoTime();
        SessionCoordinationService.WatchdogReport coordReport = coordination.patrol();
        PatrolSummary delReport = orchestrator == null ? PatrolSummary.empty()
            : orchestrator.patrolDelegations(Duration.ofSeconds(currentStallTimeoutSeconds()), currentAutoWakeMaster());
        long durationMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
        Instant now = clock.instant();
        String summary = formatSummary(coordReport, delReport, manualTrigger);
        DelegationPatrolRecord record = new DelegationPatrolRecord(now, durationMs, coordReport.sweptCount(),
            coordReport.deadlockCount(), coordReport.stalledSessionCount(), delReport.delegationsChecked(),
            delReport.nudgesSent(), delReport.autoRetriesTriggered(), delReport.masterWakeupsTriggered(), summary);

        recordPatrol(record);
        boolean hasActivity = record.sweptClaimsAndRequests() > 0 || record.deadlocksDetected() > 0
            || record.stalledSessionsDetected() > 0 || record.nudgesSent() > 0 || record.autoRetriesTriggered() > 0
            || record.masterWakeupsTriggered() > 0;
        if (hasActivity) {
            log.info("协调看门狗巡检：{}", summary);
        }
        if (manualTrigger || hasActivity) {
            publishPatrolEvents(record, delReport.affectedWorkspaces());
        }
        return record;
    }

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
        if (targets.isEmpty()) {
            publishQuietly(new WorkspaceEventDraft(WorkspaceEventType.WATCHDOG_PATROL, null, "watchdog", null,
                record.summary(), details));
            return;
        }
        for (ScopeTarget target : targets) {
            publishQuietly(new WorkspaceEventDraft(WorkspaceEventType.WATCHDOG_PATROL, target.getProjectId(),
                target.getSessionId(), target.getDirectory(), record.summary(), details));
        }
    }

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
