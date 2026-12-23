package com.pilot.core.nativebridge;

import com.pilot.kit.util.Copies;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 进程内 Rust Git 引擎与 Histogram Diff（imara-diff + 二进制 .git/index / 对象库 / worktree 解析）桥接
 */
public final class PilotNativeGit {

    public record DiffResult(String diff, int added, int removed) {
    }

    public record RepoInfo(boolean gitRepo, String gitDir, String branch, String headSha, boolean detached) {
    }

    public record LsFilesResult(boolean gitRepo, List<String> files, boolean truncated) {
    }

    public record StatusEntry(String path, String status, String porcelain, String indexStatus, String worktreeStatus) {
    }

    public record StatusResult(boolean gitRepo, boolean hasHead, String branch, String headSha, boolean possibleRename,
                               boolean truncated, List<StatusEntry> entries) {
    }

    public record CommitItem(String sha, String shortSha, String author, String authorEmail, long timestamp,
                             String isoDate, String subject) {
    }

    public record LogResult(boolean gitRepo, String branch, String headSha, List<CommitItem> commits) {
    }

    public record WorktreeInfo(String name, String path, String gitDir, String branch, String headSha, boolean detached,
                               boolean main, boolean locked, String lockReason, boolean prunable) {
    }

    public record WorktreesResult(boolean gitRepo, String mainWorktree, List<WorktreeInfo> worktrees) {
    }

    public record WorkingFileDiff(String path, String status, int added, int removed, boolean binary, String diff) {
    }

    public record WorkingDiffResult(boolean gitRepo, List<WorkingFileDiff> files, String diff, int totalAdded,
                                    int totalRemoved, boolean truncated) {
    }

    private PilotNativeGit() {
    }

    /**
     * 使用 Rust Histogram 算法生成 git 兼容 unified diff（无 512 行编辑距离退化限制）
     */
    public static Optional<DiffResult> unifiedDiff(String path, String oldText, String newText, int contextLines) {
        if (path == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("path", path);
        if (oldText != null) {
            req.put("old_text", oldText);
        }
        req.put("new_text", Copies.text(newText));
        req.put("context_lines", Math.max(0, contextLines));
        return PilotNativeLibrary.call("git.diff", req).map(data -> new DiffResult(
                data.path("diff").asString(""),
                data.path("added").asInt(0),
                data.path("removed").asInt(0)));
    }

    /**
     * 进程内零 fork 读取 Git 仓库 HEAD 分支与提交 SHA（支持 worktree .git 指针文件）
     */
    public static Optional<RepoInfo> repoInfo(Path workspace) {
        if (workspace == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> req = Map.of("workspace", workspace.toAbsolutePath().normalize().toString());
        return PilotNativeLibrary.call("git.repo_info", req).map(data -> new RepoInfo(
                data.path("is_git_repo").asBoolean(false),
                data.path("git_dir").asString(""),
                data.path("branch").asString(""),
                data.path("head_sha").asString(""),
                data.path("detached").asBoolean(false)));
    }

    /**
     * 进程内直接解析 .git/index（v2/v3/v4）列出已跟踪文件，避免 fork 外部 git ls-files
     */
    public static Optional<LsFilesResult> lsFiles(Path workspace, int limit) {
        if (workspace == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("workspace", workspace.toAbsolutePath().normalize().toString());
        req.put("limit", Math.max(1, limit));
        return PilotNativeLibrary.call("git.ls_files", req).map(data -> {
            List<String> files = new ArrayList<>();
            JsonNode arr = data.path("files");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    files.add(n.asString(""));
                }
            }
            return new LsFilesResult(
                    data.path("is_git_repo").asBoolean(false),
                    List.copyOf(files),
                    data.path("truncated").asBoolean(false));
        });
    }

    /**
     * 进程内零 fork 对比 .git/index、HEAD 对象与工作区文件，返回修改/删除/未跟踪状态（尊重 .gitignore）
     */
    public static Optional<StatusResult> statusPorcelain(Path workspace, int limit) {
        return statusPorcelain(workspace, limit, true);
    }

    /**
     * 进程内零 fork 状态扫描，支持控制是否扫描未跟踪文件
     */
    public static Optional<StatusResult> statusPorcelain(Path workspace, int limit, boolean includeUntracked) {
        if (workspace == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("workspace", workspace.toAbsolutePath().normalize().toString());
        req.put("limit", Math.max(1, limit));
        req.put("include_untracked", includeUntracked);
        return PilotNativeLibrary.call("git.status_porcelain", req).map(PilotNativeGit::parseStatusResult);
    }

    /**
     * 进程内零 fork 读取近期提交链（支持 loose 对象与 packfile v2）
     */
    public static Optional<LogResult> logRecent(Path workspace, int limit) {
        if (workspace == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("workspace", workspace.toAbsolutePath().normalize().toString());
        req.put("limit", Math.max(1, limit));
        return PilotNativeLibrary.call("git.log_recent", req).map(PilotNativeGit::parseLogResult);
    }

    /**
     * 进程内零 fork 解析主仓与 .git/worktrees/* 元数据，替代高频 git worktree list
     */
    public static Optional<WorktreesResult> worktrees(Path workspace) {
        if (workspace == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> req = Map.of("workspace", workspace.toAbsolutePath().normalize().toString());
        return PilotNativeLibrary.call("git.worktrees", req).map(PilotNativeGit::parseWorktreesResult);
    }

    /**
     * 进程内读取 HEAD/index 对象与工作区文件，直接用 Rust imara-diff 生成 Histogram Diff
     */
    public static Optional<WorkingDiffResult> workingDiff(Path workspace, List<String> paths, String against,
                                                          int contextLines) {
        if (workspace == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("workspace", workspace.toAbsolutePath().normalize().toString());
        if (paths != null && !paths.isEmpty()) {
            req.put("paths", paths);
        }
        if (against != null && !against.isBlank()) {
            req.put("against", against);
        }
        req.put("context_lines", Math.max(0, contextLines));
        return PilotNativeLibrary.call("git.working_diff", req).map(PilotNativeGit::parseWorkingDiffResult);
    }

    private static StatusResult parseStatusResult(JsonNode data) {
        List<StatusEntry> entries = new ArrayList<>();
        JsonNode arr = data.path("entries");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                entries.add(new StatusEntry(
                        n.path("path").asString(""),
                        n.path("status").asString(""),
                        n.path("porcelain").asString(""),
                        n.path("index_status").asString(" "),
                        n.path("worktree_status").asString(" ")));
            }
        }
        return new StatusResult(
                data.path("is_git_repo").asBoolean(false),
                data.path("has_head").asBoolean(false),
                data.path("branch").asString(""),
                data.path("head_sha").asString(""),
                data.path("possible_rename").asBoolean(false),
                data.path("truncated").asBoolean(false),
                List.copyOf(entries));
    }

    private static LogResult parseLogResult(JsonNode data) {
        List<CommitItem> commits = new ArrayList<>();
        JsonNode arr = data.path("commits");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                commits.add(new CommitItem(
                        n.path("sha").asString(""),
                        n.path("short_sha").asString(""),
                        n.path("author").asString(""),
                        n.path("author_email").asString(""),
                        n.path("timestamp").asLong(0L),
                        n.path("iso_date").asString(""),
                        n.path("subject").asString("")));
            }
        }
        return new LogResult(
                data.path("is_git_repo").asBoolean(false),
                data.path("branch").asString(""),
                data.path("head_sha").asString(""),
                List.copyOf(commits));
    }

    private static WorktreesResult parseWorktreesResult(JsonNode data) {
        List<WorktreeInfo> list = new ArrayList<>();
        JsonNode arr = data.path("worktrees");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                list.add(new WorktreeInfo(
                        n.path("name").asString(""),
                        n.path("path").asString(""),
                        n.path("git_dir").asString(""),
                        n.path("branch").asString(""),
                        n.path("head_sha").asString(""),
                        n.path("detached").asBoolean(false),
                        n.path("is_main").asBoolean(false),
                        n.path("locked").asBoolean(false),
                        n.path("lock_reason").asString(""),
                        n.path("prunable").asBoolean(false)));
            }
        }
        return new WorktreesResult(
                data.path("is_git_repo").asBoolean(false),
                data.path("main_worktree").asString(""),
                List.copyOf(list));
    }

    private static WorkingDiffResult parseWorkingDiffResult(JsonNode data) {
        List<WorkingFileDiff> files = new ArrayList<>();
        JsonNode arr = data.path("files");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                files.add(new WorkingFileDiff(
                        n.path("path").asString(""),
                        n.path("status").asString(""),
                        n.path("added").asInt(0),
                        n.path("removed").asInt(0),
                        n.path("binary").asBoolean(false),
                        n.path("diff").asString("")));
            }
        }
        return new WorkingDiffResult(
                data.path("is_git_repo").asBoolean(false),
                List.copyOf(files),
                data.path("diff").asString(""),
                data.path("total_added").asInt(0),
                data.path("total_removed").asInt(0),
                data.path("truncated").asBoolean(false));
    }
}
