package com.pilot.core.coordination;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.pilot.core.session.model.Session;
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
    Instant completedAt, Instant mergedAt) {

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

    /**
     * 判断 {@code worktreeIsolated=true} 是否被授权放行跨目录作用域检查：
     * 仅允许同一非空 {@code projectId}，或双方均无 {@code projectId} 且目标目录是归属主会话作用域的真实 linked git worktree。
     */
    static boolean isAuthorizedWorktreeBypass(Session master, Session worker, boolean worktreeIsolated,
        CoordinationScopeResolver scopes) {
        if (!worktreeIsolated) {
            return false;
        }
        if (master.projectId() != null && master.projectId().equals(worker.projectId())) {
            return true;
        }
        return master.projectId() == null && worker.projectId() == null
            && isLinkedGitWorktree(worker.workspace(), scopes.resolve(master));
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
        List<SessionDelegation> terminal = delegations.stream().filter(d -> d.status().terminal()).toList();
        int excess = terminal.size() - maxRetained;
        if (excess <= 0) {
            return;
        }
        Set<String> evictIds = terminal.stream().sorted(Comparator.comparing(SessionDelegation::effectiveFinishedAt))
            .limit(excess).map(SessionDelegation::id).collect(Collectors.toSet());
        delegations.removeIf(d -> evictIds.contains(d.id()));
    }

    /**
     * 校验 {@code workerWorkspace} 是否确为归属 {@code masterScope} 仓库的真实 linked git worktree：
     * 要求存在常规文件 {@code .git}，且其 {@code gitdir:} 解析路径落入 {@code masterScope} 范围。
     */
    static boolean isLinkedGitWorktree(String workerWorkspace, ProjectCoordinationScope masterScope) {
        if (workerWorkspace == null || workerWorkspace.isBlank() || masterScope == null || masterScope.isEmpty()) {
            return false;
        }
        try {
            Path workerDir = Path.of(workerWorkspace.strip()).toAbsolutePath().normalize();
            Path dotGit = workerDir.resolve(".git");
            if (!Files.isRegularFile(dotGit)) {
                return false;
            }
            for (String line : Files.readAllLines(dotGit, StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (trimmed.regionMatches(true, 0, "gitdir:", 0, "gitdir:".length())) {
                    String rawTarget = trimmed.substring("gitdir:".length()).strip();
                    if (rawTarget.isEmpty()) {
                        return false;
                    }
                    Path gitDir = Path.of(rawTarget);
                    Path resolved = (gitDir.isAbsolute() ? gitDir : workerDir.resolve(gitDir)).normalize();
                    return masterScope.includes(resolved);
                }
            }
            return false;
        } catch (IOException | InvalidPathException failure) {
            return false;
        }
    }
}
