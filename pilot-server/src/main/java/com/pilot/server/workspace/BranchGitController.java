package com.pilot.server.workspace;

import java.nio.file.Path;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 当前分支整体 Diff 与受显式确认的 Git 进阶写操作接口（Amend / Push 预检与推送 / Create PR）。
 */
@RestController
@RequestMapping("/api/sessions/{id}/changes")
public class BranchGitController {

    private final SessionService sessions; // 会话查询服务
    private final BranchGitOperationsService branchGit; // 分支差异与进阶 Git 操作服务
    private final AgentProperties properties; // 默认工作区配置
    private WorkspaceLockPort runs; // 可选工作区写锁端口

    public BranchGitController(SessionService sessions, BranchGitOperationsService branchGit,
        AgentProperties properties) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.branchGit = Checks.isNotNull(branchGit, "branchGit 不能为空");
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
    }

    @Autowired(required = false)
    void setRuns(WorkspaceLockPort runs) {
        this.runs = runs;
    }

    @GetMapping("/branch")
    public BranchGitOperationsService.BranchDiffReport branchDiff(@PathVariable String id,
        @RequestParam(required = false) String base) {
        try {
            return branchGit.inspectBranch(workspace(id), base);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @GetMapping("/push-preview")
    public BranchGitOperationsService.PushPreview pushPreview(@PathVariable String id) {
        return branchGit.pushPreview(workspace(id));
    }

    @PostMapping("/amend")
    public BranchGitOperationsService.AmendResult amend(@PathVariable String id,
        @RequestBody(required = false) AmendRequest request) {
        Checks.isTrue(request != null && Boolean.TRUE.equals(request.confirmed()),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "修改上次提交必须显式确认（confirmed=true）"));
        Path root = workspace(id);
        return withWorkspaceLock(root, () -> {
            try {
                return branchGit.amend(root, request.message(), true, Boolean.TRUE.equals(request.allowPushed()));
            } catch (BranchGitOperationsService.AlreadyPushedException e) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
            } catch (IllegalArgumentException | BranchGitOperationsService.GitCommandFailedException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
        });
    }

    @PostMapping("/push")
    public BranchGitOperationsService.PushResult push(@PathVariable String id,
        @RequestBody(required = false) PushRequest request) {
        Checks.isTrue(request != null && Boolean.TRUE.equals(request.confirmed()),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "推送到远端必须显式确认（confirmed=true）"));
        boolean force = Boolean.TRUE.equals(request.force());
        if (force) {
            Checks.isTrue(Boolean.TRUE.equals(request.forceConfirmed()),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "强制推送（--force-with-lease）必须二次确认（forceConfirmed=true）"));
        }
        Path root = workspace(id);
        return withWorkspaceLock(root, () -> {
            try {
                return branchGit.push(root, request.remote(), request.branch(), force, true,
                    Boolean.TRUE.equals(request.forceConfirmed()));
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
        });
    }

    @PostMapping("/pr")
    public BranchGitOperationsService.CreatePrResult createPr(@PathVariable String id,
        @RequestBody(required = false) CreatePrRequest request) {
        Checks.isTrue(request != null && Boolean.TRUE.equals(request.confirmed()),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "创建 PR 必须显式确认（confirmed=true）"));
        Path root = workspace(id);
        try {
            return branchGit.createPr(root, request.title(), request.body(), request.base(),
                Boolean.TRUE.equals(request.draft()), true);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    private <T> T withWorkspaceLock(Path root, Supplier<T> action) {
        if (runs == null) {
            return action.get();
        }
        String op = "branch_git_" + UUID.randomUUID();
        Checks.isTrue(runs.lockWorkspace(op, root),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "工作区有任务正在运行，请等待结束后再执行 Git 操作"
                + runs.workspaceOccupant(root).map(owner -> "（当前占用：" + owner + "）").orElse("")));
        try {
            return action.get();
        } finally {
            runs.abandon(op);
        }
    }

    private Path workspace(String id) {
        Session session = SessionLookup.require(sessions, id);
        String workspace =
            session.workspace() == null || session.workspace().isBlank() ? properties.workspace() : session.workspace();
        return Path.of(workspace);
    }

    public record AmendRequest(String message, Boolean confirmed, Boolean allowPushed) {
    }

    public record PushRequest(String remote, String branch, Boolean force, Boolean confirmed, Boolean forceConfirmed) {
    }

    public record CreatePrRequest(String title, String body, String base, Boolean draft, Boolean confirmed) {
    }
}
