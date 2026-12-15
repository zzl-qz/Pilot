package com.pilot.server.session.history;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.util.Texts;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.session.lookup.SessionLookup;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** 会话分叉血缘与双会话并排对照（含跨目录 / 双 Worktree 文件级代码差异）。 */
@Slf4j
@RestController
@RequestMapping("/api/sessions")
@RequiredArgsConstructor
public class SessionCompareController {
    private static final Set<String> IGNORED_DIRS = Set.of(".git", "node_modules", "target", "dist", "build", ".gradle",
        ".idea", ".vscode", ".next", "__pycache__", ".venv");
    private static final int MAX_SCANNED_FILES = 4_000;
    private static final int MAX_DIFF_FILES = 100;
    private static final int MAX_FILE_BYTES = 512 * 1024;
    private static final int MAX_FILE_PATCH_CHARS = 32_000;
    private static final int MAX_TOTAL_PATCH_CHARS = 160_000;
    private static final int MAX_GIT_DIFF_CALLS = 16;
    private static final String PATCH_TRUNCATED_SUFFIX = "\n… 差异过长已截断 …";

    private final SessionService sessions;
    private final AgentProperties properties;
    private GitWorktrees worktrees;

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
        List<FileDiff> files = new ArrayList<>();
        boolean truncated = computeDirectoryDiff(leftDir, rightDir, files);
        String note = files.isEmpty() ? "两个工作区文件内容完全一致，暂无差异。"
            : "共发现 " + files.size() + " 个差异文件" + (truncated ? "（部分过长或超出上限的内容已截断）。" : "。");
        return new CompareResponse(leftView, rightView, false, sharedForkOrigin, true, note, List.copyOf(files));
    }

    private SessionSummary summarize(Session session, Path dir) {
        return new SessionSummary(session.id(), session.title(), dir != null ? dir.toString() : session.workspace(),
            resolveBranch(dir, true), session.forkedFromSessionId(), session.forkedAtSequence(),
            session.forkedFromTitle(), session.status(), session.updatedAt());
    }

    private static boolean hasSharedForkOrigin(Session left, Session right) {
        if (left.id().equals(right.id())) {
            return false;
        }
        return left.id().equals(right.forkedFromSessionId()) || right.id().equals(left.forkedFromSessionId())
            || (left.forkedFromSessionId() != null && left.forkedFromSessionId().equals(right.forkedFromSessionId()));
    }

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

    private String resolveBranch(Path dir, boolean fallbackCurrent) {
        if (worktrees == null || dir == null) {
            return "";
        }
        try {
            var meta = worktrees.findByPath(dir);
            if (meta.isPresent() && meta.get().worktreeBranch() != null && !meta.get().worktreeBranch().isBlank()) {
                return meta.get().worktreeBranch();
            }
            return fallbackCurrent && Files.isDirectory(dir) ? worktrees.currentBranch(dir) : "";
        } catch (RuntimeException e) {
            log.debug("读取目录 {} 的 worktree 分支失败: {}", dir, e.getMessage());
            return "";
        }
    }

    private static boolean computeDirectoryDiff(Path leftDir, Path rightDir, List<FileDiff> out) {
        Map<String, Path> leftFiles = new TreeMap<>();
        Map<String, Path> rightFiles = new TreeMap<>();
        boolean truncated = scanFiles(leftDir, leftFiles) || scanFiles(rightDir, rightFiles);
        TreeSet<String> allPaths = new TreeSet<>(leftFiles.keySet());
        allPaths.addAll(rightFiles.keySet());

        int remainingChars = MAX_TOTAL_PATCH_CHARS;
        int[] gitBudget = new int[] {MAX_GIT_DIFF_CALLS};
        for (String relPath : allPaths) {
            Path leftFile = leftFiles.get(relPath);
            Path rightFile = rightFiles.get(relPath);
            if (leftFile != null && rightFile != null && sameFileContent(leftFile, rightFile)) {
                continue;
            }
            if (out.size() >= MAX_DIFF_FILES) {
                return true;
            }
            FileDiff raw = buildFileDiff(relPath, leftFile, rightFile, gitBudget);
            int limit = Math.min(MAX_FILE_PATCH_CHARS, remainingChars);
            String bounded = trimPatch(raw.patch(), limit);
            if (raw.patch().length() > limit) {
                truncated = true;
            }
            remainingChars = Math.max(0, remainingChars - bounded.length());
            out.add(new FileDiff(raw.path(), raw.status(), raw.additions(), raw.deletions(), bounded));
        }
        return truncated;
    }

    private static FileDiff buildFileDiff(String relPath, Path leftFile, Path rightFile, int[] gitBudget) {
        String status = "M";
        String patch;
        if (leftFile == null) {
            status = "A";
            String text = readTextIfSmall(rightFile);
            patch = text == null ? "" : UnifiedDiff.create(relPath, null, text);
        } else if (rightFile == null) {
            status = "D";
            String text = readTextIfSmall(leftFile);
            patch = text == null ? "" : UnifiedDiff.deleteFile(relPath, text);
        } else {
            String leftText = readTextIfSmall(leftFile);
            String rightText = readTextIfSmall(rightFile);
            if (leftText == null || rightText == null) {
                return new FileDiff(relPath, "M", 0, 0, "");
            }
            if (PilotNativeLibrary.isAvailable()) {
                patch = UnifiedDiff.create(relPath, leftText, rightText);
            } else {
                patch = gitBudget[0] > 0 ? runGitNoIndexDiff(leftFile, rightFile, relPath) : null;
                gitBudget[0] = patch != null ? Math.max(0, gitBudget[0] - 1) : 0;
                if (patch == null) {
                    patch = UnifiedDiff.create(relPath, leftText, rightText);
                }
            }
        }
        int[] counts = UnifiedDiff.countChanges(patch);
        return new FileDiff(relPath, status, counts[0], counts[1], patch);
    }

    /** 跨平台执行 git diff --no-index；退出码 1 表示文件存在差异（正常），其他异常回退内置 diff。 */
    private static String runGitNoIndexDiff(Path leftFile, Path rightFile, String relPath) {
        ProcessBuilder builder = new ProcessBuilder(List.of("git", "-c", "core.quotePath=false", "diff", "--no-index",
            "--no-color", "--no-ext-diff", "--unified=3", "--", leftFile.toString(), rightFile.toString()));
        try {
            var output = ProcessSupport.captureUtf8(builder, Duration.ofSeconds(10L), 256 * 1024);
            return output.exitCode() == 0 || output.exitCode() == 1 ? normalizeGitDiffHeaders(output.output(), relPath)
                : null;
        } catch (IOException | TimeoutException e) {
            log.debug("git diff --no-index 不可用或超时，回退内置 diff: {}", e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.debug("git diff --no-index 被中断，回退内置 diff");
            return null;
        }
    }

    private static String normalizeGitDiffHeaders(String raw, String relPath) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        boolean inHunk = false;
        for (String line : raw.replace("\r\n", "\n").split("\n", -1)) {
            if (!inHunk && line.startsWith("warning: ")) {
                continue;
            }
            if (!inHunk && line.startsWith("diff --git ")) {
                out.append("diff --git a/").append(relPath).append(" b/").append(relPath).append('\n');
            } else if (!inHunk && (line.startsWith("--- ") || line.startsWith("+++ "))) {
                out.append(line.startsWith("--- ") ? "--- a/" : "+++ b/").append(relPath).append('\n');
            } else {
                if (!inHunk && line.startsWith("@@")) {
                    inHunk = true;
                }
                out.append(line).append('\n');
            }
        }
        return out.toString().stripTrailing();
    }

    private static boolean scanFiles(Path root, Map<String, Path> files) {
        boolean[] truncated = new boolean[] {false};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    Path name = dir.getFileName();
                    if (!dir.equals(root)
                        && (Files.isSymbolicLink(dir) || (name != null && IGNORED_DIRS.contains(name.toString())))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    Path name = file.getFileName();
                    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || (name != null && ".git".equals(name.toString()))) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (files.size() >= MAX_SCANNED_FILES) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    files.put(root.relativize(file).toString().replace('\\', '/'), file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    log.debug("跳过不可读取文件 {}: {}", file, exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("扫描工作区 {} 失败: {}", root, e.getMessage());
        }
        return truncated[0];
    }

    private static boolean sameFileContent(Path left, Path right) {
        try {
            return Files.size(left) == Files.size(right) && Files.mismatch(left, right) == -1L;
        } catch (IOException e) {
            log.debug("比较文件内容失败 {} / {}: {}", left, right, e.getMessage());
            return false;
        }
    }

    private static String readTextIfSmall(Path file) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_FILE_BYTES) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(file);
            return Texts.isBinary(bytes) ? null : new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("读取文本文件失败 {}: {}", file, e.getMessage());
            return null;
        }
    }

    private static String trimPatch(String patch, int limit) {
        if (patch == null || patch.isEmpty()) {
            return "";
        }
        if (limit <= 0) {
            return PATCH_TRUNCATED_SUFFIX.stripLeading();
        }
        if (patch.length() <= limit) {
            return patch;
        }
        int cut = patch.lastIndexOf('\n', limit - 1);
        return (cut > 0 ? patch.substring(0, cut) : patch.substring(0, limit)) + PATCH_TRUNCATED_SUFFIX;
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
