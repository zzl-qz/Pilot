package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;

import com.pilot.core.coordination.CoordinationClaim;
import com.pilot.core.coordination.CoordinationClaimKind;
import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.CoordinationRequest;
import com.pilot.core.coordination.CoordinationSessionView;
import com.pilot.core.coordination.CoordinationSnapshot;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.server.coordination.CoordinationWatchdog;
import com.pilot.server.coordination.SessionDelegationOrchestrator;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.multi.CoordinateSessionTool;
import com.pilot.server.multi.WorkspaceOverviewService;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.extern.slf4j.Slf4j;

/**
 * 会话能改哪些目录、其他人正在改哪些文件，都从这里查。
 * 提示里的占用情况只供参考，真正写文件时还要再查一次，避免两边同时动手。
 */
@Slf4j
class AgentRunPrepCoordination {

    private static final String STATUS_RUNNING = "RUNNING"; // 活跃运行中会话状态
    private static final String STATUS_WAITING_APPROVAL = "WAITING_APPROVAL"; // 等待审批中的会话状态

    private final SessionService sessions; // 会话元数据查询服务
    private final WorkspaceToolFactory toolFactory; // 工作区路径解析工厂
    private final CoordinateSessionTool.NegotiationGuard negotiationGuard =
        new CoordinateSessionTool.NegotiationGuard(); // 同会话协商频率防抖守卫

    private ProjectRepository projects; // 可选项目多目录仓储
    private GitWorktrees worktrees; // 可选 Git Worktree 管理器
    private WorkspaceOverviewService workspaceOverview; // 可选工作区看板服务
    private SessionCoordinationService coordination; // 可选多会话并发协调服务
    private SwarmBoardService swarmBoard; // 可选蜂群任务板服务
    private RunRegistry runRegistry; // 可选在途运行注册表
    private ObjectProvider<SessionDelegationOrchestrator> delegationOrchestratorProvider; // 等真正要派任务时再取委派服务
    private ObjectProvider<CoordinationWatchdog> coordinationWatchdogProvider; // 按需取得巡查任务进度的服务
    private SessionDelegationOrchestrator directDelegationOrchestrator; // 测试可以直接指定谁来接收委派
    private CoordinationWatchdog directCoordinationWatchdog; // 测试替换巡查服务时优先用这一份

    AgentRunPrepCoordination(SessionService sessions, WorkspaceToolFactory toolFactory) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
    }

    void setProjects(ProjectRepository projects) {
        this.projects = projects;
    }

    void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    GitWorktrees worktrees() {
        return worktrees;
    }

    void setWorkspaceOverview(WorkspaceOverviewService workspaceOverview) {
        this.workspaceOverview = workspaceOverview;
    }

    WorkspaceOverviewService workspaceOverview() {
        return workspaceOverview;
    }

    void setCoordination(SessionCoordinationService coordination) {
        this.coordination = coordination;
    }

    SessionCoordinationService coordination() {
        return coordination;
    }

    void setSwarmBoard(SwarmBoardService swarmBoard) {
        this.swarmBoard = swarmBoard;
    }

    SwarmBoardService swarmBoard() {
        return swarmBoard;
    }

    void setRunRegistry(RunRegistry runRegistry) {
        this.runRegistry = runRegistry;
    }

    /** 先留着查找服务的入口，等会话真正需要委派时再取实例。 */
    void setDelegation(ObjectProvider<SessionDelegationOrchestrator> orchestrator,
        ObjectProvider<CoordinationWatchdog> watchdog) {
        this.delegationOrchestratorProvider = orchestrator;
        this.coordinationWatchdogProvider = watchdog;
    }

    void setDelegationDirect(SessionDelegationOrchestrator orchestrator, CoordinationWatchdog watchdog) {
        this.directDelegationOrchestrator = orchestrator;
        this.directCoordinationWatchdog = watchdog;
    }

    CoordinateSessionTool.NegotiationGuard negotiationGuard() {
        return negotiationGuard;
    }

    void clearSwarmBoard(String sessionId) {
        if (swarmBoard != null && sessionId != null && !sessionId.isBlank()) {
            swarmBoard.clearSession(sessionId);
        }
    }

    void resetNegotiationForSession(String sessionId) {
        negotiationGuard.resetForSession(sessionId);
    }

    boolean isMasterDelegationEligible(String sessionId) {
        return sessions.find(sessionId).map(session -> !session.isSide()).orElse(false);
    }

    SessionDelegationOrchestrator resolveDelegationOrchestrator() {
        return directDelegationOrchestrator != null ? directDelegationOrchestrator
            : (delegationOrchestratorProvider == null ? null : delegationOrchestratorProvider.getIfAvailable());
    }

    CoordinationWatchdog resolveCoordinationWatchdog() {
        return directCoordinationWatchdog != null ? directCoordinationWatchdog
            : (coordinationWatchdogProvider == null ? null : coordinationWatchdogProvider.getIfAvailable());
    }

    /** 会话所属项目绑定的其他文件夹；worktree 会话只隔离在自身检出目录内，不连带暴露主目录与共享目录。 */
    List<Path> projectFolders(String sessionId, Path resolvedWorkspace, GitWorktrees activeWorktrees) {
        if (activeWorktrees != null && resolvedWorkspace != null
            && activeWorktrees.findByPath(resolvedWorkspace).isPresent()) {
            return List.of();
        }
        if (projects == null) {
            return List.of();
        }
        return sessions.find(sessionId).map(Session::projectId).flatMap(projects::find).map(Project::folders)
            .orElse(List.of()).stream().map(Path::of).toList();
    }

    /** 主目录始终放在第一位，后面的才是这个会话额外能用的目录。 */
    List<Path> sessionWorkspaces(String sessionId, GitWorktrees activeWorktrees) {
        String workspace = sessions.find(sessionId).map(Session::workspace).orElse(null);
        Path primary = toolFactory.resolve(workspace);
        if (primary == null) {
            return List.of();
        }
        // 有本次运行指定的工作树就按它查，避免把原项目的其他目录带进来。
        List<Path> extras =
            projectFolders(sessionId, primary, activeWorktrees != null ? activeWorktrees : this.worktrees);
        if (extras.isEmpty()) {
            return List.of(primary);
        }
        ArrayList<Path> all = new ArrayList<>(extras.size() + 1);
        all.add(primary);
        all.addAll(extras);
        return List.copyOf(all);
    }

    /** 让模型知道还有谁在改同一个项目、哪些文件暂时别碰。 */
    String peerCoordinationBrief(String sessionId) {
        if (coordination == null || sessionId == null || sessionId.isBlank()) {
            return "";
        }
        try {
            CoordinationSnapshot snap = coordination.snapshot(sessionId);
            Session self = sessions.find(sessionId).orElse(null);
            Path selfRoot = self == null ? null : toolFactory.resolve(self.workspace());
            // 排除自己占用的路径和已处理的请求，免得模型找自己协商。
            List<CoordinationSessionView> activePeers = snap.sessions().stream()
                .filter(peer -> !sessionId.equals(peer.sessionId()) && isPeerActive(peer)).toList();
            List<CoordinationClaim> peerClaims =
                snap.claims().stream().filter(claim -> !claim.ownedBy(sessionId)).toList();
            List<CoordinationRequest> incomingRequests = snap.requests().stream()
                .filter(req -> req.status().open() && sessionId.equals(req.toSessionId())).toList();
            // 其他工作树里没合进来的改动也要提醒，即便对应会话已不在线。
            List<WorkspaceOverviewService.WorktreeView> peerWorktrees = peerWorktreesFor(sessionId, selfRoot);
            if (activePeers.isEmpty() && peerClaims.isEmpty() && incomingRequests.isEmpty()
                && peerWorktrees.isEmpty()) {
                return "";
            }
            return formatPeerCoordinationBrief(selfRoot, activePeers, peerClaims, peerWorktrees, incomingRequests);
        } catch (RuntimeException e) {
            log.debug("生成并发会话协作态势跳过: {}", e.getMessage());
            return "";
        }
    }

    /** 写前动态守卫（严格非阻塞，绝不嵌套锁）：多并发写会话下原子认领，单会话下仅拦截他人显式认领的路径。 */
    PathValidator.WriteGuard collaborativeWriteGuard(String sessionId, Path resolvedRoot) {
        if (coordination == null || resolvedRoot == null || sessionId == null || sessionId.isBlank()) {
            return null;
        }
        return resolved -> {
            // 每次落笔前重新看一遍，运行中途也可能有别的会话开始改文件。
            boolean concurrent = runRegistry != null && runRegistry.hasConcurrentWriters(resolvedRoot);
            try {
                // 多人写时先占住文件。只有自己写时，也不能覆盖别人还没释放的路径。
                if (concurrent) {
                    coordination.claimOrRenew(sessionId, resolved.toString(), CoordinationClaimKind.FILE, null);
                } else {
                    coordination.requireUnclaimed(sessionId, resolved.toString());
                }
            } catch (CoordinationRefusedException e) {
                // 文件已经有人占用时，把对方的会话号带回去，方便直接协商。
                if (!CoordinationRefusedException.CLAIMED.equals(e.code())) return;
                String owner = sessionTitleOf(e.ownerSessionId());
                throw new WorkspaceViolationException("路径 " + relativeDisplay(resolvedRoot, resolved.toString())
                    + " 正被并发会话「" + owner + "」(" + e.ownerSessionId()
                    + ") 占用。请先处理其他无关文件，或调用 coordinate_session(action=\"notify\", target_session_id=\""
                    + e.ownerSessionId() + "\", message=\"...\") 与对方协商后再修改。");
            }
        };
    }

    /** 等用户审批的会话随时可能继续改文件，也算在忙。 */
    private static boolean isPeerActive(CoordinationSessionView peer) {
        return peer.online() || STATUS_RUNNING.equalsIgnoreCase(peer.status())
            || STATUS_WAITING_APPROVAL.equalsIgnoreCase(peer.status());
    }

    /** 这里只关心别的工作树里还没合进来的修改。 */
    private List<WorkspaceOverviewService.WorktreeView> peerWorktreesFor(String sessionId, Path selfRoot) {
        if (workspaceOverview == null || selfRoot == null) {
            return List.of();
        }
        try {
            return workspaceOverview.overview(selfRoot.toString()).worktrees().stream()
                .filter(wt -> !sessionId.equals(wt.sessionId()) && !wt.changedFiles().isEmpty()).toList();
        } catch (RuntimeException e) {
            log.debug("读取其他 Worktree 变更列表跳过: {}", e.getMessage());
            return List.of();
        }
    }

    /** 把需要避开的文件和需要回复的请求分开列给模型看。 */
    private String formatPeerCoordinationBrief(Path selfRoot, List<CoordinationSessionView> activePeers,
        List<CoordinationClaim> peerClaims, List<WorkspaceOverviewService.WorktreeView> peerWorktrees,
        List<CoordinationRequest> incomingRequests) {
        StringBuilder brief = new StringBuilder("[并发会话协作态势]\n");
        if (selfRoot != null && runRegistry != null && runRegistry.hasConcurrentWriters(selfRoot)) {
            brief.append("- 注意：当前目录正由多个会话协同编辑，系统已自动启用文件级原子认领；改文件前避免触碰他人负责范围，如需协调请调用 coordinate_session。\n");
        }
        if (!activePeers.isEmpty()) {
            brief.append("- 其他活跃会话：")
                .append(activePeers.stream().map(p -> "「" + p.title() + "」(" + p.sessionId() + ", " + p.status() + ")")
                    .collect(Collectors.joining("；")))
                .append('\n');
        }
        // 占用记录要能对应到人，工作树的改动则按分支分组。
        if (!peerClaims.isEmpty()) {
            brief.append("- 其他会话已占用的路径（禁止直接覆盖，需改请先 coordinate_session 协商）：")
                .append(peerClaims.stream()
                    .map(c -> relativeDisplay(selfRoot, c.path()) + " ← " + sessionTitleOf(c.sessionId()))
                    .collect(Collectors.joining("；")))
                .append('\n');
        }
        if (!peerWorktrees.isEmpty()) {
            brief
                .append("- 同仓库其他未合入 Worktree：").append(peerWorktrees.stream()
                    .map(wt -> wt.worktreeBranch() + "（" + wt.changedFiles() + "）").collect(Collectors.joining("；")))
                .append('\n');
        }
        // 回应时要用请求编号，不能只告诉模型是谁发的。
        if (incomingRequests.isEmpty()) return brief.toString().strip();
        brief.append("- 发给本会话的待处理协作请求（请尽快评估并用 coordinate_session respond 回应）：\n");
        for (CoordinationRequest req : incomingRequests) {
            brief.append("  - [").append(req.id()).append("] 来自「").append(sessionTitleOf(req.fromSessionId()))
                .append("」：").append(req.reason()).append('\n');
        }
        return brief.toString().strip();
    }

    private String sessionTitleOf(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "其他会话";
        }
        return sessions.find(sessionId).map(Session::title).filter(t -> !t.isBlank()).orElse(sessionId);
    }

    /** 项目内的路径尽量写短些，其他目录保留完整路径以免重名。 */
    private static String relativeDisplay(Path root, String absPath) {
        if (root == null || absPath == null) {
            return absPath == null ? "" : absPath;
        }
        try {
            Path p = Path.of(absPath).toAbsolutePath().normalize();
            if (p.startsWith(root)) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                return rel.isEmpty() ? "." : rel;
            }
        } catch (RuntimeException ignored) {
            // 路径格式非法或跨文件系统无法相对化时回退展示原始路径
        }
        return absPath;
    }
}
