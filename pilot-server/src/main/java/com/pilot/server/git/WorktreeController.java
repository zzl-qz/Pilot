package com.pilot.server.git;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.Session;
import com.pilot.core.session.SessionService;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.workspace.WorkspaceService;

import lombok.RequiredArgsConstructor;

/**
 * 平行检出：创建独立命名分支 worktree 并行开发，支持三方合并交回、保留分支推送/PR 与孤儿回收。
 */
@RestController
@RequestMapping("/api/worktrees")
@RequiredArgsConstructor
public class WorktreeController {
    private final GitWorktrees worktrees;
    private final SessionService sessions;
    private final WorkspaceService workspaces;

    @PostMapping
    public Opened create(@RequestBody CreateRequest request) {
        if (request == null || request.workspace() == null || request.workspace().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "workspace 不能为空");
        }
        Path workspace;
        try {
            workspace = workspaces.requireDirectory(request.workspace());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        GitWorktrees.Created created;
        try {
            boolean includeUncommitted = Boolean.TRUE.equals(request.includeUncommitted());
            created = worktrees.create(workspace, request.branch(), new GitWorktrees.CreateOptions(includeUncommitted));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        String title = request.title() == null || request.title().isBlank() ? "worktree " + created.branch()
            : request.title().strip();
        String projectId = request.projectId() == null || request.projectId().isBlank() ? null : request.projectId();
        Session session = sessions.createSession(title, created.path(), projectId, false);
        return new Opened(session.id(), session.title(), created.path(), created.base(), created.branch(),
            created.commit(), created.worktreeBranch(), created.carriedUncommitted());
    }

    @GetMapping
    public Info info(@RequestParam("path") String path) {
        Path target = Path.of(path);
        return worktrees.findByPath(target)
            .map(meta -> new Info(true, meta.id(), meta.path(), meta.base(), meta.branch(), meta.commit(),
                meta.worktreeBranch()))
            .orElseGet(() -> new Info(false, "", path, "", worktrees.currentBranch(target), "", ""));
    }

    /** 列出指定仓库（或全部）已登记的 worktree 及其关联会话、改动文件与孤儿状态。 */
    @GetMapping("/list")
    public List<Listed> list(@RequestParam(value = "workspace", required = false) String workspace) {
        List<Path> filter = workspace == null || workspace.isBlank() ? List.of() : List.of(Path.of(workspace));
        Map<String, Session> byPath = new LinkedHashMap<>();
        for (Session session : sessions.list()) {
            if (session.workspace() != null && !session.workspace().isBlank()) {
                byPath.putIfAbsent(normalize(session.workspace()), session);
            }
        }
        return worktrees.list(filter).stream().map(entry -> {
            Session owner = byPath.get(normalize(entry.path()));
            return new Listed(entry.id(), entry.path(), entry.base(), entry.baseBranch(), entry.worktreeBranch(),
                entry.commit(), entry.exists(), entry.changedFiles(), owner == null ? "" : owner.id(),
                owner == null ? "" : owner.title(), owner == null);
        }).toList();
    }

    @PostMapping("/handoff")
    public Handed handoff(@RequestParam("sessionId") String sessionId,
        @RequestParam(value = "threeWay", defaultValue = "true") boolean threeWay,
        @RequestParam(value = "allowConflicts", defaultValue = "false") boolean allowConflicts,
        @RequestParam(value = "cleanup", defaultValue = "false") boolean cleanup,
        @RequestParam(value = "deleteBranch", defaultValue = "false") boolean deleteBranch) {
        Session session = sessions.find(sessionId).orElseThrow(SessionLookup::missing);
        GitWorktrees.Handoff handed;
        try {
            handed = worktrees.handoff(Path.of(session.workspace()),
                new GitWorktrees.HandoffOptions(null, null, threeWay, allowConflicts, cleanup, deleteBranch));
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        sessions.moveToWorkspace(sessionId, handed.base());
        return new Handed(sessionId, handed.base(), handed.files(), handed.note(), handed.threeWay(),
            handed.conflictedFiles(), handed.worktreeBranch(), handed.cleaned());
    }

    @DeleteMapping
    public void remove(@RequestParam("path") String path,
        @RequestParam(value = "deleteBranch", defaultValue = "false") boolean deleteBranch) {
        try {
            worktrees.remove(Path.of(path), deleteBranch);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** 清理已无任何会话引用的孤儿 worktree（可选顺带删除临时分支）。 */
    @PostMapping("/prune")
    public GitWorktrees.PruneResult prune(
        @RequestParam(value = "deleteBranch", defaultValue = "true") boolean deleteBranch) {
        Set<String> active = new LinkedHashSet<>();
        for (Session session : sessions.list()) {
            if (session.workspace() != null && !session.workspace().isBlank()) {
                active.add(session.workspace());
            }
        }
        return worktrees.pruneOrphans(active, deleteBranch);
    }

    private static String normalize(String raw) {
        try {
            return Path.of(raw).toRealPath().toString();
        } catch (Exception e) {
            return Path.of(raw).toAbsolutePath().normalize().toString();
        }
    }

    public record CreateRequest(String workspace, String branch, String title, String projectId,
        Boolean includeUncommitted) {
        public CreateRequest(String workspace, String branch, String title, String projectId) {
            this(workspace, branch, title, projectId, false);
        }
    }

    public record Opened(String sessionId, String title, String path, String base, String branch, String commit,
        String worktreeBranch, boolean carriedUncommitted) {
    }

    public record Info(boolean worktree, String id, String path, String base, String branch, String commit,
        String worktreeBranch) {
    }

    public record Listed(String id, String path, String base, String baseBranch, String worktreeBranch, String commit,
        boolean exists, List<String> changedFiles, String sessionId, String sessionTitle, boolean orphan) {
    }

    public record Handed(String sessionId, String workspace, int files, String note, boolean threeWay,
        List<String> conflictedFiles, String worktreeBranch, boolean cleaned) {
    }
}
