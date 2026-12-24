package com.pilot.server.run;

import static com.pilot.core.session.model.RunCheckpoint.DEFAULT_LEASE;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.annotation.Autowired;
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
import com.pilot.kit.util.Checks;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.StorageHealthService;

import lombok.extern.slf4j.Slf4j;

/**
 * 把任务停在了哪一步、等什么结果记到检查点里，方便重启后继续。
 * 每 {@value #HEARTBEAT_DELAY_MS} 毫秒续一次租，免得运行中的任务被另一台服务当成已中断。
 */
@Component
@Slf4j
public class RunStateTracker {

    public static final long LEASE_SECONDS = RunCheckpoint.DEFAULT_LEASE_SECONDS;

    private static final long HEARTBEAT_DELAY_MS = LEASE_SECONDS * 1_000L / 3; // 定期续租间隔（毫秒）
    private static final long INITIAL_HEARTBEAT_DELAY_MS = LEASE_SECONDS * 1_000L / 2; // 首次心跳延迟（毫秒）
    private static final int MAX_LOST_LEASES = 2048; // 内存中保留的丢租诊断记录上限

    /** 启动恢复时展示给用户的一条接管信息。 */
    public record RecoveryEntry(String runId, String sessionId, String step, String lastSuccessfulStep,
        String nextAction, String workspace, String leaseState, Instant updatedAt) {
    }

    private final RunCheckpointRepository repository; // 检查点仓储
    private final StorageHealthService storageHealth; // 存储健康度上报服务
    private final String instanceId; // 当前服务实例标识
    private final ConcurrentMap<String, String> activeRuns = new ConcurrentHashMap<>(); // 本实例持租活跃运行（runId -> sessionId）
    private final ConcurrentMap<String, String> lostLeases = new ConcurrentHashMap<>(); // 已丢租或落盘失败的运行诊断表
    private DataMaintenance maintenance = new DataMaintenance(); // 存储维护窗口读写锁
    private LongSupplier wallClock = System::currentTimeMillis; // 墙钟时间源（供休眠唤醒测试注入）
    private volatile long lastHeartbeatMs = System.currentTimeMillis(); // 上一次心跳续租的墙钟时间戳

    @Autowired
    public RunStateTracker(RunCheckpointRepository repository,
        @Value("${pilot.instance.id:}") String configuredInstanceId, StorageHealthService storageHealth) {
        this.repository = Checks.isNotNull(repository, "RunCheckpointRepository 不能为空");
        this.storageHealth = Checks.isNotNull(storageHealth, "StorageHealthService 不能为空");
        this.instanceId = configuredInstanceId == null || configuredInstanceId.isBlank()
            ? "pilot-" + UUID.randomUUID().toString().substring(0, 8) : configuredInstanceId.strip();
    }

    public RunStateTracker(RunCheckpointRepository repository, String configuredInstanceId) {
        this(repository, configuredInstanceId, new StorageHealthService());
    }

    @Autowired
    void useMaintenance(PilotDataDir dataDir) {
        Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        this.maintenance = dataDir.maintenance();
    }

    public String instanceId() {
        return instanceId;
    }

    /** 新运行开始：先原子写入起点并抢占租约，绝不覆盖其他实例持有的活跃租约。 */
    public void begin(String sessionId, String runId, String workspace) {
        begin(sessionId, runId, workspace, RunCheckpoint.MODE_ACT, null, runId, List.of());
    }

    /** 新一轮开始时记住执行模式、技能、工具和已做过的操作属于哪一组，方便恢复。 */
    public void begin(String sessionId, String runId, String workspace, String executionMode, String skill,
        String journalGroupId, List<String> deferredTools) {
        Instant now = Instant.now();
        boolean claimed = false;
        try {
            RunCheckpoint initial = RunCheckpoint.start(runId, sessionId, workspace, instanceId, now, DEFAULT_LEASE,
                executionMode, skill, journalGroupId, deferredTools);
            // 检查归属和保存起点要一起完成，否则两个实例可能都以为任务归自己。
            if (!repository.claimStart(initial, now, DEFAULT_LEASE)) {
                recordLostLease(runId, "运行租约已由其他实例持有");
                throw new IllegalStateException("运行租约已被其他实例占用：" + runId);
            }
            claimed = true;
            // 拿到租约才加入心跳列表，接着把本会话先前的检查点标为已被替代。
            activeRuns.put(runId, sessionId);
            repository.retirePriorForSession(sessionId, runId);
        } catch (RuntimeException e) {
            releaseClaimedLeaseOnFailure(runId, claimed, e);
            persistenceFailure(runId, "写入运行检查点失败", e);
            throw e;
        }
    }

    /** 起点写成功、后续初始化却失败时，把已拿到的租约还回去，保留最初的异常。 */
    private void releaseClaimedLeaseOnFailure(String runId, boolean claimed, RuntimeException cause) {
        if (!claimed) return;
        try {
            repository.releaseLease(runId, instanceId, RunCheckpoint.STATUS_FAILED, Instant.now());
        } catch (RuntimeException releaseFailure) {
            cause.addSuppressed(releaseFailure);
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
                // 同一轮可能多次报来相同列表，工具没变就不用重写检查点。
                if (!updated.deferredTools().equals(existing.deferredTools())) {
                    repository.save(updated);
                }
            });
        } catch (RuntimeException e) {
            log.debug("持久化延迟工具快照失败 {}: {}", runId, e.getMessage());
        }
    }

    /** 根据事件推进检查点；文本增量等不影响调度的事件直接忽略以减少写盘。 */
    public void onEvent(String sessionId, String runId, SessionEvent event) {
        // 只关心会改变恢复位置的事件，模型逐字输出时没必要不断写盘。
        if (event == null || sessionId == null || runId == null || !affectsCheckpoint(event)) {
            return;
        }
        try {
            Instant now = Instant.now();
            // 如果开始事件来得早，先用现有信息建一个起点，再记下这次变化。
            RunCheckpoint current = repository.find(runId)
                .orElseGet(() -> RunCheckpoint.start(runId, sessionId, null, instanceId, now, DEFAULT_LEASE));
            RunCheckpoint updated = advanceForEvent(current, event, now);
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

    /** 查询会话当前仍能继续执行的位置，存储故障另记到健康状态。 */
    public Optional<RunCheckpoint> current(String sessionId) {
        try {
            return repository.activeForSession(sessionId);
        } catch (RuntimeException e) {
            persistenceFailure(null, "读取会话检查点失败", e);
            return Optional.empty();
        }
    }

    /** 读取会话最近一次检查点（优先活跃/可恢复项，否则取最新终态），供续跑保留执行模式与账本组。 */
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

    /** 重启恢复只处理可续跑的记录，读失败时先留下故障信息。 */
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

    public String leaseState(String runId) {
        return lostLeases.get(runId);
    }

    /**
     * 启动恢复：把上次退出时仍在运行或暂停的检查点收敛为中断并释放租约，返回接管清单；
     * 已收敛的 INTERRUPTED 检查点仅释放残留过期租约，不重复上报且不刷新 updated_at。
     */
    public List<RecoveryEntry> recoverAfterRestart() {
        Instant now = Instant.now();
        List<RecoveryEntry> entries = new ArrayList<>();
        for (RunCheckpoint checkpoint : resumable()) {
            // 跳过本次启动后已经开始执行的任务，免得误标成中断。
            if (activeRuns.containsKey(checkpoint.runId())) {
                continue;
            }
            boolean alreadyConverged = RunCheckpoint.STATUS_INTERRUPTED.equals(checkpoint.status());
            if (alreadyConverged && checkpoint.owner() == null) {
                continue;
            }
            // 上次已经记过中断的，只处理遗留的租约，报告里不再重复列出。
            String leaseState = convergeCheckpointLease(checkpoint, alreadyConverged, now);
            if (leaseState == null || alreadyConverged) {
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
        this.wallClock = Checks.isNotNull(wallClock, "墙钟提供者不能为空");
        this.lastHeartbeatMs = wallClock.getAsLong();
    }

    /** 定期续租；失去租约时记录并停止把它当成独占运行。 */
    @Scheduled(fixedDelay = HEARTBEAT_DELAY_MS, initialDelay = INITIAL_HEARTBEAT_DELAY_MS)
    public void heartbeat() {
        maintenance.whenAvailable(this::renewLeases);
    }

    /** 定时给本实例还在执行的任务续租，同时留意机器是否刚从休眠中恢复。 */
    void renewLeases() {
        long nowMs = wallClock.getAsLong();
        long gapMs = Math.max(0L, nowMs - lastHeartbeatMs);
        // 没有活跃任务时也更新心跳时间，避免把空闲时间误认为机器休眠。
        lastHeartbeatMs = nowMs;
        if (activeRuns.isEmpty()) {
            return;
        }
        // 两次心跳间隔超过租期，就按可能睡过一觉处理。
        boolean wokeFromSleep = gapMs > LEASE_SECONDS * 1_000L;
        if (wokeFromSleep) {
            log.info("检测到系统休眠唤醒（距上次心跳约 {} 秒），立即续租 {} 个活跃运行", Math.max(1L, gapMs / 1_000L), activeRuns.size());
        }
        Instant now = Instant.ofEpochMilli(nowMs);
        for (Map.Entry<String, String> entry : activeRuns.entrySet()) {
            renewRunLease(entry.getKey(), now, wokeFromSleep);
        }
    }

    /** 正常续租失败要记下已失去租约，只有疑似休眠唤醒才再试着取得租约。 */
    private void renewRunLease(String runId, Instant now, boolean wokeFromSleep) {
        try {
            if (repository.renewLease(runId, instanceId, now, DEFAULT_LEASE)) return;
            if (wokeFromSleep && repository.claimLease(runId, instanceId, now, DEFAULT_LEASE)) {
                log.info("系统休眠唤醒后已重新接管本实例运行 {} 的租约", runId);
                return;
            }
            recordLostLease(runId, "租约已被其他实例接管或已过期");
            log.error("运行 {} 的租约已丢失，停止把本实例状态当成权威", runId);
        } catch (RuntimeException e) {
            persistenceFailure(runId, "续租失败", e);
        }
    }

    /** 处理重启留下的租约。拿不到归属就跳过，不能把别的实例还在跑的任务标为中断。 */
    private String convergeCheckpointLease(RunCheckpoint checkpoint, boolean alreadyConverged, Instant now) {
        try {
            if (checkpoint.leasedByOther(instanceId, now) && checkpoint.leaseActive(now)) {
                return null;
            }
            // 原租约即使已经过期，也可能有别的实例抢先接手，先确认能拿到再写。
            if (!instanceId.equals(checkpoint.owner())
                && !repository.claimLease(checkpoint.runId(), instanceId, now, DEFAULT_LEASE)) {
                return null;
            }
            // 只清理旧租约时保留原时间，避免中断很久的任务又排到最近更新的最前面。
            Instant releaseStamp = alreadyConverged ? checkpoint.updatedAt() : now;
            repository.releaseLease(checkpoint.runId(), instanceId, RunCheckpoint.STATUS_INTERRUPTED, releaseStamp);
            return checkpoint.owner() != null && !instanceId.equals(checkpoint.owner())
                ? "上一个租约属于其他实例（" + checkpoint.owner() + "），已接管过期租约并收敛为中断" : "已释放本机遗留租约";
        } catch (RuntimeException e) {
            persistenceFailure(checkpoint.runId(), "收敛运行租约失败", e);
            return "租约收敛失败：" + e.getMessage();
        }
    }

    /** 记录太多时优先丢掉已结束任务的提示，活跃任务仍需知道自己丢了租约。 */
    private synchronized void recordLostLease(String runId, String state) {
        if (lostLeases.size() >= MAX_LOST_LEASES) {
            lostLeases.keySet().stream().filter(key -> !activeRuns.containsKey(key)).findAny()
                .ifPresent(lostLeases::remove);
        }
        lostLeases.put(runId, state);
    }

    /** 给具体运行留下失败原因，同时标记存储异常，方便区分任务失败和进度没存上。 */
    private void persistenceFailure(String runId, String action, RuntimeException cause) {
        if (runId != null) {
            recordLostLease(runId, action);
        }
        storageHealth.markDegraded("run-checkpoint", runId == null ? action : action + "：" + runId);
        log.warn("{}，运行 {}", action, runId, cause);
    }

    /** 把运行事件记成恢复时能读懂的两句话，做完了什么、接下来该做什么。 */
    private static RunCheckpoint advanceForEvent(RunCheckpoint current, SessionEvent event, Instant now) {
        return switch (event) {
            case RunStarted ignored -> current.advance(current.step(), current.lastToolCallId(), "收到任务输入",
                "请求模型决定下一步", RunCheckpoint.PHASE_MODEL, now);
            // 调用刚开始还不能算做完一步，收到工具结果后才增加步数。
            case ToolStarted started -> current.advance(current.step(), started.callId(),
                current.lastSuccessfulStep(), "等待工具 " + started.name() + " 返回", RunCheckpoint.PHASE_TOOL, now);
            case ToolCompleted completed -> current.advance(current.step() + 1, completed.callId(),
                "工具调用成功：" + Texts.oneLine(completed.resultSummary(), 120), "根据工具结果决定下一步", RunCheckpoint.PHASE_MODEL,
                now);
            // 等审批或重试模型期间，继续保留上一次成功的位置。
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
            // 同一处失败能否继续取决于这次错误是否允许重试。
            case RunFailed failed -> current.advance(current.step(), current.lastToolCallId(),
                current.lastSuccessfulStep() == null ? "本轮未成功完成任何步骤" : current.lastSuccessfulStep(),
                failed.retryable() ? "确认原因后可继续执行" : "按失败原因处理后重新开始", RunCheckpoint.PHASE_FINISHED, now)
                .status(failed.retryable() ? RunCheckpoint.STATUS_INTERRUPTED : RunCheckpoint.STATUS_FAILED, now);
            default -> null;
        };
    }

    /** 新增能推进步骤的事件时，这里和 {@link #advanceForEvent} 都要认得它。 */
    private static boolean affectsCheckpoint(SessionEvent event) {
        return event instanceof RunStarted || event instanceof ToolStarted || event instanceof ToolCompleted
            || event instanceof ApprovalRequired || event instanceof ApprovalResolved || event instanceof RunRetrying
            || event instanceof RunCompleted || event instanceof RunEnded || event instanceof RunCancelled
            || event instanceof RunFailed;
    }

    /** 将任务状态或失败码归并为检查点的四种终态。 */
    private static String terminalStatus(String status) {
        if (TaskControlStatus.COMPLETED.is(status)) {
            return RunCheckpoint.STATUS_COMPLETED;
        }
        if (TaskControlStatus.PAUSED.is(status)) {
            return RunCheckpoint.STATUS_PAUSED;
        }
        // 等输入、等核验等情况还可能继续，不能当成一次彻底失败。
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
