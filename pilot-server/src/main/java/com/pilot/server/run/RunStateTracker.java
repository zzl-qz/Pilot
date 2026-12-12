package com.pilot.server.run;

import static com.pilot.core.session.model.RunCheckpoint.DEFAULT_LEASE;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunRetrying;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.repository.RunCheckpointRepository;
import com.pilot.core.util.Texts;
import com.pilot.core.util.WireEnum;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.StorageHealthService;

import lombok.extern.slf4j.Slf4j;

/**
 * 把运行推进过程写成可恢复的调度状态，并用租约防止重复接管。
 *
 * <p>事件流回答「发生过什么」，这里回答「现在在哪、下一步做什么、谁有权继续」。
 * 每次工具开始/结束、等待审批、重试都会更新检查点；运行结束时释放租约但保留记录，
 * 便于诊断「上次成功步骤」。
 *
 * <p>租约有效期为 {@value RunCheckpoint#DEFAULT_LEASE_SECONDS} 秒，每 {@value #HEARTBEAT_DELAY_MS} 毫秒续租。
 * 续租失败说明另一个实例已经接管或数据库不可写，
 * 此时停止在本实例上继续把状态当成权威，避免两边同时写同一会话。
 */
@Component
@Slf4j
public class RunStateTracker {
    private DataMaintenance maintenance = new DataMaintenance();

    @org.springframework.beans.factory.annotation.Autowired
    void useMaintenance(PilotDataDir dataDir) {
        this.maintenance = dataDir.maintenance();
    }

    public static final long LEASE_SECONDS = RunCheckpoint.DEFAULT_LEASE_SECONDS;
    private static final long HEARTBEAT_DELAY_MS = LEASE_SECONDS * 1_000L / 3;
    private static final long INITIAL_HEARTBEAT_DELAY_MS = LEASE_SECONDS * 1_000L / 2;

    /** 启动恢复时展示给用户的一条接管信息。 */
    public record RecoveryEntry(String runId, String sessionId, String step, String lastSuccessfulStep,
        String nextAction, String workspace, String leaseState, Instant updatedAt) {
    }

    private final RunCheckpointRepository repository;
    private final StorageHealthService storageHealth;
    private final String instanceId;
    private final ConcurrentMap<String, String> activeRuns = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> lostLeases = new ConcurrentHashMap<>();
    private static final int MAX_LOST_LEASES = 2048;
    private LongSupplier wallClock = System::currentTimeMillis;
    private volatile long lastHeartbeatMs = System.currentTimeMillis();

    @org.springframework.beans.factory.annotation.Autowired
    public RunStateTracker(RunCheckpointRepository repository,
        @Value("${pilot.instance.id:}") String configuredInstanceId, StorageHealthService storageHealth) {
        this.repository = repository;
        this.storageHealth = storageHealth;
        this.instanceId = configuredInstanceId == null || configuredInstanceId.isBlank()
            ? "pilot-" + UUID.randomUUID().toString().substring(0, 8) : configuredInstanceId.strip();
    }

    public RunStateTracker(RunCheckpointRepository repository, String configuredInstanceId) {
        this(repository, configuredInstanceId, new StorageHealthService());
    }

    public String instanceId() {
        return instanceId;
    }

    /** 新运行开始：先原子写入起点并抢占租约，绝不覆盖其他实例持有的活跃租约。 */
    public void begin(String sessionId, String runId, String workspace) {
        begin(sessionId, runId, workspace, RunCheckpoint.MODE_ACT, null, runId, List.of());
    }

    /** 新运行开始（带完整可恢复模式/技能/幂等账本组/延迟工具快照）。 */
    public void begin(String sessionId, String runId, String workspace, String executionMode, String skill,
        String journalGroupId, List<String> deferredTools) {
        Instant now = Instant.now();
        boolean claimed = false;
        try {
            RunCheckpoint initial = RunCheckpoint.start(runId, sessionId, workspace, instanceId, now, DEFAULT_LEASE,
                executionMode, skill, journalGroupId, deferredTools);
            if (!repository.claimStart(initial, now, DEFAULT_LEASE)) {
                recordLostLease(runId, "运行租约已由其他实例持有");
                throw new IllegalStateException("运行租约已被其他实例占用：" + runId);
            }
            claimed = true;
            activeRuns.put(runId, sessionId);
            repository.retirePriorForSession(sessionId, runId);
        } catch (RuntimeException e) {
            if (claimed) {
                try {
                    repository.releaseLease(runId, instanceId, RunCheckpoint.STATUS_FAILED, Instant.now());
                } catch (RuntimeException releaseFailure) {
                    e.addSuppressed(releaseFailure);
                }
            }
            persistenceFailure(runId, "写入运行检查点失败", e);
            throw e;
        }
    }

    /** 更新运行检查点里已激活的延迟工具集合，重启后可直接恢复 MCP/浏览器等工具可见性。 */
    public void updateDeferredTools(String runId, List<String> tools) {
        if (runId == null || runId.isBlank() || tools == null) {
            return;
        }
        try {
            repository.find(runId).ifPresent(existing -> {
                RunCheckpoint updated = existing.withDeferredTools(tools, Instant.now());
                if (!updated.deferredTools().equals(existing.deferredTools())) {
                    repository.save(updated);
                }
            });
        } catch (RuntimeException e) {
            log.debug("持久化延迟工具快照失败 {}: {}", runId, e.getMessage());
        }
    }

    /** 根据事件推进检查点；未知事件忽略。 */
    public void onEvent(String sessionId, String runId, SessionEvent event) {
        if (event == null || sessionId == null || runId == null || !affectsCheckpoint(event)) {
            // 文本增量占事件的绝大多数，且不改变调度状态：连读库都省掉
            return;
        }
        try {
            RunCheckpoint current = repository.find(runId)
                .orElseGet(() -> RunCheckpoint.start(runId, sessionId, null, instanceId, Instant.now(), DEFAULT_LEASE));
            Instant now = Instant.now();
            RunCheckpoint updated = switch (event) {
                case RunStarted ignored -> current.advance(current.step(), current.lastToolCallId(), "收到任务输入",
                    "请求模型决定下一步", RunCheckpoint.PHASE_MODEL, now);
                case ToolStarted started -> current.advance(current.step(), started.callId(),
                    current.lastSuccessfulStep(), "等待工具 " + started.name() + " 返回", RunCheckpoint.PHASE_TOOL, now);
                case ToolCompleted completed -> current.advance(current.step() + 1, completed.callId(),
                    "工具调用成功：" + Texts.oneLine(completed.resultSummary(), 120), "根据工具结果决定下一步", RunCheckpoint.PHASE_MODEL,
                    now);
                case ApprovalRequired approval ->
                    current.advance(current.step(), current.lastToolCallId(), current.lastSuccessfulStep(),
                        "等待用户批准 " + approval.name(), RunCheckpoint.PHASE_WAITING_APPROVAL, now);
                case ApprovalResolved ignored -> current.advance(current.step(), current.lastToolCallId(),
                    current.lastSuccessfulStep(), "继续执行已批准的工具", RunCheckpoint.PHASE_TOOL, now);
                case RunRetrying retrying ->
                    current.advance(current.step(), current.lastToolCallId(), current.lastSuccessfulStep(),
                        "等待模型恢复后重试（第 " + retrying.attempt() + " 次）", RunCheckpoint.PHASE_MODEL, now);
                case RunCompleted ignored -> current.advance(current.step(), current.lastToolCallId(), "本轮已完成",
                    "等待用户验收或下一轮输入", RunCheckpoint.PHASE_FINISHED, now).status(RunCheckpoint.STATUS_COMPLETED, now);
                case RunEnded ended -> current
                    .advance(current.step(), current.lastToolCallId(), "本轮结束：" + ended.outcome(),
                        ended.outcome().resumable() ? "可继续执行" : "按终态处理", RunCheckpoint.PHASE_FINISHED, now)
                    .status(ended.outcome().checkpointStatus(), now);
                case RunCancelled ignored ->
                    current.advance(current.step(), current.lastToolCallId(), "运行已被取消，进度与对话已保存", "确认后可继续执行",
                        RunCheckpoint.PHASE_FINISHED, now).status(RunCheckpoint.STATUS_INTERRUPTED, now);
                case RunFailed failed -> current.advance(current.step(), current.lastToolCallId(),
                    current.lastSuccessfulStep() == null ? "本轮未成功完成任何步骤" : current.lastSuccessfulStep(),
                    failed.retryable() ? "确认原因后可继续执行" : "按失败原因处理后重新开始", RunCheckpoint.PHASE_FINISHED, now)
                    .status(failed.retryable() ? RunCheckpoint.STATUS_INTERRUPTED : RunCheckpoint.STATUS_FAILED, now);
                // 文本增量等事件不影响调度状态：不写库，否则每个 token 都会产生一次落盘
                default -> null;
            };
            if (updated != null && !updated.equals(current)) {
                repository.save(updated);
            }
        } catch (RuntimeException e) {
            persistenceFailure(runId, "更新运行检查点失败", e);
        }
    }

    /** 运行结束时落终态并释放租约；记录保留用于诊断。 */
    public void finish(String sessionId, String runId, String status) {
        activeRuns.remove(runId);
        try {
            repository.releaseLease(runId, instanceId, terminalStatus(status), Instant.now());
        } catch (RuntimeException e) {
            persistenceFailure(runId, "释放运行租约失败", e);
        }
    }

    public Optional<RunCheckpoint> current(String sessionId) {
        try {
            return repository.activeForSession(sessionId);
        } catch (RuntimeException e) {
            persistenceFailure(null, "读取会话检查点失败", e);
            return Optional.empty();
        }
    }

    /** 读取会话最近一次检查点（优先活跃/可恢复项，否则取最新终态），供 /continue 保留执行模式与账本组。 */
    public Optional<RunCheckpoint> latest(String sessionId) {
        try {
            Optional<RunCheckpoint> active = repository.activeForSession(sessionId);
            return active.isPresent() ? active : repository.latestForSession(sessionId);
        } catch (RuntimeException e) {
            persistenceFailure(null, "读取会话最新检查点失败", e);
            return Optional.empty();
        }
    }

    /** 删除会话时清掉其检查点。 */
    public int forget(String sessionId) {
        return repository.deleteBySession(sessionId);
    }

    public Optional<RunCheckpoint> checkpoint(String runId) {
        try {
            return repository.find(runId);
        } catch (RuntimeException e) {
            persistenceFailure(runId, "读取运行检查点失败", e);
            return Optional.empty();
        }
    }

    public List<RunCheckpoint> resumable() {
        try {
            return repository.resumable();
        } catch (RuntimeException e) {
            persistenceFailure(null, "读取可恢复检查点失败", e);
            return List.of();
        }
    }

    /** 本实例是否已经失去该运行的租约；失去后不应继续把状态当成权威。 */
    public boolean leaseLost(String runId) {
        return lostLeases.containsKey(runId);
    }

    private synchronized void recordLostLease(String runId, String state) {
        if (lostLeases.size() >= MAX_LOST_LEASES) {
            lostLeases.keySet().stream().filter(key -> !activeRuns.containsKey(key)).findAny()
                .ifPresent(lostLeases::remove);
        }
        lostLeases.put(runId, state);
    }

    public String leaseState(String runId) {
        return lostLeases.get(runId);
    }

    /**
     * 启动恢复：把上次遗留的运行标记为中断并释放租约，返回可接管的运行清单。
     *
     * <p>不删除检查点：用户需要看到「上次做到哪一步、下一步本来要做什么」。
     *
     * <p>只上报「上次退出时确实在跑」的运行（RUNNING / PAUSED）。检查点被标成 INTERRUPTED
     * 说明上一次启动已经收敛过它，再报一次只是噪音——同一条记录会在每次启动时重复出现，
     * 让真正的新中断淹没在旧账里。这类检查点只顺手释放可能残留的租约，不进清单。
     */
    public List<RecoveryEntry> recoverAfterRestart() {
        Instant now = Instant.now();
        List<RecoveryEntry> entries = new ArrayList<>();
        for (RunCheckpoint checkpoint : resumable()) {
            if (activeRuns.containsKey(checkpoint.runId())) {
                continue;
            }
            boolean alreadyConverged = RunCheckpoint.STATUS_INTERRUPTED.equals(checkpoint.status());
            if (alreadyConverged && checkpoint.owner() == null) {
                continue;
            }
            String leaseState;
            try {
                boolean leasedByOther = checkpoint.leasedByOther(instanceId, now);
                if (leasedByOther && checkpoint.leaseActive(now)) {
                    continue;
                }
                if (!instanceId.equals(checkpoint.owner())
                    && !repository.claimLease(checkpoint.runId(), instanceId, now, DEFAULT_LEASE)) {
                    continue;
                }
                Instant releaseStamp = alreadyConverged ? checkpoint.updatedAt() : now;
                repository.releaseLease(checkpoint.runId(), instanceId, RunCheckpoint.STATUS_INTERRUPTED, releaseStamp);
                leaseState = checkpoint.owner() != null && !instanceId.equals(checkpoint.owner())
                    ? "上一个租约属于其他实例（" + checkpoint.owner() + "），已接管过期租约并收敛为中断" : "已释放本机遗留租约";
            } catch (RuntimeException e) {
                leaseState = "租约收敛失败：" + e.getMessage();
                persistenceFailure(checkpoint.runId(), "收敛运行租约失败", e);
            }
            if (alreadyConverged) {
                continue;
            }
            entries.add(new RecoveryEntry(checkpoint.runId(), checkpoint.sessionId(), "第 " + checkpoint.step() + " 步",
                checkpoint.lastSuccessfulStep(), checkpoint.nextAction(), checkpoint.workspace(), leaseState,
                checkpoint.updatedAt()));
            log.warn("运行 {}（会话 {}）上次未正常结束：{}，下一步：{}", checkpoint.runId(), checkpoint.sessionId(),
                checkpoint.lastSuccessfulStep(), checkpoint.nextAction());
        }
        return List.copyOf(entries);
    }

    /** 注入墙钟供休眠唤醒续租测试使用。 */
    void withWallClock(LongSupplier wallClock) {
        this.wallClock = wallClock;
        this.lastHeartbeatMs = wallClock.getAsLong();
    }

    /** 定期续租；失去租约时记录并停止把它当成独占运行。 */
    @Scheduled(fixedDelay = HEARTBEAT_DELAY_MS, initialDelay = INITIAL_HEARTBEAT_DELAY_MS)
    public void heartbeat() {
        maintenance.whenAvailable(this::renewLeases);
    }

    void renewLeases() {
        long nowMs = wallClock.getAsLong();
        long gapMs = Math.max(0L, nowMs - lastHeartbeatMs);
        lastHeartbeatMs = nowMs;
        if (activeRuns.isEmpty()) {
            return;
        }
        boolean wokeFromSleep = gapMs > LEASE_SECONDS * 1_000L;
        if (wokeFromSleep) {
            log.info("检测到系统休眠唤醒（距上次心跳约 {} 秒），立即续租 {} 个活跃运行", Math.max(1L, gapMs / 1_000L), activeRuns.size());
        }
        Instant now = Instant.ofEpochMilli(nowMs);
        for (var entry : activeRuns.entrySet()) {
            String runId = entry.getKey();
            try {
                if (repository.renewLease(runId, instanceId, now, DEFAULT_LEASE)) {
                    continue;
                }
                if (wokeFromSleep && repository.claimLease(runId, instanceId, now, DEFAULT_LEASE)) {
                    log.info("系统休眠唤醒后已重新接管本实例运行 {} 的租约", runId);
                    continue;
                }
                recordLostLease(runId, "租约已被其他实例接管或已过期");
                log.error("运行 {} 的租约已丢失，停止把本实例状态当成权威", runId);
            } catch (RuntimeException e) {
                persistenceFailure(runId, "续租失败", e);
            }
        }
    }

    private void persistenceFailure(String runId, String action, RuntimeException cause) {
        if (runId != null) {
            recordLostLease(runId, action);
        }
        storageHealth.markDegraded("run-checkpoint", runId == null ? action : action + "：" + runId);
        log.warn("{}，运行 {}", action, runId, cause);
    }

    private static boolean affectsCheckpoint(SessionEvent event) {
        return event instanceof RunStarted || event instanceof ToolStarted || event instanceof ToolCompleted
            || event instanceof ApprovalRequired || event instanceof ApprovalResolved || event instanceof RunRetrying
            || event instanceof RunCompleted || event instanceof RunEnded || event instanceof RunCancelled
            || event instanceof RunFailed;
    }

    /** 运行结束状态可能是任务状态，也可能是失败码；这里归并成检查点的四种终态。 */
    private static String terminalStatus(String status) {
        if (TaskControlStatus.COMPLETED.is(status)) {
            return RunCheckpoint.STATUS_COMPLETED;
        }
        if (TaskControlStatus.PAUSED.is(status)) {
            return RunCheckpoint.STATUS_PAUSED;
        }
        if (WireEnum.in(status, TaskControlStatus.INTERRUPTED, TaskControlStatus.AWAITING_REVIEW,
            TaskControlStatus.BLOCKED, TaskControlStatus.BUDGET_LIMITED, TaskControlStatus.NEED_INPUT,
            TaskControlStatus.WAITING, TaskControlStatus.NO_PROGRESS, TaskControlStatus.REVIEW_UNAVAILABLE,
            TaskControlStatus.VERIFICATION_FAILED)
            || WireEnum.in(status, RunFailureCode.CANCELLED, RunFailureCode.MAX_STEPS,
                RunFailureCode.TASK_INCOMPLETE)) {
            return RunCheckpoint.STATUS_INTERRUPTED;
        }
        return RunCheckpoint.STATUS_FAILED;
    }

}
