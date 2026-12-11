package com.pilot.server.multi;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.approval.PendingApproval;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.core.util.ListenerList;
import com.pilot.core.workspace.RealPaths;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.multi.SubagentService.PendingSubagentApproval;
import com.pilot.server.multi.SubagentService.SubagentSummary;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;
import com.pilot.server.work.products.WorkProductService;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨工作区 Agent 编排总览服务：聚合全部项目与独立/临时会话的运行态、子代理、待审批、待回答与最新产物，
 * 并提供跨工作区就地审批、问答与中止运行能力。
 */
@Service
@Slf4j
public class AgentManagerService {
    private static final int MAX_RECENT_ARTIFACTS = 3;
    private static final String SCRATCH_GROUP_KEY = "__scratch__";
    private static final String STANDALONE_GROUP_KEY = "__standalone__";

    private final SessionRepository sessions;
    private final ProjectRepository projects;
    private final RunRegistry runs;
    private final ApprovalBroker approvals;
    private final QuestionBroker questions;
    private final ListenerList<Runnable> changeListeners = new ListenerList<>();
    private final Runnable brokerListener = this::notifyChanged;
    private volatile SubagentService subagents;
    private volatile WorkProductService workProducts;
    private volatile RunStarter runStarter;

    @Autowired
    public AgentManagerService(SessionRepository sessions, ProjectRepository projects, RunRegistry runs,
        ApprovalBroker approvals, QuestionBroker questions) {
        this.sessions = Objects.requireNonNull(sessions, "sessions must not be null");
        this.projects = Objects.requireNonNull(projects, "projects must not be null");
        this.runs = Objects.requireNonNull(runs, "runs must not be null");
        this.approvals = Objects.requireNonNull(approvals, "approvals must not be null");
        this.questions = Objects.requireNonNull(questions, "questions must not be null");
        if (approvals instanceof InMemoryApprovalBroker memory) {
            memory.addListener(brokerListener);
        }
        questions.addListener(brokerListener);
    }

    @Autowired(required = false)
    public void setSubagents(SubagentService subagents) {
        this.subagents = subagents;
    }

    @Autowired(required = false)
    public void setWorkProducts(WorkProductService workProducts) {
        this.workProducts = workProducts;
    }

    @Autowired(required = false)
    public void setRunStarter(RunStarter runStarter) {
        this.runStarter = runStarter;
    }

    public void addChangeListener(Runnable listener) {
        changeListeners.add(listener);
    }

    public void removeChangeListener(Runnable listener) {
        changeListeners.remove(listener);
    }

    @PreDestroy
    public void shutdown() {
        if (approvals instanceof InMemoryApprovalBroker memory) {
            memory.removeListener(brokerListener);
        }
        questions.removeListener(brokerListener);
    }

    /** 汇总全部项目与所有非侧边、未归档会话的编排态势、待办收件箱与最新产物。 */
    public Overview overview() {
        List<Project> allProjects = projects.list();
        Map<String, Project> projectById = new LinkedHashMap<>();
        allProjects.forEach(p -> projectById.put(p.id(), p));
        List<Session> eligible = sessions.list().stream().filter(s -> !s.isSide() && !s.archived()).toList();
        Map<String, String> titles = new HashMap<>();
        eligible.forEach(s -> titles.put(s.id(), s.title()));

        SubagentScan subScan = scanSubagents(eligible, titles);
        Map<String, List<PendingApprovalItem>> approvalsBySession = new LinkedHashMap<>();
        List<PendingApprovalItem> allApprovals = collectPendingApprovals(subScan, titles, approvalsBySession);
        Map<String, List<PendingQuestionItem>> questionsBySession = new LinkedHashMap<>();
        List<PendingQuestionItem> allQuestions = collectPendingQuestions(titles, questionsBySession);

        Map<String, WorkspaceBucket> buckets = new LinkedHashMap<>();
        for (Project p : allProjects) {
            buckets.put(p.id(), new WorkspaceBucket(p.id(), p.name(), Copies.text(p.primaryFolder()), p.updatedAt(),
                new ArrayList<>()));
        }
        int activeRuns = 0;
        int totalSubagents = 0;
        int totalArtifacts = 0;
        for (Session session : eligible) {
            ManagedSessionView view = buildSessionView(session, subScan.activeCounts().getOrDefault(session.id(), 0),
                approvalsBySession.getOrDefault(session.id(), List.of()),
                questionsBySession.getOrDefault(session.id(), List.of()));
            if (view.running()) {
                activeRuns++;
            }
            totalSubagents += view.activeSubagents();
            totalArtifacts += view.recentArtifacts().size();
            bucketForSession(session, projectById, buckets).sessions().add(view);
        }
        List<WorkspaceGroup> groups = finalizeWorkspaces(buckets);
        Summary summary = new Summary(groups.size(), activeRuns, totalSubagents, allApprovals.size(),
            allQuestions.size(), totalArtifacts);
        return new Overview(summary, groups, allApprovals, allQuestions, Instant.now());
    }

    /** 就地人工批准或拒绝跨工作区待审批调用（单次显式确认，绝不写入任何自动放行记忆）。 */
    public ApprovalResolution resolveApproval(String callId, boolean approved, String reason) {
        return resolveApproval(callId, approved, reason, false);
    }

    /** 就地处理待审批调用，并强制校验 {@link PermissionTier#OUT_OF_SANDBOX_IRREVERSIBLE} 永不允许自动放行绕过。 */
    public ApprovalResolution resolveApproval(String callId, boolean approved, String reason, boolean autoAllow) {
        String cleanCallId = Checks.isNotBlank(callId, () -> new IllegalArgumentException("callId 不能为空"));
        PendingApproval brokerItem = approvals.find(cleanCallId).orElse(null);
        SubagentTarget subTarget = findSubagentTarget(cleanCallId, brokerItem);
        PermissionTier tier = resolveTierForItem(brokerItem, subTarget);
        if (autoAllow && approved && tier == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE) {
            throw new IllegalArgumentException("安全等级 OUT_OF_SANDBOX_IRREVERSIBLE 禁止自动放行或批量绕过，必须逐次人工确认");
        }
        String sessionId = brokerItem != null ? Copies.trimmed(brokerItem.sessionId()) : "";
        if (sessionId.isEmpty() && subTarget != null) {
            sessionId = subTarget.parentSessionId();
        }
        String agentId = subTarget != null ? subTarget.agentId()
            : extractAgentId(cleanCallId, brokerItem == null ? null : brokerItem.args());
        boolean resolved = delegateApprovalResolution(cleanCallId, subTarget, approved, reason);
        if (resolved) {
            notifyChanged();
        }
        return new ApprovalResolution(cleanCallId, sessionId, agentId, approved, resolved, tier.name());
    }

    /** 就地回答跨工作区待确认提问，唤醒等待中的 Agent 线程。 */
    public QuestionAnswerResult answerQuestion(String callId, String answer) {
        String cleanCallId = Checks.isNotBlank(callId, () -> new IllegalArgumentException("callId 不能为空"));
        String cleanAnswer = Checks.isNotBlank(answer, () -> new IllegalArgumentException("回答内容不能为空"));
        boolean resolved = questions.answer(cleanCallId, cleanAnswer);
        if (resolved) {
            notifyChanged();
        }
        return new QuestionAnswerResult(cleanCallId, cleanAnswer, resolved);
    }

    /** 取消指定会话当前活跃的运行（优先通过 {@link RunStarter}，缺省回退 {@link RunRegistry}）。 */
    public CancelRunResult cancelRun(String sessionId) {
        String cleanSessionId = Checks.isNotBlank(sessionId, () -> new IllegalArgumentException("sessionId 不能为空"));
        RunStarter starter = this.runStarter;
        Optional<String> active = runs.activeRun(cleanSessionId);
        if (active.isEmpty() && starter != null) {
            active = starter.activeRun(cleanSessionId);
        }
        if (active.isEmpty()) {
            return new CancelRunResult(cleanSessionId, "", false);
        }
        String runId = active.get();
        boolean cancelled;
        if (starter != null) {
            cancelled = starter.cancel(runId);
        } else {
            runs.unregister(runId);
            cancelled = true;
        }
        if (cancelled) {
            notifyChanged();
        }
        return new CancelRunResult(cleanSessionId, runId, cancelled);
    }

    private void notifyChanged() {
        changeListeners.broadcast(Runnable::run);
    }

    private SubagentScan scanSubagents(List<Session> eligible, Map<String, String> titles) {
        Map<String, Integer> activeCounts = new HashMap<>();
        Map<String, SubagentOwner> childToOwner = new HashMap<>();
        Map<String, PendingApprovalItem> subApprovals = new LinkedHashMap<>();
        SubagentService service = this.subagents;
        if (service == null) {
            return new SubagentScan(activeCounts, childToOwner, subApprovals);
        }
        for (Session session : eligible) {
            int active = 0;
            for (SubagentSummary sub : listSubagentsSafely(service, session.id())) {
                if (sub.live() || "running".equals(sub.status())) {
                    active++;
                }
                if (sub.childSessionId() != null && !sub.childSessionId().isBlank()) {
                    childToOwner.put(sub.childSessionId(), new SubagentOwner(session.id(), sub.agentId()));
                }
                for (PendingSubagentApproval item : sub.pendingApprovals()) {
                    PermissionTier tier = resolveTier(item.safetyTier(), item.toolName(), null);
                    String note = Copies.trimmed(item.reversibilityNote());
                    subApprovals.putIfAbsent(item.callId(),
                        new PendingApprovalItem(item.callId(), session.id(),
                            titles.getOrDefault(session.id(), session.title()), sub.agentId(), item.toolName(),
                            item.argsSummary(), tier.name(), note.isEmpty() ? tier.reversibilityNote() : note,
                            parseInstantOrNow(item.requestedAt())));
                }
            }
            if (active > 0) {
                activeCounts.put(session.id(), active);
            }
        }
        return new SubagentScan(activeCounts, childToOwner, subApprovals);
    }

    private List<PendingApprovalItem> collectPendingApprovals(SubagentScan scan, Map<String, String> titles,
        Map<String, List<PendingApprovalItem>> bySession) {
        Map<String, PendingApprovalItem> merged = new LinkedHashMap<>();
        for (PendingApproval raw : approvals.pending()) {
            String rawSid = Copies.trimmed(raw.sessionId());
            SubagentOwner owner = scan.childToOwner().get(rawSid);
            String sid = owner != null ? owner.parentSessionId() : rawSid;
            String agentId = owner != null ? owner.agentId() : extractAgentId(raw.callId(), raw.args());
            PermissionTier tier = resolveTier(extractString(raw.args(), "safetyTier"), raw.toolName(), raw.args());
            String note = extractString(raw.args(), "reversibilityNote");
            merged.put(raw.callId(),
                new PendingApprovalItem(raw.callId(), sid, resolveSessionTitle(sid, titles), agentId, raw.toolName(),
                    Copies.text(raw.argsSummary()), tier.name(), note.isEmpty() ? tier.reversibilityNote() : note,
                    raw.requestedAt()));
        }
        for (PendingApprovalItem subItem : scan.pendingApprovals().values()) {
            PendingApprovalItem existing = merged.get(subItem.callId());
            if (existing == null) {
                merged.put(subItem.callId(), subItem);
            } else if (existing.agentId().isEmpty() && !subItem.agentId().isEmpty()) {
                merged.put(subItem.callId(),
                    new PendingApprovalItem(existing.callId(), existing.sessionId(), existing.sessionTitle(),
                        subItem.agentId(), existing.toolName(), existing.argsSummary(), existing.safetyTier(),
                        existing.reversibilityNote(), existing.requestedAt()));
            }
        }
        List<PendingApprovalItem> sorted =
            merged.values().stream()
                .sorted(Comparator
                    .comparing(PendingApprovalItem::requestedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(PendingApprovalItem::callId))
                .toList();
        sorted.stream().filter(item -> !item.sessionId().isEmpty())
            .forEach(item -> bySession.computeIfAbsent(item.sessionId(), ignored -> new ArrayList<>()).add(item));
        return sorted;
    }

    private List<PendingQuestionItem> collectPendingQuestions(Map<String, String> titles,
        Map<String, List<PendingQuestionItem>> bySession) {
        List<PendingQuestionItem> sorted = questions.pending().stream().map(raw -> {
            String sid = Copies.trimmed(raw.sessionId());
            return new PendingQuestionItem(raw.callId(), sid, resolveSessionTitle(sid, titles), raw.question(),
                Copies.list(raw.options()), raw.recommendedIndex(), Copies.text(raw.stepHint()), raw.requestedAt());
        }).sorted(
            Comparator.comparing(PendingQuestionItem::requestedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(PendingQuestionItem::callId))
            .toList();
        sorted.stream().filter(item -> !item.sessionId().isEmpty())
            .forEach(item -> bySession.computeIfAbsent(item.sessionId(), ignored -> new ArrayList<>()).add(item));
        return sorted;
    }

    private ManagedSessionView buildSessionView(Session session, int activeSubagents,
        List<PendingApprovalItem> sessionApprovals, List<PendingQuestionItem> sessionQuestions) {
        Optional<String> activeRun = runs.activeRun(session.id());
        boolean running = activeRun.isPresent();
        String mode = running
            ? runs.lockOfSession(session.id()).map(lock -> lock.readOnly() ? "plan" : "write").orElse("write") : "";
        return new ManagedSessionView(session.id(), session.title(), Copies.text(session.workspace()),
            Copies.text(session.projectId()), session.scratch(), running, activeRun.orElse(""), mode, activeSubagents,
            List.copyOf(sessionApprovals), List.copyOf(sessionQuestions), loadRecentArtifacts(session.id()),
            session.updatedAt());
    }

    private List<ArtifactPreview> loadRecentArtifacts(String sessionId) {
        WorkProductService service = this.workProducts;
        if (service == null) {
            return List.of();
        }
        try {
            return service.list(sessionId).stream().limit(MAX_RECENT_ARTIFACTS)
                .map(p -> new ArtifactPreview(p.id(), p.title(), p.kind(), p.verification().status(), p.createdAt()))
                .toList();
        } catch (RuntimeException error) {
            log.debug("读取会话 {} 最新产物失败：{}", sessionId, error.getMessage());
            return List.of();
        }
    }

    private WorkspaceBucket bucketForSession(Session session, Map<String, Project> projectById,
        Map<String, WorkspaceBucket> buckets) {
        String pid = Copies.trimmed(session.projectId());
        if (!pid.isEmpty() && projectById.containsKey(pid)) {
            return buckets.get(pid);
        }
        if (session.scratch()) {
            return buckets.computeIfAbsent(SCRATCH_GROUP_KEY,
                ignored -> new WorkspaceBucket("", "临时随手会话", "", session.updatedAt(), new ArrayList<>()));
        }
        String ws = Copies.trimmed(session.workspace());
        if (!ws.isEmpty()) {
            return buckets.computeIfAbsent("ws:" + normalizePathKey(ws), ignored -> new WorkspaceBucket("",
                workspaceDisplayName(ws), ws, session.updatedAt(), new ArrayList<>()));
        }
        return buckets.computeIfAbsent(STANDALONE_GROUP_KEY,
            ignored -> new WorkspaceBucket("", "独立会话", "", session.updatedAt(), new ArrayList<>()));
    }

    private List<WorkspaceGroup> finalizeWorkspaces(Map<String, WorkspaceBucket> buckets) {
        Comparator<ManagedSessionView> sessionOrder =
            Comparator.<ManagedSessionView>comparingInt(s -> hasPending(s) ? 0 : 1)
                .thenComparingInt(s -> (s.running() || s.activeSubagents() > 0) ? 0 : 1)
                .thenComparing(ManagedSessionView::updatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(ManagedSessionView::sessionId);
        List<WorkspaceGroup> groups = new ArrayList<>();
        Map<WorkspaceGroup, Instant> sortTimes = new HashMap<>();
        for (WorkspaceBucket bucket : buckets.values()) {
            List<ManagedSessionView> sorted = bucket.sessions().stream().sorted(sessionOrder).toList();
            WorkspaceGroup group =
                new WorkspaceGroup(bucket.projectId(), bucket.projectName(), bucket.workspacePath(), sorted);
            groups.add(group);
            sortTimes.put(group, sorted.isEmpty() ? bucket.updatedAt() : sorted.getFirst().updatedAt());
        }
        groups.sort(Comparator
            .<WorkspaceGroup>comparingInt(g -> g.sessions().stream().anyMatch(AgentManagerService::hasPending) ? 0 : 1)
            .thenComparingInt(g -> g.sessions().stream().anyMatch(s -> s.running() || s.activeSubagents() > 0) ? 0 : 1)
            .thenComparingInt(g -> g.sessions().isEmpty() ? 1 : 0)
            .thenComparing(g -> sortTimes.getOrDefault(g, Instant.EPOCH), Comparator.reverseOrder())
            .thenComparing(WorkspaceGroup::projectName));
        return List.copyOf(groups);
    }

    private boolean delegateApprovalResolution(String callId, SubagentTarget target, boolean approved, String reason) {
        SubagentService service = this.subagents;
        if (service != null && target != null) {
            try {
                if (service.resolveApproval(target.parentSessionId(), target.agentId(), callId, approved, reason)
                    .resolved()) {
                    return true;
                }
            } catch (NoSuchElementException notLive) {
                log.debug("子代理审批项 {} 不在活跃列表，回落至 ApprovalBroker：{}", callId, notLive.getMessage());
            }
        }
        return approvals.resolve(callId, approved, reason);
    }

    private SubagentTarget findSubagentTarget(String callId, PendingApproval brokerItem) {
        SubagentService service = this.subagents;
        if (service == null) {
            return null;
        }
        String hint = brokerItem == null ? "" : Copies.trimmed(brokerItem.sessionId());
        List<String> sessionIds = new ArrayList<>();
        if (!hint.isEmpty()) {
            sessionIds.add(hint);
        }
        sessions.list().stream().filter(s -> !s.isSide() && !s.archived() && !s.id().equals(hint)).map(Session::id)
            .forEach(sessionIds::add);
        for (String sid : sessionIds) {
            for (SubagentSummary sub : listSubagentsSafely(service, sid)) {
                PendingSubagentApproval match = sub.pendingApprovals().stream()
                    .filter(item -> callId.equals(item.callId())).findFirst().orElse(null);
                if (match != null) {
                    return new SubagentTarget(sid, sub.agentId(), match);
                }
            }
        }
        return null;
    }

    private List<SubagentSummary> listSubagentsSafely(SubagentService service, String sessionId) {
        try {
            return service.list(sessionId);
        } catch (RuntimeException error) {
            log.debug("读取会话 {} 子代理列表失败：{}", sessionId, error.getMessage());
            return List.of();
        }
    }

    private static String extractString(Map<String, Object> args, String key) {
        return args != null && args.get(key) instanceof String raw && !raw.isBlank() ? raw.strip() : "";
    }

    private static PermissionTier resolveTierForItem(PendingApproval brokerItem, SubagentTarget target) {
        if (brokerItem != null) {
            return resolveTier(extractString(brokerItem.args(), "safetyTier"), brokerItem.toolName(),
                brokerItem.args());
        }
        return target == null ? PermissionTier.IN_SANDBOX
            : resolveTier(target.item().safetyTier(), target.item().toolName(), null);
    }

    private static PermissionTier resolveTier(String declared, String toolName, Map<String, Object> args) {
        PermissionTier parsed = PermissionTier.parse(declared);
        if (parsed != null) {
            return parsed;
        }
        boolean unsandboxed = args != null
            && (Boolean.TRUE.equals(args.get("unsandboxed")) || "unsandboxed_once".equals(args.get("sandboxMode")));
        boolean outside = args != null && Boolean.TRUE.equals(args.get("outsideWorkspace"));
        boolean destructive = args != null && Boolean.TRUE.equals(args.get("destructive"));
        return PermissionTier.classify(toolName, args, true, destructive, unsandboxed, outside);
    }

    private static String extractAgentId(String callId, Map<String, Object> args) {
        String fromArgs = extractString(args, "agentId");
        if (!fromArgs.isEmpty()) {
            return fromArgs;
        }
        int colon = callId != null && callId.startsWith("agent_") ? callId.indexOf(':') : -1;
        return colon > 0 ? callId.substring(0, colon) : "";
    }

    private String resolveSessionTitle(String sessionId, Map<String, String> cache) {
        return sessionId.isEmpty() ? ""
            : cache.computeIfAbsent(sessionId, id -> sessions.find(id).map(Session::title).orElse(id));
    }

    private static boolean hasPending(ManagedSessionView session) {
        return !session.pendingApprovals().isEmpty() || !session.pendingQuestions().isEmpty();
    }

    private static String normalizePathKey(String raw) {
        try {
            return RealPaths.realOrAbsolute(raw).toLowerCase(Locale.ROOT);
        } catch (InvalidPathException error) {
            log.debug("规范化工作区路径失败，回退原始文本：{}", raw);
            return raw.strip().toLowerCase(Locale.ROOT);
        }
    }

    private static String workspaceDisplayName(String workspacePath) {
        try {
            Path name = Path.of(workspacePath).getFileName();
            return name == null ? workspacePath : name.toString();
        } catch (InvalidPathException error) {
            log.debug("提取工作区显示名失败，回退路径文本：{}", workspacePath);
            return workspacePath;
        }
    }

    private static Instant parseInstantOrNow(String raw) {
        if (raw == null || raw.isBlank()) {
            return Instant.now();
        }
        try {
            return Instant.parse(raw.strip());
        } catch (RuntimeException error) {
            log.debug("解析时间戳失败，回退当前时间：{}", raw);
            return Instant.now();
        }
    }

    private record WorkspaceBucket(String projectId, String projectName, String workspacePath, Instant updatedAt,
        List<ManagedSessionView> sessions) {
    }

    private record SubagentOwner(String parentSessionId, String agentId) {
    }

    private record SubagentScan(Map<String, Integer> activeCounts, Map<String, SubagentOwner> childToOwner,
        Map<String, PendingApprovalItem> pendingApprovals) {
    }

    private record SubagentTarget(String parentSessionId, String agentId, PendingSubagentApproval item) {
    }

    public record Summary(int totalWorkspaces, int activeRuns, int activeSubagents, int pendingApprovals,
        int pendingQuestions, int recentArtifacts) {
    }

    public record Overview(Summary summary, List<WorkspaceGroup> workspaces,
        List<PendingApprovalItem> allPendingApprovals, List<PendingQuestionItem> allPendingQuestions,
        Instant generatedAt) {
    }

    public record WorkspaceGroup(String projectId, String projectName, String workspacePath,
        List<ManagedSessionView> sessions) {
    }

    public record ManagedSessionView(String sessionId, String title, String workspace, String projectId,
        boolean scratch, boolean running, String runId, String mode, int activeSubagents,
        List<PendingApprovalItem> pendingApprovals, List<PendingQuestionItem> pendingQuestions,
        List<ArtifactPreview> recentArtifacts, Instant updatedAt) {
    }

    public record PendingApprovalItem(String callId, String sessionId, String sessionTitle, String agentId,
        String toolName, String argsSummary, String safetyTier, String reversibilityNote, Instant requestedAt) {
    }

    public record PendingQuestionItem(String callId, String sessionId, String sessionTitle, String question,
        List<String> options, Integer recommendedIndex, String stepHint, Instant requestedAt) {
    }

    public record ArtifactPreview(String id, String title, String kind, String status, Instant updatedAt) {
    }

    public record ApprovalResolution(String callId, String sessionId, String agentId, boolean approved,
        boolean resolved, String safetyTier) {
    }

    public record QuestionAnswerResult(String callId, String answer, boolean resolved) {
    }

    public record CancelRunResult(String sessionId, String runId, boolean cancelled) {
    }
}
