package com.pilot.server.observability;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunRetrying;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.model.RequestTotals.Summary;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.RecoveryReportService;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.store.StorageHealthService;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.validation.WorkspaceFingerprint;
import com.pilot.server.workspace.RunSnapshotService;

/**
 * 任务诊断视图服务：汇总检查点阶段、重试状态、用量、后台命令、校验证据与存储健康并统一脱敏。
 */
@Component
public class TaskDiagnosticsService {

    public record Diagnostics(String sessionId, String sessionStatus, String activeRunId, String instanceId,
        String phase, int step, String lastSuccessfulStep, String nextAction, String leaseState, Long retryAttempt,
        Long retryDelayMs, String retryReason, Long elapsedSeconds, int modelRequests, long inputTokens,
        long outputTokens, long cachedInputTokens, boolean usageExact, String lastToolSummary,
        List<CommandView> commands, ValidationView validation, RecoveryView recovery, String storageHealth,
        Summary usageDetails) {
    }

    public record CommandView(String taskId, String command, String status, Integer exitCode, Long runningSeconds) {
    }

    public record ValidationView(boolean covered, String reason, String code, String candidateHash, String status,
        List<String> checks, Instant recordedAt, String runId) {
    }

    public record RecoveryView(String recoveredAt, String note, int count, String thisRunStartupState) {
    }

    private final SessionService sessions; // 会话与事件查询服务
    private final RunStateTracker runStates; // 运行检查点与实例追踪器
    private final ValidationLedger validations; // 校验证据账本
    private final RecoveryReportService recovery; // 启动恢复报告服务
    private final ObjectProvider<CommandTaskManager> commandTasks; // 后台命令管理器提供器
    private final StorageHealthService storageHealthService; // 存储健康状态汇报服务
    private RunSnapshotService snapshots; // 可选运行快照服务（无终态事件时兜底提取变更文件）

    public TaskDiagnosticsService(SessionService sessions, RunStateTracker runStates, ValidationLedger validations,
        RecoveryReportService recovery, ObjectProvider<CommandTaskManager> commandTasks,
        StorageHealthService storageHealthService) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runStates = Checks.isNotNull(runStates, "runStates 不能为空");
        this.validations = Checks.isNotNull(validations, "validations 不能为空");
        this.recovery = Checks.isNotNull(recovery, "recovery 不能为空");
        this.commandTasks = Checks.isNotNull(commandTasks, "commandTasks 不能为空");
        this.storageHealthService = Checks.isNotNull(storageHealthService, "storageHealthService 不能为空");
    }

    @Autowired(required = false)
    void setSnapshots(RunSnapshotService snapshots) {
        this.snapshots = snapshots;
    }

    /** 优先按最近一次启动事件查验证结果，历史不全时再从检查点找运行编号。 */
    public DiagnosticsController.ValidationView validationView(Session session) {
        Checks.isNotNull(session, "session 不能为空");
        String sessionId = session.id();
        List<EventEnvelope> events = sessions.events(sessionId);
        String latestRunId = latestRunId(events);
        RunCheckpoint checkpoint = latestRunId == null ? runStates.current(sessionId).orElse(null)
            : runStates.checkpoint(latestRunId).orElse(null);
        String runId = latestRunId != null ? latestRunId : checkpoint == null ? null : checkpoint.runId();
        ValidationLedger.Report report = evaluateValidation(sessionId, session, events, runId, checkpoint);
        return new DiagnosticsController.ValidationView(report, report.recent());
    }

    /** 重试、用量和最近的工具结果都取自同一次运行，别把上一轮的状态混进来。 */
    public Diagnostics diagnose(String sessionId) {
        Session session = sessions.find(sessionId).orElse(null);
        List<EventEnvelope> events = sessions.events(sessionId);
        String latestRunId = latestRunId(events);
        RunCheckpoint checkpoint = latestRunId == null ? runStates.current(sessionId).orElse(null)
            : runStates.checkpoint(latestRunId).orElse(null);
        String runId = latestRunId != null ? latestRunId : checkpoint == null ? null : checkpoint.runId();
        List<EventEnvelope> currentEvents =
            runId == null ? List.of() : events.stream().filter(event -> runId.equals(event.runId())).toList();
        RunUsageUpdated usage = last(currentEvents, RunUsageUpdated.class);
        RunRetrying retrying = currentRetry(currentEvents);
        ToolCompleted lastTool = last(currentEvents, ToolCompleted.class);
        RecoveryReportService.Snapshot recovered = recovery.latest();

        List<CommandView> commands = buildCommands(sessionId);
        // 账本按写入顺序保留旧到新的证据，与 ValidationLedger.report 的选取口径一致
        ValidationLedger.Report report = evaluateValidation(sessionId, session, events, runId, checkpoint);
        ValidationEvidence latestEvidence = report.latest();

        return new Diagnostics(sessionId, session == null ? "MISSING" : session.status().name(),
            runId == null ? null : Redaction.text(runId), Redaction.text(runStates.instanceId()),
            checkpoint == null ? "" : Redaction.text(checkpoint.phase()), checkpoint == null ? 0 : checkpoint.step(),
            Redaction.text(checkpoint == null ? "" : nullToEmpty(checkpoint.lastSuccessfulStep())),
            Redaction.text(checkpoint == null ? "" : nullToEmpty(checkpoint.nextAction())),
            Redaction.text(leaseState(checkpoint)), retrying == null ? null : (long)retrying.attempt(),
            retrying == null ? null : retrying.delayMs(), retrying == null ? "" : Redaction.text(retrying.reason()),
            checkpoint == null ? null : elapsed(checkpoint), usage == null ? 0 : usage.modelRequests(),
            usage == null ? 0 : usage.inputTokens(), usage == null ? 0 : usage.outputTokens(),
            usage == null ? 0 : usage.cachedInputTokens(), usage != null && usage.exact(),
            lastTool == null ? "" : Redaction.text(lastTool.resultSummary()), commands,
            new ValidationView(report.current(), Redaction.text(report.reason()), report.code(),
                Redaction.text(report.currentCandidateHash()), latestEvidence == null ? "" : latestEvidence.status(),
                latestEvidence == null ? List.of() : latestEvidence.checks().stream().map(Redaction::text).toList(),
                latestEvidence == null ? null : latestEvidence.recordedAt(),
                latestEvidence == null ? "" : Redaction.text(latestEvidence.runId())),
            new RecoveryView(recovered.recoveredAt().toString(), Redaction.text(recovered.note()), recovered.count(),
                recovered.completed() ? "已执行启动恢复" : "尚未执行启动恢复"),
            storageHealth(), usage == null ? null : usage.details());
    }

    /** 已结束的命令算到结束时间，仍在执行的命令算到现在。 */
    private List<CommandView> buildCommands(String sessionId) {
        CommandTaskManager manager = commandTasks.getIfAvailable();
        if (manager == null) {
            return List.of();
        }
        return manager.list(sessionId).stream().map(task -> new CommandView(task.taskId(),
            Redaction.text(task.command()), task.status(), task.exitCode(),
            task.startedAt() == null ? null : Math.max(0,
                Duration.between(task.startedAt(), task.finishedAt() == null ? Instant.now() : task.finishedAt())
                    .toSeconds())))
            .toList();
    }

    /** 只展示出问题的存储区域，具体原因先去掉敏感信息。 */
    private String storageHealth() {
        StorageHealthService.Snapshot snapshot = storageHealthService.snapshot();
        if (snapshot.healthy()) {
            return "正常";
        }
        return "降级：" + snapshot.issues().stream()
            .map(issue -> issue.area() + "（" + Redaction.text(issue.reason()) + "）").collect(Collectors.joining("；"));
    }

    /** 区分从没记录检查点、已经释放和仍由某个实例持有。 */
    private String leaseState(RunCheckpoint checkpoint) {
        if (checkpoint == null) {
            return "无";
        }
        if (checkpoint.owner() == null) {
            return "已释放（" + checkpoint.status() + "）";
        }
        return "持有者 " + checkpoint.owner() + "，到期 " + checkpoint.leaseExpiresAt();
    }

    /** 旧检查点可能没有心跳时间，此时无法判断等了多久，不能从 1970 年开始算。 */
    private static Long elapsed(RunCheckpoint checkpoint) {
        if (checkpoint.heartbeatAt() == null || checkpoint.heartbeatAt().toEpochMilli() == 0) {
            return null;
        }
        return Duration.between(checkpoint.heartbeatAt(), Instant.now()).toSeconds();
    }

    private static <T extends SessionEvent> T last(List<EventEnvelope> events, Class<T> type) {
        for (int index = events.size() - 1; index >= 0; index--) {
            if (type.isInstance(events.get(index).payload())) {
                return type.cast(events.get(index).payload());
            }
        }
        return null;
    }

    /** 从最近的启动事件认出这一轮，其他迟到的消息不能把当前运行改回去。 */
    private static String latestRunId(List<EventEnvelope> events) {
        for (int index = events.size() - 1; index >= 0; index--) {
            EventEnvelope event = events.get(index);
            if (event.payload() instanceof RunStarted && event.runId() != null && !event.runId().isBlank()) {
                return event.runId();
            }
        }
        return null;
    }

    /** 重试之后如果已经有工具、回复或结束消息，就不再显示仍在重试。 */
    private static RunRetrying currentRetry(List<EventEnvelope> events) {
        for (int index = events.size() - 1; index >= 0; index--) {
            SessionEvent event = events.get(index).payload();
            if (event instanceof RunRetrying retrying) {
                return retrying;
            }
            if (event instanceof ToolStarted || event instanceof ToolCompleted || event instanceof AssistantBlockEvent
                || event instanceof RunCompleted || event instanceof RunEnded || event instanceof RunFailed
                || event instanceof RunCancelled) {
                return null;
            }
        }
        return null;
    }

    /** 有验证记录就按当时检查的文件重算，没记录再看这轮有没有需要验证的改动。 */
    private ValidationLedger.Report evaluateValidation(String sessionId, Session session, List<EventEnvelope> events,
        String runId, RunCheckpoint checkpoint) {
        List<ValidationEvidence> recentEvidence = validations.recent(sessionId);
        if (!recentEvidence.isEmpty()) {
            // 用当前文件内容和最近一次验证时比较，避免把旧版本的通过结论沿用到现在。
            ValidationEvidence latestEvidence = recentEvidence.getLast();
            String currentCandidate =
                WorkspaceFingerprint.of(SessionLookup.workspaceOf(session), latestEvidence.files());
            return validations.report(sessionId, currentCandidate, true);
        }
        if (!hasAnyRun(events, checkpoint)) {
            return validations.report(sessionId, "", true);
        }
        // 已经跑过但没改到需要验证的代码，要和从未跑过区分开。
        String effectiveRunId = runId != null ? runId : lastRunEventId(events);
        List<String> changedFiles = latestRunChangedFiles(events, effectiveRunId);
        if (!VerificationCheck.touchesVerifiableCode(changedFiles)) {
            return validations.report(sessionId, "", false);
        }
        String currentCandidate = WorkspaceFingerprint.of(SessionLookup.workspaceOf(session), changedFiles);
        return validations.report(sessionId, currentCandidate, true);
    }

    /** 有些会话只留下检查点或结束事件，也能证明任务启动过。 */
    private static boolean hasAnyRun(List<EventEnvelope> events, RunCheckpoint checkpoint) {
        if (checkpoint != null) {
            return true;
        }
        for (EventEnvelope event : events) {
            SessionEvent payload = event.payload();
            if (payload instanceof RunStarted || payload instanceof RunCompleted || payload instanceof RunEnded
                || payload instanceof RunFailed || payload instanceof RunCancelled) {
                return true;
            }
        }
        return false;
    }

    /** 缺启动记录时，最近的结束、失败或取消事件也能指明是哪一次运行。 */
    private static String lastRunEventId(List<EventEnvelope> events) {
        for (int index = events.size() - 1; index >= 0; index--) {
            EventEnvelope event = events.get(index);
            SessionEvent payload = event.payload();
            if ((payload instanceof RunCompleted || payload instanceof RunEnded || payload instanceof RunFailed
                || payload instanceof RunCancelled || payload instanceof RunStarted) && event.runId() != null
                && !event.runId().isBlank()) {
                return event.runId();
            }
        }
        return null;
    }

    /** 从指定运行的结束事件收集改动文件，缺少结束信息才去找快照。 */
    private List<String> latestRunChangedFiles(List<EventEnvelope> events, String effectiveRunId) {
        LinkedHashSet<String> files = new LinkedHashSet<>();
        boolean sawTerminalWithChanges = false;
        for (int index = events.size() - 1; index >= 0; index--) {
            EventEnvelope event = events.get(index);
            if (effectiveRunId != null && !effectiveRunId.equals(event.runId())) {
                continue;
            }
            SessionEvent payload = event.payload();
            // 即使文件列表为空，也要记下已收到结束事件。
            if (payload instanceof RunCompleted completed) {
                files.addAll(completed.changedFiles());
                sawTerminalWithChanges = true;
            } else if (payload instanceof RunEnded ended) {
                files.addAll(ended.changedFiles());
                sawTerminalWithChanges = true;
            }
        }
        // 运行中断时可能来不及写结束事件，尝试从同一次运行的快照找文件。
        if (sawTerminalWithChanges || snapshots == null || effectiveRunId == null) return List.copyOf(files);
        RunSnapshotService.SnapshotMeta meta = snapshots.meta(effectiveRunId);
        if (meta == null) return List.copyOf(files);
        for (RunSnapshotService.SnapshotEntry entry : meta.files()) {
            if (entry.path() != null && !entry.path().isBlank()) files.add(entry.path());
        }
        return List.copyOf(files);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
