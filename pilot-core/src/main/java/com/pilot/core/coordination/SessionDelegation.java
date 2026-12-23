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

    public SessionDelegation {
        id = Checks.isNotBlank(id, "id 不能为空");
        projectId = normalizeNullable(projectId);
        masterSessionId = Checks.isNotBlank(masterSessionId, "masterSessionId 不能为空");
        workerSessionId = Checks.isNotBlank(workerSessionId, "workerSessionId 不能为空");
        title = truncate(Copies.trimmed(title), MAX_TITLE_LENGTH);
        objective = truncate(Copies.trimmed(objective), MAX_OBJECTIVE_LENGTH);
        objectiveHash = Copies.trimmed(objectiveHash);
        if (objectiveHash.isEmpty() && !objective.isEmpty()) {
            objectiveHash = sha256Hex(objective);
        }
        acceptanceCriteria = truncate(Copies.trimmed(acceptanceCriteria), MAX_ACCEPTANCE_LENGTH);
        workspace = truncate(Copies.trimmed(workspace), MAX_WORKSPACE_LENGTH);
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

    SessionDelegation withDispatched(SessionDelegationStatus nextStatus, String workerStatus, Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, nextStatus, autoRetry, retryCount, maxRetries, nudgeCount,
            maxNudges, resultSummary, errorDetail, workerStatus, at, lastNudgedAt, lastRetriedAt, createdAt, at,
            completedAt, mergedAt);
    }

    SessionDelegation withSynced(SessionDelegationStatus nextStatus, String workerStatus, Instant activityAt,
        String summary, String error, Instant at) {
        Instant nextCompleted = nextStatus.terminal() ? (completedAt == null ? at : completedAt) : completedAt;
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, nextStatus, autoRetry, retryCount, maxRetries, nudgeCount,
            maxNudges, summary, error, workerStatus, activityAt, lastNudgedAt, lastRetriedAt, createdAt, at,
            nextCompleted, mergedAt);
    }

    SessionDelegation withNudgeRecorded(Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, status, autoRetry, retryCount, maxRetries, nudgeCount + 1,
            maxNudges, resultSummary, errorDetail, lastWorkerStatus, lastActivityAt, at, lastRetriedAt, createdAt, at,
            completedAt, mergedAt);
    }

    SessionDelegation withStalled(String nextError, Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, SessionDelegationStatus.STALLED, autoRetry, retryCount,
            maxRetries, nudgeCount, maxNudges, resultSummary, nextError, lastWorkerStatus, lastActivityAt, lastNudgedAt,
            lastRetriedAt, createdAt, at, completedAt, mergedAt);
    }

    SessionDelegation withRetryRecorded(Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, SessionDelegationStatus.DISPATCHED, autoRetry,
            retryCount + 1, maxRetries, nudgeCount, maxNudges, resultSummary, errorDetail, lastWorkerStatus, at,
            lastNudgedAt, at, createdAt, at, null, null);
    }

    SessionDelegation withCancelled(String nextError, Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, SessionDelegationStatus.CANCELLED, autoRetry, retryCount,
            maxRetries, nudgeCount, maxNudges, resultSummary, nextError, lastWorkerStatus, lastActivityAt, lastNudgedAt,
            lastRetriedAt, createdAt, at, at, mergedAt);
    }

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

    boolean retryableStatus() {
        return status == SessionDelegationStatus.STALLED || status == SessionDelegationStatus.INTERRUPTED
            || status == SessionDelegationStatus.FAILED;
    }

    Instant effectiveFinishedAt() {
        return completedAt != null ? completedAt : updatedAt;
    }

    String digestLine() {
        return id + "|" + status.name() + "|" + retryCount + "|" + nudgeCount + "|" + sha256Hex(resultSummary) + "|"
            + sha256Hex(errorDetail);
    }

    WorkspaceEventDraft toEvent(WorkspaceEventType type, String subject, String action, String reason) {
        String directory = workspace.isEmpty() ? null : workspace;
        WorkspaceEventDraft draft = WorkspaceEventDraft.of(type, masterSessionId, directory, subject)
            .withProject(projectId).withDetail("delegationId", id).withDetail("masterSessionId", masterSessionId)
            .withDetail("workerSessionId", workerSessionId).withDetail("status", status.name())
            .withDetail("retryCount", Integer.toString(retryCount))
            .withDetail("nudgeCount", Integer.toString(nudgeCount));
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

    static String normalizeNullable(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.strip();
    }

    static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value == null ? "" : value;
        }
        return value.substring(0, maxLength);
    }

    static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JVM 缺少 SHA-256 算法", impossible);
        }
    }

    static boolean isAuthorizedWorktreeBypass(Session master, Session worker, boolean worktreeIsolated,
        CoordinationScopeResolver scopes) {
        return SessionDelegationGraph.isAuthorizedWorktreeBypass(master, worker, worktreeIsolated, scopes);
    }

    static boolean cooldownElapsed(Instant last, Duration cooldown, Duration fallback, Instant now) {
        Duration effective = cooldown == null || cooldown.isNegative() ? fallback : cooldown;
        return last == null || !last.plus(effective).isAfter(now);
    }

    static Instant resolveActivityAt(Instant current, Instant candidate) {
        if (candidate == null) {
            return current;
        }
        return current == null || candidate.isAfter(current) ? candidate : current;
    }

    static String deriveTitle(String objective) {
        int newline = objective.indexOf('\n');
        String firstLine = newline < 0 ? objective : objective.substring(0, newline).strip();
        return truncate(firstLine, 80);
    }

    static String newId() {
        return "del_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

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
