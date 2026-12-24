package com.pilot.server.workspace;

import java.nio.file.Path;
import java.util.List;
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
 * 会话改动审阅接口：读取工作区 Git 状态与 diff，并支持按文件/Hunk 撤销、暂存、提交、分支切换与 Stash。
 */
@RestController
@RequestMapping("/api/sessions/{id}")
public class ChangeController {

    private final SessionService sessions; // 会话查询服务
    private final ChangeService changes; // 变更审阅与 Git 操作服务
    private final AgentProperties properties; // 默认工作区配置
    private WorkspaceLockPort runs; // 可选工作区写锁端口

    public ChangeController(SessionService sessions, ChangeService changes, AgentProperties properties) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.changes = Checks.isNotNull(changes, "changes 不能为空");
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
    }

    @Autowired(required = false)
    void setRuns(WorkspaceLockPort runs) {
        this.runs = runs;
    }

    @GetMapping("/diff")
    public ChangeService.ChangeReport diff(@PathVariable String id) {
        return changes.inspect(workspace(id));
    }

    /** 单个文件的补丁：整份 diff 被截断时，界面按需读取。 */
    @GetMapping("/diff/file")
    public ChangeService.FilePatch fileDiff(@PathVariable String id, @RequestParam String path) {
        Checks.isNotBlank(path, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "path 不能为空"));
        try {
            return changes.fileDiff(workspace(id), path);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** 撤销改动：已跟踪文件回退到 HEAD，未跟踪文件直接删除；all=true 时撤销全部。 */
    @PostMapping("/diff/restore")
    public ChangeService.RestoreReport restore(@PathVariable String id,
        @RequestBody(required = false) RestoreRequest request) {
        Path root = workspace(id);
        return withWorkspaceLock(root, () -> changes.restore(root, request == null ? List.of() : request.paths(),
            request != null && Boolean.TRUE.equals(request.all())));
    }

    /** 读取当前工作区近期提交历史与当前分支名。 */
    @GetMapping("/git/log")
    public ChangeService.CommitLogReport gitLog(@PathVariable String id, @RequestParam(defaultValue = "15") int limit) {
        return changes.log(workspace(id), limit);
    }

    /** 基于选中改动生成本地中文提交说明草稿（无需模型 Key）。 */
    @PostMapping("/git/commit-message")
    public ChangeService.DraftMessageResult draftCommitMessage(@PathVariable String id,
        @RequestBody(required = false) CommitMessageRequest request) {
        return changes.draftCommitMessage(workspace(id), request == null ? List.of() : request.paths(),
            request == null || Boolean.TRUE.equals(request.all()));
    }

    /** 暂存并提交选中文件或全部改动。 */
    @PostMapping("/git/commit")
    public ChangeService.CommitResult commit(@PathVariable String id,
        @RequestBody(required = false) CommitRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        Path root = workspace(id);
        return withWorkspaceLock(root,
            () -> changes.commit(root, request.paths(), Boolean.TRUE.equals(request.all()), request.message()));
    }

    /** 只丢弃还没暂存的改动，已选好准备提交的内容要留着。 */
    @PostMapping("/diff/discard-unstaged")
    public ChangeService.GitOperationResult discardUnstaged(@PathVariable String id,
        @RequestBody(required = false) PathRequest request) {
        Path root = workspace(id);
        return withWorkspaceLock(root, () -> changes.discardUnstaged(root, request == null ? null : request.path()));
    }

    /** 只把用户选中的这段改动放进暂存区。 */
    @PostMapping("/diff/stage-hunk")
    public ChangeService.GitOperationResult stageHunk(@PathVariable String id,
        @RequestBody(required = false) HunkRequest request) {
        Path root = workspace(id);
        return withWorkspaceLock(root, () -> changes.stageHunk(root, request == null ? null : request.path(),
            request == null ? null : request.hunkPatch()));
    }

    /** 从暂存区撤回这一段，工作区里的编辑仍保留。 */
    @PostMapping("/diff/unstage-hunk")
    public ChangeService.GitOperationResult unstageHunk(@PathVariable String id,
        @RequestBody(required = false) HunkRequest request) {
        Path root = workspace(id);
        return withWorkspaceLock(root, () -> changes.unstageHunk(root, request == null ? null : request.path(),
            request == null ? null : request.hunkPatch()));
    }

    /** 这是丢弃实际改动，和只撤销暂存是两个操作。 */
    @PostMapping("/diff/discard-hunk")
    public ChangeService.GitOperationResult discardHunk(@PathVariable String id,
        @RequestBody(required = false) HunkRequest request) {
        Path root = workspace(id);
        return withWorkspaceLock(root, () -> changes.discardHunk(root, request == null ? null : request.path(),
            request == null ? null : request.hunkPatch()));
    }

    @GetMapping("/git/branches")
    public ChangeService.GitBranchReport branches(@PathVariable String id) {
        return changes.branches(workspace(id));
    }

    @PostMapping("/git/switch")
    public ChangeService.GitOperationResult switchBranch(@PathVariable String id,
        @RequestBody(required = false) BranchRequest request) {
        Path root = workspace(id);
        return withWorkspaceLock(root, () -> changes.switchBranch(root, request == null ? null : request.branch()));
    }

    @GetMapping("/git/stash")
    public ChangeService.GitStashReport stashes(@PathVariable String id) {
        return changes.stashes(workspace(id));
    }

    @PostMapping("/git/stash/push")
    public ChangeService.GitOperationResult stashPush(@PathVariable String id,
        @RequestBody(required = false) StashPushRequest request) {
        Path root = workspace(id);
        return withWorkspaceLock(root, () -> changes.stashPush(root, request == null ? null : request.message()));
    }

    @PostMapping("/git/stash/pop")
    public ChangeService.GitOperationResult stashPop(@PathVariable String id,
        @RequestBody(required = false) StashPopRequest request) {
        Path root = workspace(id);
        return withWorkspaceLock(root, () -> changes.stashPop(root, request == null ? null : request.reference()));
    }

    /** 会改文件或暂存区的操作与正在运行的任务共用工作区锁。 */
    private <T> T withWorkspaceLock(Path root, Supplier<T> action) {
        if (runs == null) {
            return action.get();
        }
        String op = "git_" + UUID.randomUUID();
        Checks.isTrue(runs.lockWorkspace(op, root),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "工作区有任务正在运行，请等待结束后再执行 Git 操作"
                + runs.workspaceOccupant(root).map(owner -> "（当前占用：" + owner + "）").orElse("")));
        try {
            return action.get();
        } finally {
            runs.abandon(op);
        }
    }

    /** 以会话对应的仓库为准，没单独选择目录才用默认配置。 */
    private Path workspace(String id) {
        Session session = SessionLookup.require(sessions, id);
        String workspace =
            session.workspace() == null || session.workspace().isBlank() ? properties.workspace() : session.workspace();
        return Path.of(workspace);
    }

    /** 撤销改动请求（all 用包装类型，缺省字段反序列化为 null）。 */
    public record RestoreRequest(List<String> paths, Boolean all) {
    }

    public record CommitMessageRequest(List<String> paths, Boolean all) {
    }

    public record CommitRequest(List<String> paths, Boolean all, String message) {
    }

    public record PathRequest(String path) {
    }

    public record HunkRequest(String path, String hunkPatch) {
    }

    public record BranchRequest(String branch) {
    }

    public record StashPushRequest(String message) {
    }

    public record StashPopRequest(String reference) {
    }
}
