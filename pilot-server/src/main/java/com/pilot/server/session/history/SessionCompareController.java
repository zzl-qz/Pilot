package com.pilot.server.session.history;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.session.lookup.SessionLookup;

import lombok.extern.slf4j.Slf4j;

/**
 * 会话分叉血缘与双会话并排对照接口：查询父子分叉关系并计算跨目录或双 Worktree 的文件级代码差异。
 */
@Slf4j
@RestController
@RequestMapping("/api/sessions")
public class SessionCompareController {

    private final SessionService sessions; // 会话元数据查询服务
    private final AgentProperties properties; // 默认工作区配置
    private GitWorktrees worktrees; // 可选 Git Worktree 分支查询服务

    public SessionCompareController(SessionService sessions, AgentProperties properties) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
    }

    @Autowired(required = false)
    void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    /** 查询会话的分叉来源与直接子分叉列表。 */
    @GetMapping("/{id}/lineage")
    public LineageResponse lineage(@PathVariable String id) {
        Session target = SessionLookup.require(sessions, id);
        String originId = target.forkedFromSessionId();
        String originTitle = originId == null ? target.forkedFromTitle()
            : sessions.find(originId).map(Session::title).orElse(target.forkedFromTitle());
        List<ChildSummary> children = sessions.list().stream()
            .filter(candidate -> !candidate.isSide() && id.equals(candidate.forkedFromSessionId()))
            .sorted(Comparator.comparing(Session::createdAt).thenComparing(Session::id))
            .map(child -> new ChildSummary(child.id(), child.title(), child.forkedAtSequence(),
                resolveBranch(resolveWorkspace(child), false), child.createdAt()))
            .toList();
        return new LineageResponse(target.id(), target.title(), originId, originTitle, target.forkedAtSequence(),
            children);
    }

    /** 对照两个会话的分叉血缘与跨目录 / 双 Worktree 文件级代码差异。 */
    @GetMapping("/{leftId}/compare/{rightId}")
    public CompareResponse compare(@PathVariable String leftId, @PathVariable String rightId) {
        Session left = SessionLookup.require(sessions, leftId);
        Session right = SessionLookup.require(sessions, rightId);
        Path leftDir = resolveWorkspace(left);
        Path rightDir = resolveWorkspace(right);
        SessionSummary leftView = summarize(left, leftDir);
        SessionSummary rightView = summarize(right, rightDir);
        // 分支对话可能仍然共用同一个目录，不能把分叉关系当成两份独立代码。
        boolean sameWorkspace = left.id().equals(right.id()) || Objects.equals(leftDir, rightDir);
        boolean sharedForkOrigin = hasSharedForkOrigin(left, right);
        if (sameWorkspace) {
            return new CompareResponse(leftView, rightView, true, sharedForkOrigin, false,
                "两个会话共用同一工作区目录，无需跨目录代码对比（若需独立代码差异，请从检查点分叉时启用 Worktree 隔离）。", List.of());
        }
        if (leftDir == null || !Files.isDirectory(leftDir) || rightDir == null || !Files.isDirectory(rightDir)) {
            return new CompareResponse(leftView, rightView, false, sharedForkOrigin, false,
                "其中一个会话的工作区目录不存在或已清理，无法计算代码差异。", List.of());
        }
        // 只有两个目录都还在时才比较文件，否则不能把空结果解释成内容相同。
        List<FileDiff> files = new ArrayList<>();
        boolean truncated = WorkspaceDirectoryDiff.compute(leftDir, rightDir, files);
        String note;
        if (files.isEmpty()) {
            note = truncated ? "目录未扫描完，未检查的文件仍可能有差异。" : "两个工作区文件内容完全一致，暂无差异。";
        } else {
            note = "已发现 " + files.size() + " 个差异文件" + (truncated ? "，部分文件或差异内容未显示。" : "。");
        }
        return new CompareResponse(leftView, rightView, false, sharedForkOrigin, true, note, List.copyOf(files));
    }

    private SessionSummary summarize(Session session, Path dir) {
        return new SessionSummary(session.id(), session.title(), dir != null ? dir.toString() : session.workspace(),
            resolveBranch(dir, true), session.forkedFromSessionId(), session.forkedAtSequence(),
            session.forkedFromTitle(), session.status(), session.updatedAt());
    }

    /** 只认直接的父子分支或来自同一会话的两个分支，工作区相同不足以说明有共同历史。 */
    private static boolean hasSharedForkOrigin(Session left, Session right) {
        if (left.id().equals(right.id())) {
            return false;
        }
        return left.id().equals(right.forkedFromSessionId()) || right.id().equals(left.forkedFromSessionId())
            || (left.forkedFromSessionId() != null && left.forkedFromSessionId().equals(right.forkedFromSessionId()));
    }

    /** 按真实路径判断两个会话是否指向同一目录，目录已清理时保留原地址。 */
    private Path resolveWorkspace(Session session) {
        String raw =
            session.workspace() == null || session.workspace().isBlank() ? properties.workspace() : session.workspace();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Path path = Path.of(raw).toAbsolutePath().normalize();
        try {
            return Files.exists(path) ? path.toRealPath() : path;
        } catch (IOException e) {
            log.debug("无法解析工作区真实路径 {}: {}", path, e.getMessage());
            return path;
        }
    }

    /** 优先显示创建工作树时登记的分支，查不到也不能影响会话比较。 */
    private String resolveBranch(Path dir, boolean fallbackCurrent) {
        if (worktrees == null || dir == null) {
            return "";
        }
        try {
            Optional<GitWorktrees.Meta> meta = worktrees.findByPath(dir);
            if (meta.isPresent() && meta.get().worktreeBranch() != null && !meta.get().worktreeBranch().isBlank()) {
                return meta.get().worktreeBranch();
            }
            // 只有调用方允许时才读当前分支，历史记录不能随意套用现在的分支名。
            return fallbackCurrent && Files.isDirectory(dir) ? worktrees.currentBranch(dir) : "";
        } catch (RuntimeException e) {
            log.debug("读取目录 {} 的 worktree 分支失败: {}", dir, e.getMessage());
            return "";
        }
    }

    public record ChildSummary(String id, String title, long forkedAtSequence, String worktreeBranch,
        Instant createdAt) {
    }

    public record LineageResponse(String sessionId, String title, String forkedFromSessionId, String forkedFromTitle,
        long forkedAtSequence, List<ChildSummary> children) {
    }

    public record SessionSummary(String id, String title, String workspace, String worktreeBranch,
        String forkedFromSessionId, long forkedAtSequence, String forkedFromTitle, SessionStatus status,
        Instant updatedAt) {
    }

    public record FileDiff(String path, String status, int additions, int deletions, String patch) {
    }

    public record CompareResponse(SessionSummary left, SessionSummary right, boolean sameWorkspace,
        boolean sharedForkOrigin, boolean diffAvailable, String diffNote, List<FileDiff> files) {
    }
}
