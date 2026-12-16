package com.pilot.core.coordination;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 主会话派发给执行子会话的任务委派记录（不可变快照单元，支持 Jackson 序列化落盘）。
 *
 * <p>构造期强约束：重试上限与催办上限严格钳制在 {@code 0..2}，所有文本字段做有界截断，
 * 避免超大日志或异常堆栈撑爆持久化快照。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SessionDelegation(String id, String projectId, String masterSessionId, String workerSessionId,
    String title, String objective, String objectiveHash, String acceptanceCriteria, String workspace,
    boolean worktreeIsolated, SessionDelegationStatus status, boolean autoRetry, int retryCount, int maxRetries,
    int nudgeCount, int maxNudges, String resultSummary, String errorDetail, String lastWorkerStatus,
    Instant lastActivityAt, Instant lastNudgedAt, Instant lastRetriedAt, Instant createdAt, Instant updatedAt,
    Instant completedAt) {

    public static final int DEFAULT_MAX_RETRIES = 1;
    public static final int MAX_RETRIES_LIMIT = 2;
    public static final int DEFAULT_MAX_NUDGES = 1;
    public static final int MAX_NUDGES_LIMIT = 2;

    public static final int MAX_TITLE_LENGTH = 200;
    public static final int MAX_OBJECTIVE_LENGTH = 4_000;
    public static final int MAX_ACCEPTANCE_LENGTH = 2_000;
    public static final int MAX_WORKSPACE_LENGTH = 1_024;
    public static final int MAX_SUMMARY_LENGTH = 4_000;
    public static final int MAX_ERROR_LENGTH = 2_000;
    public static final int MAX_WORKER_STATUS_LENGTH = 64;

    public SessionDelegation {
        id = Checks.isNotBlank(id, () -> new IllegalArgumentException("id must not be blank"));
        projectId = normalizeNullable(projectId);
        masterSessionId =
            Checks.isNotBlank(masterSessionId, () -> new IllegalArgumentException("masterSessionId must not be blank"));
        workerSessionId =
            Checks.isNotBlank(workerSessionId, () -> new IllegalArgumentException("workerSessionId must not be blank"));
        title = truncate(Copies.trimmed(title), MAX_TITLE_LENGTH);
        objective = truncate(Copies.trimmed(objective), MAX_OBJECTIVE_LENGTH);
        objectiveHash = Copies.trimmed(objectiveHash);
        if (objectiveHash.isEmpty() && !objective.isEmpty()) {
            objectiveHash = sha256Hex(objective);
        }
        acceptanceCriteria = truncate(Copies.trimmed(acceptanceCriteria), MAX_ACCEPTANCE_LENGTH);
        workspace = truncate(Copies.trimmed(workspace), MAX_WORKSPACE_LENGTH);
        Objects.requireNonNull(status, "status must not be null");
        maxRetries = Math.clamp(maxRetries, 0, MAX_RETRIES_LIMIT);
        retryCount = Math.max(0, retryCount);
        maxNudges = Math.clamp(maxNudges, 0, MAX_NUDGES_LIMIT);
        nudgeCount = Math.max(0, nudgeCount);
        resultSummary = truncate(Copies.trimmed(resultSummary), MAX_SUMMARY_LENGTH);
        errorDetail = truncate(Copies.trimmed(errorDetail), MAX_ERROR_LENGTH);
        lastWorkerStatus = truncate(Copies.trimmed(lastWorkerStatus), MAX_WORKER_STATUS_LENGTH);
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        updatedAt = updatedAt == null ? createdAt : updatedAt;
        lastActivityAt = lastActivityAt == null ? createdAt : lastActivityAt;
    }

    SessionDelegation withDispatched(SessionDelegationStatus nextStatus, String workerStatus, Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, nextStatus, autoRetry, retryCount, maxRetries, nudgeCount,
            maxNudges, resultSummary, errorDetail, workerStatus, at, lastNudgedAt, lastRetriedAt, createdAt, at,
            completedAt);
    }

    SessionDelegation withSynced(SessionDelegationStatus nextStatus, String workerStatus, Instant activityAt,
        String summary, String error, Instant at) {
        Instant nextCompleted = nextStatus.terminal() ? (completedAt == null ? at : completedAt) : completedAt;
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, nextStatus, autoRetry, retryCount, maxRetries, nudgeCount,
            maxNudges, summary, error, workerStatus, activityAt, lastNudgedAt, lastRetriedAt, createdAt, at,
            nextCompleted);
    }

    SessionDelegation withNudgeRecorded(Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, status, autoRetry, retryCount, maxRetries, nudgeCount + 1,
            maxNudges, resultSummary, errorDetail, lastWorkerStatus, lastActivityAt, at, lastRetriedAt, createdAt, at,
            completedAt);
    }

    SessionDelegation withStalled(String nextError, Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, SessionDelegationStatus.STALLED, autoRetry, retryCount,
            maxRetries, nudgeCount, maxNudges, resultSummary, nextError, lastWorkerStatus, lastActivityAt, lastNudgedAt,
            lastRetriedAt, createdAt, at, completedAt);
    }

    SessionDelegation withRetryRecorded(Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, SessionDelegationStatus.DISPATCHED, autoRetry,
            retryCount + 1, maxRetries, nudgeCount, maxNudges, resultSummary, errorDetail, lastWorkerStatus, at,
            lastNudgedAt, at, createdAt, at, null);
    }

    SessionDelegation withCancelled(String nextError, Instant at) {
        return new SessionDelegation(id, projectId, masterSessionId, workerSessionId, title, objective, objectiveHash,
            acceptanceCriteria, workspace, worktreeIsolated, SessionDelegationStatus.CANCELLED, autoRetry, retryCount,
            maxRetries, nudgeCount, maxNudges, resultSummary, nextError, lastWorkerStatus, lastActivityAt, lastNudgedAt,
            lastRetriedAt, createdAt, at, at);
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
}
