package com.pilot.core.session.model;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 运行可恢复调度检查点（不可变快照，记录当前阶段、步数、租约归属与可恢复运行态）
 */
public record RunCheckpoint(
        String runId,
        String sessionId,
        String phase,
        int step,
        String lastToolCallId,
        String lastSuccessfulStep,
        String nextAction,
        String workspace,
        String status,
        String owner,
        Instant leaseExpiresAt,
        Instant heartbeatAt,
        Instant updatedAt,
        String executionMode,
        String skill,
        String journalGroupId,
        List<String> deferredTools) {

    public static final String PHASE_STARTING = "STARTING";
    public static final String PHASE_MODEL = "MODEL";
    public static final String PHASE_TOOL = "TOOL";
    public static final String PHASE_WAITING_APPROVAL = "WAITING_APPROVAL";
    public static final String PHASE_FINISHED = "FINISHED";

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_INTERRUPTED = "INTERRUPTED";
    public static final String STATUS_PAUSED = "PAUSED";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_SUPERSEDED = "SUPERSEDED";

    public static final String MODE_ACT = "act";
    public static final String MODE_PLAN = "plan";

    public static final long DEFAULT_LEASE_SECONDS = 30;
    public static final Duration DEFAULT_LEASE = Duration.ofSeconds(DEFAULT_LEASE_SECONDS);

    // 紧凑构造：校验必填字段，把空白字符串统一归一为 null，去重延迟加载工具列表
    public RunCheckpoint {
        runId = Checks.isNotBlank(runId, "runId 不能为空");
        sessionId = Checks.isNotBlank(sessionId, "sessionId 不能为空");
        phase = Copies.trimmedOr(phase, PHASE_STARTING);
        Checks.isTrue(step >= 0, "step 不能为负数");

        // 兼容旧记录，没记时间时补上当前时间，只有明确写了 plan 才按计划模式恢复
        lastToolCallId = blankToNull(lastToolCallId);
        lastSuccessfulStep = blankToNull(lastSuccessfulStep);
        nextAction = blankToNull(nextAction);
        workspace = blankToNull(workspace);
        status = Copies.trimmedOr(status, STATUS_RUNNING);
        owner = blankToNull(owner);
        heartbeatAt = heartbeatAt == null ? Instant.EPOCH : heartbeatAt;
        updatedAt = updatedAt == null ? heartbeatAt : updatedAt;
        executionMode = MODE_PLAN.equalsIgnoreCase(blankToNull(executionMode)) ? MODE_PLAN : MODE_ACT;
        skill = blankToNull(skill);

        // 账本组默认跟随 runId，延迟工具列表去空去重保证恢复时确定性
        String group = blankToNull(journalGroupId);
        journalGroupId = group == null ? runId : group;
        deferredTools = deferredTools == null
                ? List.of()
                : deferredTools.stream()
                        .filter(tool -> tool != null && !tool.isBlank())
                        .map(String::strip)
                        .distinct()
                        .toList();
    }

    /**
     * 兼容旧 13 参构造（默认 act 模式、无技能、账本组等于 runId、无延迟工具）
     */
    public RunCheckpoint(String runId, String sessionId, String phase, int step, String lastToolCallId,
                         String lastSuccessfulStep, String nextAction, String workspace, String status, String owner,
                         Instant leaseExpiresAt, Instant heartbeatAt, Instant updatedAt) {
        this(runId, sessionId, phase, step, lastToolCallId, lastSuccessfulStep, nextAction, workspace, status, owner,
                leaseExpiresAt, heartbeatAt, updatedAt, MODE_ACT, null, runId, List.of());
    }

    /**
     * 创建新运行的初始检查点，租约归当前实例所有
     */
    public static RunCheckpoint start(String runId, String sessionId, String workspace, String owner, Instant now,
                                      Duration lease) {
        return start(runId, sessionId, workspace, owner, now, lease, MODE_ACT, null, runId, List.of());
    }

    /**
     * 创建带完整可恢复运行态（模式/技能/账本组/延迟工具）的初始检查点
     */
    public static RunCheckpoint start(String runId, String sessionId, String workspace, String owner, Instant now,
                                      Duration lease, String executionMode, String skill, String journalGroupId,
                                      List<String> deferredTools) {
        Instant at = now == null ? Instant.now() : now;
        return new RunCheckpoint(runId, sessionId, PHASE_STARTING, 0, null, null, "读取任务要求并开始下一步", workspace,
                STATUS_RUNNING, owner, leaseExpiry(at, lease), at, at, executionMode, skill, journalGroupId,
                deferredTools);
    }

    public boolean isPlanMode() {
        return MODE_PLAN.equalsIgnoreCase(executionMode);
    }

    /**
     * 从检查点时间计算租约截止时刻，未指定时长时使用默认租约
     */
    public static Instant leaseExpiry(Instant at, Duration lease) {
        return at.plus(lease == null ? DEFAULT_LEASE : lease);
    }

    /**
     * 租约是否有效（有人持有且尚未过期；释放后 owner 为空则不再活跃）
     */
    public boolean leaseActive(Instant now) {
        return owner != null && leaseExpiresAt != null && now != null && now.isBefore(leaseExpiresAt);
    }

    /**
     * 是否由其他实例持有尚未过期的租约
     */
    public boolean leasedByOther(String self, Instant now) {
        return owner != null && !owner.equals(self) && leaseActive(now);
    }

    public boolean resumable() {
        return STATUS_RUNNING.equals(status) || STATUS_INTERRUPTED.equals(status) || STATUS_PAUSED.equals(status);
    }

    // 续租心跳：顺延租约过期时间并刷新心跳与更新时间
    public RunCheckpoint heartbeat(String newOwner, Instant now, Duration lease) {
        Instant at = now == null ? Instant.now() : now;
        return new RunCheckpoint(runId, sessionId, phase, step, lastToolCallId, lastSuccessfulStep, nextAction,
                workspace, status, newOwner == null ? owner : newOwner, leaseExpiry(at, lease), at, at, executionMode,
                skill, journalGroupId, deferredTools);
    }

    // 仅切换运行状态并刷新 updatedAt
    public RunCheckpoint status(String newStatus, Instant now) {
        Instant at = now == null ? Instant.now() : now;
        return new RunCheckpoint(runId, sessionId, phase, step, lastToolCallId, lastSuccessfulStep, nextAction,
                workspace, newStatus, owner, leaseExpiresAt, heartbeatAt, at, executionMode, skill, journalGroupId,
                deferredTools);
    }

    // 仅切换当前所处阶段（模型/工具/审批等）并刷新 updatedAt
    public RunCheckpoint phase(String newPhase, Instant now) {
        Instant at = now == null ? Instant.now() : now;
        return new RunCheckpoint(runId, sessionId, newPhase, step, lastToolCallId, lastSuccessfulStep, nextAction,
                workspace, status, owner, leaseExpiresAt, heartbeatAt, at, executionMode, skill, journalGroupId,
                deferredTools);
    }

    // 更新本轮已激活的延迟工具集合，断线重连后还能原样找回
    public RunCheckpoint withDeferredTools(List<String> tools, Instant now) {
        Instant at = now == null ? Instant.now() : now;
        return new RunCheckpoint(runId, sessionId, phase, step, lastToolCallId, lastSuccessfulStep, nextAction,
                workspace, status, owner, leaseExpiresAt, heartbeatAt, at, executionMode, skill, journalGroupId, tools);
    }

    /**
     * 记录一次已完成的动作并推进检查点，step 只增不减
     */
    public RunCheckpoint advance(int newStep, String toolCallId, String successfulStep, String next, String newPhase,
                                 Instant now) {
        // 步数只进不退；新阶段/最近成功步/下一步提示未传时沿用旧值，避免把已有恢复线索冲掉
        Instant at = now == null ? Instant.now() : now;
        return new RunCheckpoint(
                runId,
                sessionId,
                newPhase == null ? phase : newPhase,
                Math.max(step, newStep),
                toolCallId,
                successfulStep == null ? lastSuccessfulStep : successfulStep,
                next == null ? nextAction : next,
                workspace,
                status,
                owner,
                leaseExpiresAt,
                heartbeatAt,
                at,
                executionMode,
                skill,
                journalGroupId,
                deferredTools);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
