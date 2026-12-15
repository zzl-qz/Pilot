package com.pilot.core.nativebridge;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import tools.jackson.databind.JsonNode;

/**
 * 进程内 Rust Git 与 Histogram Diff（{@code imara-diff} + 二进制 {@code .git/index} 解析）桥接。
 */
public final class PilotNativeGit {
    public record DiffResult(String diff, int added, int removed) {
    }

    public record RepoInfo(boolean gitRepo, String gitDir, String branch, String headSha, boolean detached) {
    }

    public record LsFilesResult(boolean gitRepo, List<String> files, boolean truncated) {
    }

    private PilotNativeGit() {
    }

    /** 使用 Rust Histogram 算法生成 git 兼容 unified diff（无 512 行编辑距离退化限制）。 */
    public static Optional<DiffResult> unifiedDiff(String path, String oldText, String newText, int contextLines) {
        if (path == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("path", path);
        if (oldText != null) {
            req.put("old_text", oldText);
        }
        req.put("new_text", newText == null ? "" : newText);
        req.put("context_lines", Math.max(0, contextLines));
        return PilotNativeLibrary.call("git.diff", req).map(data -> new DiffResult(data.path("diff").asString(""),
            data.path("added").asInt(0), data.path("removed").asInt(0)));
    }

    /** 进程内零 fork 读取 Git 仓库 HEAD 分支与提交 SHA（支持 worktree {@code .git} 指针文件）。 */
    public static Optional<RepoInfo> repoInfo(Path workspace) {
        if (workspace == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> req = Map.of("workspace", workspace.toAbsolutePath().normalize().toString());
        return PilotNativeLibrary.call("git.repo_info", req)
            .map(data -> new RepoInfo(data.path("is_git_repo").asBoolean(false), data.path("git_dir").asString(""),
                data.path("branch").asString(""), data.path("head_sha").asString(""),
                data.path("detached").asBoolean(false)));
    }

    /** 进程内直接解析 {@code .git/index}（v2/v3/v4）列出已跟踪文件，避免 fork 外部 {@code git ls-files}。 */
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
            return new LsFilesResult(data.path("is_git_repo").asBoolean(false), List.copyOf(files),
                data.path("truncated").asBoolean(false));
        });
    }
}
