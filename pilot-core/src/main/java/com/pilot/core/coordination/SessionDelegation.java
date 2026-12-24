package com.pilot.core.coordination;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 主会话派发给执行子会话的任务委派记录（不可变快照单元，支持 Jackson 序列化落盘）：
 * 构造期将重试与催办上限钳制在 0..2，并对文本字段做有界截断以防持久化膨胀
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SessionDelegation(String id, String projectId, String masterSessionId, String workerSessionId,
    String title, String objective, String objectiveHash, String acceptanceCriteria, String workspace,
    boolean worktreeIsolated, SessionDelegationStatus status, boolean autoRetry, int retryCount, int maxRetries,
    int nudgeCount, int maxNudges, String resultSummary, String errorDetail, String lastWorkerStatus,
    Instant lastActivityAt, Instant lastNudgedAt, Instant lastRetriedAt, Instant createdAt, Instant updatedAt,
    Instant completedAt, Instant mergedAt) {

    public static final int DEFAULT_MAX_RETRIES = 1; // 默认自动重试次数上限
    public static final int MAX_RETRIES_LIMIT = 2; // 允许配置的最大重试次数
    public static final int DEFAULT_MAX_NUDGES = 1; // 默认看门狗催办次数上限
    public static final int MAX_NUDGES_LIMIT = 2; // 允许配置的最大催办次数

    public static final int MAX_TITLE_LENGTH = 200; // 委派标题最大字符长度
    public static final int MAX_OBJECTIVE_LENGTH = 4_000; // 任务目标最大字符长度
    public static final int MAX_ACCEPTANCE_LENGTH = 2_000; // 验收标准最大字符长度
    public static final int MAX_WORKSPACE_LENGTH = 1_024; // 工作区路径最大字符长度
    public static final int MAX_SUMMARY_LENGTH = 4_000; // 结果摘要最大字符长度
    public static final int MAX_ERROR_LENGTH = 2_000; // 错误详情最大字符长度
    public static final int MAX_WORKER_STATUS_LENGTH = 64; // 执行会话状态文本最大字符长度

    /** 校验核心字段非空，把重试/催办次数钳在 0..2，并按上限截断各文本字段防快照膨胀 */
    public SessionDelegation {
        // 先校验主键与主从会话必填，保证每条委派都能追到双方
        id = Checks.isNotBlank(id, "id 不能为空");
        projectId = normalizeNullable(projectId);
        masterSessionId = Checks.isNotBlank(masterSessionId, "masterSessionId 不能为空");
        workerSessionId = Checks.isNotBlank(workerSessionId, "workerSessionId 不能为空");

        // 截断长文本并补算目标哈希，供创建时的活跃幂等去重使用
        title = truncate(Copies.trimmed(title), MAX_TITLE_LENGTH);
        objective = truncate(Copies.trimmed(objective), MAX_OBJECTIVE_LENGTH);
        objectiveHash = Copies.trimmed(objectiveHash);
        if (objectiveHash.isEmpty() && !objective.isEmpty()) {
            objectiveHash = sha256Hex(objective);
        }
        acceptanceCriteria = truncate(Copies.trimmed(acceptanceCriteria), MAX_ACCEPTANCE_LENGTH);
        workspace = truncate(Copies.trimmed(workspace), MAX_WORKSPACE_LENGTH);

        // 钳制重试/催办上限并兜底时间字段，避免旧快照缺字段导致空指针
        Checks.isNotNull(status, "status 不能为空");
        maxRetries = Math.clamp(maxRetries, 0, MAX_RETRIES_LIMIT);
        retryCount = Math.max(0, retryCount);
        maxNudges = Math.clamp(maxNudges, 0, MAX_NUDGES_LIMIT);
        nudgeCount = Math.max(0, nudgeCount);
        resultSummary = truncate(Copies.trimmed(resultSummary), MAX_SUMMARY_LENGTH);
        errorDetail = truncate(Copies.trimmed(errorDetail), MAX_ERROR_LENGTH);
        lastWorkerStatus = truncate(Copies.trimmed(lastWorkerStatus), MAX_WORKER_STATUS_LENGTH);
        Checks.isNotNull(createdAt, "createdAt 不能为空");
        updatedAt = updatedAt == null ? createdAt : updatedAt;
        lastActivityAt = lastActivityAt == null ? createdAt : lastActivityAt;
    }

    /** 派发后刷新委派状态、子会话状态和最近活动时间 */
    SessionDelegation withDispatched(SessionDelegationStatus nextStatus, String workerStatus, Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, nextStatus, autoRetry, retryCount, maxRetries, nudgeCount,
            maxNudges, resultSummary, errorDetail, workerStatus, at, lastNudgedAt, lastRetriedAt, createdAt, at,
            completedAt, mergedAt);
    }

    /** 同步子会话最新运行态、摘要与错误详情；首次进入终态时锁定 completedAt */
    SessionDelegation withSynced(SessionDelegationStatus nextStatus, String workerStatus, Instant activityAt,
        String summary, String error, Instant at) {
        Instant nextCompleted = nextStatus.terminal() ? (completedAt == null ? at : completedAt) : completedAt;
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, nextStatus, autoRetry, retryCount, maxRetries, nudgeCount,
            maxNudges, summary, error, workerStatus, activityAt, lastNudgedAt, lastRetriedAt, createdAt, at,
            nextCompleted, mergedAt);
    }

    /** 催办次数加一并记录本次催办时间 */
    SessionDelegation withNudgeRecorded(Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, status, autoRetry, retryCount, maxRetries, nudgeCount + 1,
            maxNudges, resultSummary, errorDetail, lastWorkerStatus, lastActivityAt, at, lastRetriedAt, createdAt, at,
            completedAt, mergedAt);
    }

    /** 将委派标记为停滞状态并写入停滞原因 */
    SessionDelegation withStalled(String nextError, Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, SessionDelegationStatus.STALLED, autoRetry, retryCount,
            maxRetries, nudgeCount, maxNudges, resultSummary, nextError, lastWorkerStatus, lastActivityAt, lastNudgedAt,
            lastRetriedAt, createdAt, at, completedAt, mergedAt);
    }

    /** 重试次数加一、重新置回 DISPATCHED，并清空上次完成与合并时间 */
    SessionDelegation withRetryRecorded(Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, SessionDelegationStatus.DISPATCHED, autoRetry,
            retryCount + 1, maxRetries, nudgeCount, maxNudges, resultSummary, errorDetail, lastWorkerStatus, at,
            lastNudgedAt, at, createdAt, at, null, null);
    }

    /** 将委派置为 CANCELLED 终态并锁定完成时间 */
    SessionDelegation withCancelled(String nextError, Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, SessionDelegationStatus.CANCELLED, autoRetry, retryCount,
            maxRetries, nudgeCount, maxNudges, resultSummary, nextError, lastWorkerStatus, lastActivityAt, lastNudgedAt,
            lastRetriedAt, createdAt, at, at, mergedAt);
    }

    /** 幂等记录独立工作树分支合并时间（已有合并时间则保留原值） */
    SessionDelegation withMerged(Instant at) {
        Instant effective = mergedAt != null ? mergedAt : at;
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, status, autoRetry, retryCount, maxRetries, nudgeCount,
            maxNudges, resultSummary, errorDetail, lastWorkerStatus, lastActivityAt, lastNudgedAt, lastRetriedAt,
            createdAt, at, completedAt, effective);
    }

    public boolean worktreeMerged() {
        return mergedAt != null;
    }

    /** 判断当前状态是否允许走看门狗自动重试（仅停滞、中断和失败三类） */
    boolean retryableStatus() {
        return status == SessionDelegationStatus.STALLED || status == SessionDelegationStatus.INTERRUPTED
            || status == SessionDelegationStatus.FAILED;
    }

    Instant effectiveFinishedAt() {
        return completedAt != null ? completedAt : updatedAt;
    }

    /** 拼出本条委派的稳定指纹行，供主会话汇总 SHA-256 判重是否需要唤醒 */
    String digestLine() {
        return id + "|" + status.name() + "|" + retryCount + "|" + nudgeCount + "|" + sha256Hex(resultSummary) + "|"
            + sha256Hex(errorDetail);
    }

    /** 将当前委派状态打包为工作区事件草稿，按需附带标题、动作名和原因 */
    WorkspaceEventDraft toEvent(WorkspaceEventType type, String subject, String action, String reason) {
        // 先填基础定位信息与核心计数字段，供订阅端和前端面板直接展示
        String directory = workspace.isEmpty() ? null : workspace;
        WorkspaceEventDraft draft = WorkspaceEventDraft.of(type, masterSessionId, directory, subject)
            .withProject(projectId).withDetail("delegationId", id).withDetail("masterSessionId", masterSessionId)
            .withDetail("workerSessionId", workerSessionId).withDetail("status", status.name())
            .withDetail("retryCount", Integer.toString(retryCount))
            .withDetail("nudgeCount", Integer.toString(nudgeCount));

        // 标题、动作和原因只在非空时追加，避免往事件里塞无意义的空键
        if (!title.isEmpty()) {
            draft = draft.withDetail("title", title);
        }
        if (action != null && !action.isBlank()) {
            draft = draft.withDetail("action", action);
        }
        if (reason != null && !reason.isBlank()) {
            draft = draft.withDetail("reason", reason);
        }
        return draft;
    }

    /** 空白字符串归一化为 null，其余去掉首尾空白 */
    static String normalizeNullable(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.strip();
    }

    /** 按字符数截断超长文本，null 统一转为空串 */
    static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value == null ? "" : value;
        }
        return value.substring(0, maxLength);
    }

    /** 计算文本的 UTF-8 SHA-256 十六进制摘要 */
    static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JVM 缺少 SHA-256 算法", impossible);
        }
    }

    /** 转发检查独立工作树是否获准绕过同目录作用域校验 */
    static boolean isAuthorizedWorktreeBypass(Session master, Session worker, boolean worktreeIsolated,
        CoordinationScopeResolver scopes) {
        return SessionDelegationGraph.isAuthorizedWorktreeBypass(master, worker, worktreeIsolated, scopes);
    }

    /** 判断距上次动作是否已满冷却时长；cooldown 非法时回退默认值 */
    static boolean cooldownElapsed(Instant last, Duration cooldown, Duration fallback, Instant now) {
        Duration effective = cooldown == null || cooldown.isNegative() ? fallback : cooldown;
        return last == null || !last.plus(effective).isAfter(now);
    }

    /** 取当前与候选时间里更晚的那个作为最近活动时间，防旧事件倒灌回拨时间戳 */
    static Instant resolveActivityAt(Instant current, Instant candidate) {
        if (candidate == null) {
            return current;
        }
        return current == null || candidate.isAfter(current) ? candidate : current;
    }

    /** 未传标题时从任务目标首行截取前 80 字兜底 */
    static String deriveTitle(String objective) {
        int newline = objective.indexOf('\n');
        String firstLine = newline < 0 ? objective : objective.substring(0, newline).strip();
        return truncate(firstLine, 80);
    }

    static String newId() {
        return "del_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /** 终态记录超出保留上限时按完成时间淘汰最旧的一批，防止快照无限膨胀 */
    static void pruneOldestTerminal(List<SessionDelegation> delegations, int maxRetained) {
        List<SessionDelegation> terminal = delegations.stream().filter(item -> item.status().terminal()).toList();
        int excess = terminal.size() - maxRetained;
        if (excess <= 0) {
            return;
        }
        Set<String> evictIds = terminal.stream().sorted(Comparator.comparing(SessionDelegation::effectiveFinishedAt))
            .limit(excess).map(SessionDelegation::id).collect(Collectors.toSet());
        delegations.removeIf(item -> evictIds.contains(item.id()));
    }

    static boolean isLinkedGitWorktree(String workerWorkspace, ProjectCoordinationScope masterScope) {
        return SessionDelegationGraph.isLinkedGitWorktree(workerWorkspace, masterScope);
    }
}
