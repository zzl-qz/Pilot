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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import com.pilot.server.coordination.SessionDelegationOrchestrator.PatrolSummary;
import com.pilot.server.settings.AutonomySettingsStore;

/**
 * 跨会话协调与多会话委派主动看门狗。
 *
 * <p>每次巡检同时执行 {@link SessionCoordinationService#patrol()}（清理过期占用/死锁/停滞会话）与
 * {@link SessionDelegationOrchestrator#patrolDelegations}（停滞催办、有界自愈与去重自动唤醒主会话），
 * 将最近 50 条巡检记录保存在环形队列中，并仅在有实质动作或手工触发时发布 {@code watchdog.patrol} 事件，
 * 避免空转刷屏前端。
 */
@Component
public class CoordinationWatchdog {
    private static final Logger log = LoggerFactory.getLogger(CoordinationWatchdog.class);
    public static final int MAX_RECENT_PATROLS = 50;
    public static final long DEFAULT_INTERVAL_MS = 15_000L;
    public static final long DEFAULT_STALL_TIMEOUT_SECONDS = 180L;

    /** 与前端 {@code WatchdogStatusPayload} 精确对齐的 11 字段状态快照。 */
    public record WatchdogStatus(boolean enabled, long intervalMs, long stallTimeoutSeconds, String lastPatrolAt,
        long totalPatrols, int activeDelegations, int stalledDelegations, long totalNudges, long totalAutoRetries,
        long totalMasterWakeups, List<DelegationPatrolRecord> recentPatrols) {
    }

    private final SessionCoordinationService coordination;
    private final SessionDelegationOrchestrator orchestrator;
    private final SessionDelegationService delegations;
    private final WorkspaceEventPublisher events;
    private final long intervalMs;
    private final long stallTimeoutSeconds;
    private final Clock clock;
    private volatile AutonomySettingsStore autonomySettings;

    private final Object stateLock = new Object();
    private final Deque<DelegationPatrolRecord> recentPatrols = new ArrayDeque<>();
    private Instant lastPatrolAt;
    private Instant lastScheduledPatrolAt;
    private long totalPatrols;
    private long totalNudges;
    private long totalAutoRetries;
    private long totalMasterWakeups;

    @Autowired
    public CoordinationWatchdog(SessionCoordinationService coordination, SessionDelegationOrchestrator orchestrator,
        SessionDelegationService delegations, WorkspaceEventPublisher events,
        @Value("${pilot.coordination.watchdog-ms:15000}") long intervalMs,
        @Value("${pilot.coordination.stall-timeout-seconds:180}") long stallTimeoutSeconds) {
        this(coordination, orchestrator, delegations, events, intervalMs, stallTimeoutSeconds, Clock.systemUTC());
    }

    /** 兼容旧单测：只检查跨会话协调表。 */
    public CoordinationWatchdog(SessionCoordinationService coordination) {
        this(coordination, null, null, null, DEFAULT_INTERVAL_MS, DEFAULT_STALL_TIMEOUT_SECONDS, Clock.systemUTC());
    }

    public CoordinationWatchdog(SessionCoordinationService coordination, SessionDelegationOrchestrator orchestrator,
        SessionDelegationService delegations, WorkspaceEventPublisher events, long intervalMs, long stallTimeoutSeconds,
        Clock clock) {
        this.coordination = coordination;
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
            if (lastScheduledPatrolAt != null) {
                Duration elapsed = Duration.between(lastScheduledPatrolAt, now);
                if (!elapsed.isNegative() && elapsed.toMillis() < effectiveIntervalMs) {
                    return;
                }
            }
            lastScheduledPatrolAt = now;
        }
        try {
            runPatrol(false);
        } catch (RuntimeException e) {
            log.warn("协调看门狗巡检失败", e);
        }
    }

    /** 立即触发一次完整巡检并返回最新巡检记录（供 REST 与 delegate_session 工具调用）。 */
    public DelegationPatrolRecord patrolNow() {
        return runPatrol(true);
    }

    /** 返回与前端 {@code WatchdogStatusPayload} 精确对齐的 11 字段健康快照。 */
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
        Map<String,
            String> details = Map.of("delegationsChecked", Integer.toString(record.delegationsChecked()), "nudgesSent",
                Integer.toString(record.nudgesSent()), "autoRetriesTriggered",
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
            publishQuietly(new WorkspaceEventDraft(WorkspaceEventType.WATCHDOG_PATROL, target.projectId(),
                target.sessionId(), target.directory(), record.summary(), details));
        }
    }

    private record ScopeTarget(String projectId, String sessionId, String directory) {
    }

    private Set<ScopeTarget> collectEventTargets(List<String> affectedWorkspaces) {
        Set<ScopeTarget> targets = new LinkedHashSet<>();
        Set<String> coveredDirs = new LinkedHashSet<>();
        if (delegations != null) {
            for (SessionDelegation item : delegations.listActive()) {
                String dir = item.workspace().isBlank() ? null : item.workspace();
                targets.add(new ScopeTarget(item.projectId(), item.masterSessionId(), dir));
                if (dir != null) {
                    coveredDirs.add(dir);
                }
            }
        }
        for (String workspace : affectedWorkspaces) {
            if (workspace != null && !workspace.isBlank() && !coveredDirs.contains(workspace)) {
                targets.add(new ScopeTarget(null, "watchdog", workspace));
            }
        }
        return targets;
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
}
