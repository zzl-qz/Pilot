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
import java.util.Optional;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.PendingApproval;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.core.workspace.RealPaths;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.multi.AgentManagerService.ArtifactPreview;
import com.pilot.server.multi.AgentManagerService.ManagedSessionView;
import com.pilot.server.multi.AgentManagerService.Overview;
import com.pilot.server.multi.AgentManagerService.PendingApprovalItem;
import com.pilot.server.multi.AgentManagerService.PendingQuestionItem;
import com.pilot.server.multi.AgentManagerService.Summary;
import com.pilot.server.multi.AgentManagerService.WorkspaceGroup;
import com.pilot.server.multi.SubagentService.PendingSubagentApproval;
import com.pilot.server.multi.SubagentService.SubagentSummary;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.work.products.WorkProductService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 跨工作区总览快照聚合器：扫描项目、会话、子代理、待审批、待回答与最新产物，并按工作区归组排序。
 */
@Slf4j
class AgentManagerOverviewAggregator {

    private static final int MAX_RECENT_ARTIFACTS = 3; // 单会话总览最多展示的最新产物条数
    private static final String SCRATCH_GROUP_KEY = "__scratch__"; // 临时随手会话虚拟分组键
    private static final String STANDALONE_GROUP_KEY = "__standalone__"; // 无工作区独立会话虚拟分组键

    private final SessionRepository sessions; // 会话仓储
    private final ProjectRepository projects; // 项目仓储
    private final RunRegistry runs; // 活跃运行与工作区锁注册表
    private final ApprovalBroker approvals; // 全局审批代理
    private final QuestionBroker questions; // 全局问答代理

    AgentManagerOverviewAggregator(SessionRepository sessions, ProjectRepository projects, RunRegistry runs,
        ApprovalBroker approvals, QuestionBroker questions) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.projects = Checks.isNotNull(projects, "projects 不能为空");
        this.runs = Checks.isNotNull(runs, "runs 不能为空");
        this.approvals = Checks.isNotNull(approvals, "approvals 不能为空");
        this.questions = Checks.isNotNull(questions, "questions 不能为空");
    }

    /** 汇总全部项目与非侧边未归档会话的实时运行态势、统一待办收件箱与最新产物。 */
    Overview buildOverview(SubagentService subagents, WorkProductService workProducts) {
        List<Project> allProjects = projects.list();
        Map<String, Project> projectById = new LinkedHashMap<>();
        allProjects.forEach(project -> projectById.put(project.id(), project));

        // 侧边会话不单列，子代理的工作量后面记回它所属的主会话。
        List<Session> eligible = sessions.list().stream().filter(s -> !s.isSide() && !s.archived()).toList();
        Map<String, String> titles = new HashMap<>();
        eligible.forEach(session -> titles.put(session.id(), session.title()));

        // 分别采集子代理运行态、统一待审批收件箱与待回答收件箱
        SubagentScan subScan = scanSubagents(subagents, eligible, titles);
        Map<String, List<PendingApprovalItem>> approvalsBySession = new LinkedHashMap<>();
        List<PendingApprovalItem> allApprovals = collectPendingApprovals(subScan, titles, approvalsBySession);
        Map<String, List<PendingQuestionItem>> questionsBySession = new LinkedHashMap<>();
        List<PendingQuestionItem> allQuestions = collectPendingQuestions(titles, questionsBySession);

        // 先为已登记项目预建工作区分桶，再逐会话组装视图并累计统计指标
        Map<String, WorkspaceBucket> buckets = new LinkedHashMap<>();
        for (Project project : allProjects) {
            buckets.put(project.id(), new WorkspaceBucket(project.id(), project.name(),
                Copies.text(project.primaryFolder()), project.updatedAt(), new ArrayList<>()));
        }

        int activeRuns = 0;
        int totalSubagents = 0;
        int totalArtifacts = 0;
        // 总数从即将展示的这批会话里累计，避免隐去的会话还被算进来。
        for (Session session : eligible) {
            ManagedSessionView view = buildSessionView(session, workProducts,
                subScan.getActiveCounts().getOrDefault(session.id(), 0),
                approvalsBySession.getOrDefault(session.id(), List.of()),
                questionsBySession.getOrDefault(session.id(), List.of()));
            if (view.running()) {
                activeRuns++;
            }
            totalSubagents += view.activeSubagents();
            totalArtifacts += view.recentArtifacts().size();
            bucketForSession(session, projectById, buckets).getSessions().add(view);
        }

        List<WorkspaceGroup> groups = finalizeWorkspaces(buckets);
        Summary summary = new Summary(groups.size(), activeRuns, totalSubagents, allApprovals.size(),
            allQuestions.size(), totalArtifacts);
        return new Overview(summary, groups, allApprovals, allQuestions, Instant.now());
    }

    /** 某个会话的子任务读不到时，其他项目的总览仍然可以打开。 */
    List<SubagentSummary> listSubagentsSafely(SubagentService service, String sessionId) {
        try {
            return service.list(sessionId);
        } catch (RuntimeException error) {
            log.debug("读取会话 {} 子代理列表失败：{}", sessionId, error.getMessage());
            return List.of();
        }
    }

    /** 优先用审批请求已经注明的风险等级，缺少时再从操作和运行范围判断。 */
    static PermissionTier resolveTier(String declared, String toolName, Map<String, Object> args) {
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

    /** 有些旧调用只在调用编号前面带了子代理 ID，参数里找不到再拆编号。 */
    static String extractAgentId(String callId, Map<String, Object> args) {
        String fromArgs = extractString(args, "agentId");
        if (!fromArgs.isEmpty()) {
            return fromArgs;
        }
        int colon = callId != null && callId.startsWith("agent_") ? callId.indexOf(':') : -1;
        return colon > 0 ? callId.substring(0, colon) : "";
    }

    static String extractString(Map<String, Object> args, String key) {
        return args != null && args.get(key) instanceof String raw && !raw.isBlank() ? raw.strip() : "";
    }

    /** 扫一遍子代理，同时记下活动数量、子会话归属和待审批的工具调用。 */
    private SubagentScan scanSubagents(SubagentService service, List<Session> eligible, Map<String, String> titles) {
        Map<String, Integer> activeCounts = new HashMap<>();
        Map<String, SubagentOwner> childToOwner = new HashMap<>();
        Map<String, PendingApprovalItem> subApprovals = new LinkedHashMap<>();
        if (service == null) {
            return new SubagentScan(activeCounts, childToOwner, subApprovals);
        }

        for (Session session : eligible) {
            int active = scanSessionSubagents(service, session, titles, childToOwner, subApprovals);
            if (active > 0) activeCounts.put(session.id(), active);
        }
        return new SubagentScan(activeCounts, childToOwner, subApprovals);
    }

    /** 子会话发出的审批要回到主会话展示，先把两者的关系存好。 */
    private int scanSessionSubagents(SubagentService service, Session session, Map<String, String> titles,
        Map<String, SubagentOwner> childToOwner, Map<String, PendingApprovalItem> subApprovals) {
        int active = 0;
        for (SubagentSummary sub : listSubagentsSafely(service, session.id())) {
            if (sub.live() || "running".equals(sub.status())) active++;
            if (sub.childSessionId() != null && !sub.childSessionId().isBlank()) {
                childToOwner.put(sub.childSessionId(), new SubagentOwner(session.id(), sub.agentId()));
            }
            collectSubagentApprovals(session, sub, titles, subApprovals);
        }
        return active;
    }

    /** 同一次工具调用只展示一条审批，没带可撤销说明时用风险等级自带的说明。 */
    private static void collectSubagentApprovals(Session session, SubagentSummary sub, Map<String, String> titles,
        Map<String, PendingApprovalItem> subApprovals) {
        for (PendingSubagentApproval item : sub.pendingApprovals()) {
            PermissionTier tier = resolveTier(item.safetyTier(), item.toolName(), null);
            String note = Copies.trimmed(item.reversibilityNote());
            subApprovals.putIfAbsent(item.callId(),
                new PendingApprovalItem(item.callId(), session.id(), titles.getOrDefault(session.id(), session.title()),
                    sub.agentId(), item.toolName(), item.argsSummary(), tier.name(),
                    note.isEmpty() ? tier.reversibilityNote() : note, parseInstantOrNow(item.requestedAt())));
        }
    }

    /** 汇总主会话和子代理两处的审批，同一个调用不能让用户点两次。 */
    private List<PendingApprovalItem> collectPendingApprovals(SubagentScan scan, Map<String, String> titles,
        Map<String, List<PendingApprovalItem>> bySession) {
        Map<String, PendingApprovalItem> merged = new LinkedHashMap<>();
        for (PendingApproval raw : approvals.pending()) {
            String rawSid = Copies.trimmed(raw.sessionId());
            // 从子会话来的请求要带回父会话标题，同时保留实际发起的子代理。
            SubagentOwner owner = scan.getChildToOwner().get(rawSid);
            String sid = owner != null ? owner.getParentSessionId() : rawSid;
            String agentId = owner != null ? owner.getAgentId() : extractAgentId(raw.callId(), raw.args());
            PermissionTier tier = resolveTier(extractString(raw.args(), "safetyTier"), raw.toolName(), raw.args());
            String note = extractString(raw.args(), "reversibilityNote");
            merged.put(raw.callId(),
                new PendingApprovalItem(raw.callId(), sid, resolveSessionTitle(sid, titles), agentId, raw.toolName(),
                    Copies.text(raw.argsSummary()), tier.name(), note.isEmpty() ? tier.reversibilityNote() : note,
                    raw.requestedAt()));
        }

        // 合并子代理侧待审批项，并在主代理缺省 agentId 时补全归属子代理标识
        for (PendingApprovalItem subItem : scan.getPendingApprovals().values()) {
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

        // 先把全局列表按等待时间排好，再分到各个会话，保持两边看到的顺序一致。
        List<PendingApprovalItem> sorted = merged.values().stream()
            .sorted(Comparator
                .comparing(PendingApprovalItem::requestedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(PendingApprovalItem::callId))
            .toList();
        sorted.stream().filter(item -> !item.sessionId().isEmpty())
            .forEach(item -> bySession.computeIfAbsent(item.sessionId(), ignored -> new ArrayList<>()).add(item));
        return sorted;
    }

    /** 最早等回答的问题排在前面，没有会话归属的问题仍保留在总列表里。 */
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

    /** 用实际运行中的任务和会话锁判断当前是只读还是可写，空闲会话不显示模式。 */
    private ManagedSessionView buildSessionView(Session session, WorkProductService workProducts, int activeSubagents,
        List<PendingApprovalItem> sessionApprovals, List<PendingQuestionItem> sessionQuestions) {
        Optional<String> activeRun = runs.activeRun(session.id());
        boolean running = activeRun.isPresent();
        String mode = running
            ? runs.lockOfSession(session.id()).map(lock -> lock.readOnly() ? "plan" : "write").orElse("write") : "";
        return new ManagedSessionView(session.id(), session.title(), Copies.text(session.workspace()),
            Copies.text(session.projectId()), session.scratch(), running, activeRun.orElse(""), mode, activeSubagents,
            List.copyOf(sessionApprovals), List.copyOf(sessionQuestions),
            loadRecentArtifacts(workProducts, session.id()), session.updatedAt());
    }

    /** 总览只需要最近几份产物的标题和验证状态，读取失败不影响任务本身。 */
    private List<ArtifactPreview> loadRecentArtifacts(WorkProductService service, String sessionId) {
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

    /** 有项目归项目，没绑定项目的再按临时会话、工作目录、独立会话来分。 */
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
        // 同一目录里的非项目会话也放在一起，让用户能按工作区找回来。
        String ws = Copies.trimmed(session.workspace());
        if (!ws.isEmpty()) {
            return buckets.computeIfAbsent("ws:" + normalizePathKey(ws), ignored -> new WorkspaceBucket("",
                workspaceDisplayName(ws), ws, session.updatedAt(), new ArrayList<>()));
        }
        return buckets.computeIfAbsent(STANDALONE_GROUP_KEY,
            ignored -> new WorkspaceBucket("", "独立会话", "", session.updatedAt(), new ArrayList<>()));
    }

    /** 先在每个工作区里排会话，再比较工作区，等着用户处理的放在最前面。 */
    private List<WorkspaceGroup> finalizeWorkspaces(Map<String, WorkspaceBucket> buckets) {
        Comparator<ManagedSessionView> sessionOrder =
            Comparator.<ManagedSessionView>comparingInt(s -> hasPending(s) ? 0 : 1)
                .thenComparingInt(s -> (s.running() || s.activeSubagents() > 0) ? 0 : 1)
                .thenComparing(ManagedSessionView::updatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(ManagedSessionView::sessionId);

        List<WorkspaceGroup> groups = new ArrayList<>();
        Map<WorkspaceGroup, Instant> sortTimes = new HashMap<>();
        for (WorkspaceBucket bucket : buckets.values()) {
            List<ManagedSessionView> sorted = bucket.getSessions().stream().sorted(sessionOrder).toList();
            WorkspaceGroup group = new WorkspaceGroup(bucket.getProjectId(), bucket.getProjectName(),
                bucket.getWorkspacePath(), sorted);
            groups.add(group);
            // 空项目没有会话可参考，沿用项目自身的更新时间。
            Instant latest = sorted.isEmpty() ? bucket.getUpdatedAt() : sorted.getFirst().updatedAt();
            sortTimes.put(group, latest == null ? Instant.EPOCH : latest);
        }

        // 优先置顶有待办审批/问答的工作区，其次运行中、非空工作区，最后按最新活跃时间倒序
        groups.sort(Comparator
            .<WorkspaceGroup>comparingInt(
                g -> g.sessions().stream().anyMatch(AgentManagerOverviewAggregator::hasPending) ? 0 : 1)
            .thenComparingInt(g -> g.sessions().stream().anyMatch(s -> s.running() || s.activeSubagents() > 0) ? 0 : 1)
            .thenComparingInt(g -> g.sessions().isEmpty() ? 1 : 0)
            .thenComparing(g -> sortTimes.getOrDefault(g, Instant.EPOCH), Comparator.reverseOrder())
            .thenComparing(WorkspaceGroup::projectName));
        return List.copyOf(groups);
    }

    private String resolveSessionTitle(String sessionId, Map<String, String> cache) {
        return sessionId.isEmpty() ? ""
            : cache.computeIfAbsent(sessionId, id -> sessions.find(id).map(Session::title).orElse(id));
    }

    private static boolean hasPending(ManagedSessionView session) {
        return !session.pendingApprovals().isEmpty() || !session.pendingQuestions().isEmpty();
    }

    /** 同一个目录可能有多种写法，能取到真实路径时优先按真实路径分组。 */
    private static String normalizePathKey(String raw) {
        try {
            return RealPaths.realOrAbsolute(raw).toLowerCase(Locale.ROOT);
        } catch (InvalidPathException error) {
            log.debug("规范化工作区路径失败，回退原始文本：{}", raw);
            return raw.strip().toLowerCase(Locale.ROOT);
        }
    }

    /** 列表尽量只显示最后一层目录，遇到其他系统的路径格式还可以显示原文。 */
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

    @Getter
    private static class WorkspaceBucket {
        private final String projectId; // 项目主键，非项目分组为空串
        private final String projectName; // 工作区显示名称
        private final String workspacePath; // 工作区主目录路径
        private final Instant updatedAt; // 分组基准更新时间
        private final List<ManagedSessionView> sessions; // 归属该工作区的会话视图集合

        WorkspaceBucket(String projectId, String projectName, String workspacePath, Instant updatedAt,
            List<ManagedSessionView> sessions) {
            this.projectId = projectId;
            this.projectName = projectName;
            this.workspacePath = workspacePath;
            this.updatedAt = updatedAt;
            this.sessions = sessions;
        }
    }

    @Getter
    private static class SubagentOwner {
        private final String parentSessionId; // 父会话主键
        private final String agentId; // 子代理主键

        SubagentOwner(String parentSessionId, String agentId) {
            this.parentSessionId = parentSessionId;
            this.agentId = agentId;
        }
    }

    @Getter
    private static class SubagentScan {
        private final Map<String, Integer> activeCounts; // 各父会话当前活跃子代理计数
        private final Map<String, SubagentOwner> childToOwner; // 子会话主键到父会话及子代理映射
        private final Map<String, PendingApprovalItem> pendingApprovals; // 子代理侧收集到的待审批项

        SubagentScan(Map<String, Integer> activeCounts, Map<String, SubagentOwner> childToOwner,
            Map<String, PendingApprovalItem> pendingApprovals) {
            this.activeCounts = activeCounts;
            this.childToOwner = childToOwner;
            this.pendingApprovals = pendingApprovals;
        }
    }
}
