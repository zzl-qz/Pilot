package com.pilot.server.multi;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.coordination.CoordinationScopeResolver;
import com.pilot.core.coordination.ProjectCoordinationScope;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.RealPaths;
import com.pilot.kit.util.Checks;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunRegistry;

/**
 * 工作区聚合查询服务：只读返回同一协调范围内的全部会话、活跃命令、目录锁与独立 Git worktree 状态。
 */
@Service
public class WorkspaceOverviewService {

    private final SessionRepository sessions; // 会话仓储
    private final RunRegistry runs; // 运行与目录锁注册表
    private final CommandTaskManager commands; // 后台命令任务管理器
    private final CoordinationScopeResolver scopes; // 项目与多目录协调范围解析器
    private GitWorktrees worktrees; // 可选 Git worktree 列表查询服务

    public WorkspaceOverviewService(SessionRepository sessions, RunRegistry runs, CommandTaskManager commands,
        ProjectRepository projects) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runs = Checks.isNotNull(runs, "runs 不能为空");
        this.commands = Checks.isNotNull(commands, "commands 不能为空");
        this.scopes = new CoordinationScopeResolver(projects);
    }

    @Autowired(required = false)
    public void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    /**
     * 汇总指定工作区协调范围内的全部会话、活跃锁与 worktree 视图。
     *
     * @throws IllegalArgumentException 工作区不存在或不是目录
     */
    public Overview overview(String workspace) {
        String rawWorkspace = Checks.isNotNull(workspace, "工作区路径不能为空");
        Path root = new PathValidator(Path.of(rawWorkspace)).root();
        String key = root.toString();

        // 先确定哪些目录属于同一项目，再按会话编号和实际路径分别建表。
        List<Session> all = sessions.list().stream().sorted(Comparator.comparing(Session::id)).toList();
        ProjectCoordinationScope scope = scopes.scopeForWorkspace(key, all);
        Map<String, Session> sessionById = new LinkedHashMap<>();
        Map<String, Session> sessionByPath = new LinkedHashMap<>();
        // 多个会话可能打开同一目录，按编号排序后固定取第一个作为该目录的显示归属。
        for (Session session : all) {
            sessionById.put(session.id(), session);
            if (session.workspace() != null && !session.workspace().isBlank()) {
                sessionByPath.putIfAbsent(RealPaths.realOrAbsolute(session.workspace()), session);
            }
        }

        // 扫描协调范围内的独立 Git worktree，并将其目录一并纳入目录锁重叠检查范围
        List<GitWorktrees.Entry> listedWorktrees = worktrees == null ? List.of() : worktrees.list(scope.directories());
        Map<String, GitWorktrees.Entry> worktreeByPath = new LinkedHashMap<>();
        List<Path> lockScopeDirs = new ArrayList<>(scope.directories());
        for (GitWorktrees.Entry entry : listedWorktrees) {
            worktreeByPath.put(RealPaths.realOrAbsolute(entry.path()), entry);
            lockScopeDirs.add(Path.of(entry.path()));
        }

        // 先把运行中的命令按会话分好，再给每个会话补上运行状态和所在分支。
        Map<String, List<CommandView>> running = runningCommands(scope);
        List<SessionView> views = new ArrayList<>();
        for (Session session : all) {
            String normalizedWorkspace = session.workspace() == null || session.workspace().isBlank() ? ""
                : RealPaths.realOrAbsolute(session.workspace());
            GitWorktrees.Entry worktreeEntry = worktreeByPath.get(normalizedWorkspace);
            // 独立工作树可能在项目目录外，能按路径对上也应出现在这里。
            if (scopes.resolve(session).sharesCoordinationWith(scope) || worktreeEntry != null) {
                views.add(view(session, running.getOrDefault(session.id(), List.of()), worktreeEntry));
            }
        }

        List<WorkspaceLockView> activeLocks = activeLocks(lockScopeDirs, sessionById);
        // 会话删掉后工作树可能还留着，找不到所属会话也要显示，方便检查遗留改动。
        List<WorktreeView> worktreeViews = listedWorktrees.stream().map(entry -> {
            Session owner = sessionByPath.get(RealPaths.realOrAbsolute(entry.path()));
            return new WorktreeView(entry.id(), entry.path(), entry.base(), entry.baseBranch(), entry.worktreeBranch(),
                entry.commit(), entry.exists(), entry.changedFiles(), owner == null ? "" : owner.id(),
                owner == null ? "" : owner.title(), owner == null);
        }).toList();
        return new Overview(key, views, Instant.now(), scope.directories().stream().map(Path::toString).toList(),
            scope.projectId(), activeLocks, worktreeViews);
    }

    /** 上下级目录的锁也可能挡住当前工作区，只要路径有重叠就列出来。 */
    private List<WorkspaceLockView> activeLocks(List<Path> scopeDirs, Map<String, Session> sessionById) {
        List<WorkspaceLockView> result = new ArrayList<>();
        for (RunRegistry.RunLock lock : runs.activeLocks()) {
            List<Path> lockPaths = lock.workspaces().stream().map(Path::of).toList();
            if (!RunRegistry.pathsOverlap(scopeDirs, lockPaths)) {
                continue;
            }
            Session owner = sessionById.get(lock.sessionId());
            String title = owner == null ? lock.sessionId() : owner.title();
            result.add(new WorkspaceLockView(lock.runId(), lock.sessionId(), title, lock.readOnly() ? "plan" : "write",
                lock.workspaces()));
        }
        return List.copyOf(result);
    }

    /** 空闲时不显示运行模式，任务还在但查不到锁时按可写任务显示。 */
    private SessionView view(Session session, List<CommandView> runningCommands, GitWorktrees.Entry worktreeEntry) {
        boolean running = runs.activeRun(session.id()).isPresent();
        String runMode = !running ? ""
            : runs.lockOfSession(session.id()).map(lock -> lock.readOnly() ? "plan" : "write").orElse("write");
        return new SessionView(session.id(), session.title(), running, runningCommands, runMode,
            session.workspace() == null ? "" : session.workspace(), worktreeEntry != null,
            worktreeEntry == null ? "" : worktreeEntry.worktreeBranch());
    }

    /** 同一条命令可能在多个项目目录里查到，遍历时共用一份已见编号。 */
    private Map<String, List<CommandView>> runningCommands(ProjectCoordinationScope scope) {
        Map<String, List<CommandView>> bySession = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Path directory : scope.directories()) {
            collectDirectoryCommands(directory, seen, bySession);
        }
        return bySession;
    }

    /** 先按任务编号去重，再按会话归类，命令文本相同的两次执行仍各算一次。 */
    private void collectDirectoryCommands(Path directory, Set<String> seen,
        Map<String, List<CommandView>> bySession) {
        for (CommandTaskManager.Task task : commands.runningInWorkspace(directory)) {
            if (!seen.add(task.taskId())) continue;
            bySession.computeIfAbsent(task.sessionId(), ignored -> new ArrayList<>())
                .add(new CommandView(task.taskId(), task.command()));
        }
    }

    /**
     * 某个工作区的当前全貌。
     *
     * @param coordinationDirectories 本次聚合用的规范化目录；窗口内所有会话都在这个范围里
     * @param projectId               范围所属项目；没有项目时为 {@code null}
     */
    public record Overview(String workspace, List<SessionView> sessions, Instant generatedAt,
        List<String> coordinationDirectories, String projectId, List<WorkspaceLockView> activeLocks,
        List<WorktreeView> worktrees) {
    }

    public record SessionView(String sessionId, String title, boolean running, List<CommandView> runningCommands,
        String runMode, String workspace, boolean worktree, String worktreeBranch) {
    }

    /** 真实的运行期目录锁（写锁互斥 / plan 只读共享）。 */
    public record WorkspaceLockView(String runId, String sessionId, String sessionTitle, String mode,
        List<String> workspaces) {
    }

    /** 属于当前项目范围的独立 Git worktree 及其分支、改动文件与归属会话。 */
    public record WorktreeView(String id, String path, String base, String baseBranch, String worktreeBranch,
        String commit, boolean exists, List<String> changedFiles, String sessionId, String sessionTitle,
        boolean orphan) {
    }

    public record CommandView(String taskId, String command) {
    }
}
