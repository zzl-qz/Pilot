package com.pilot.server.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import lombok.Getter;

/**
 * 工作区文件撤销与 Hunk 级暂存/取消暂存/撤销执行器。
 */
final class ChangeServiceHunkOps {

    private static final int MAX_HUNK_PATCH_CHARS = 512 * 1024; // 单个差异块文本长度上限
    private static final Pattern HUNK_HEADER = Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+\\d+(?:,\\d+)? @@.*$"); // 标准 hunk 头

    private ChangeServiceHunkOps() {
    }

    /** 撤销文件改动：已跟踪文件回退到 HEAD，未跟踪/新增文件直接删除。 */
    static ChangeService.RestoreReport restore(Path workspace, List<String> paths, boolean all) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeServiceGitSupport.hasGitMetadata(root)) {
            return new ChangeService.RestoreReport(List.of(), List.of(), List.of(), "工作区不是 git 仓库，无法撤销改动");
        }
        ChangeServiceGitSupport.StatusScan scan = ChangeServiceGitSupport.statuses(root);
        Map<String, String> codes = scan.getCodes();
        List<String> restored = new ArrayList<>();
        List<String> deleted = new ArrayList<>();
        List<ChangeService.RestoreFailure> failed = new ArrayList<>();
        List<String> wanted = resolveRestoreTargets(paths, all, codes, failed);
        if (wanted.isEmpty()) {
            return new ChangeService.RestoreReport(List.of(), List.of(), List.copyOf(failed), null);
        }

        boolean head = ChangeServiceGitSupport.hasHead(root);
        for (String path : wanted) {
            restoreSingle(root, path, codes.get(path), head, restored, deleted, failed);
        }
        return new ChangeService.RestoreReport(List.copyOf(restored), List.copyOf(deleted), List.copyOf(failed), null);
    }

    /** 丢弃单个已跟踪文件的未暂存改动，不触碰暂存区。 */
    static ChangeService.GitOperationResult discardUnstaged(Path workspace, String rawPath) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeServiceGitSupport.hasGitMetadata(root)) {
            return new ChangeService.GitOperationResult(false, "当前工作区不是 Git 仓库");
        }
        String path = ChangeServiceGitSupport.safeRelative(rawPath);
        if (path == null) {
            return new ChangeService.GitOperationResult(false, "路径不在工作区内，已拒绝");
        }
        String code = ChangeServiceGitSupport.statuses(root).getCodes().get(path);
        if (code == null) {
            return new ChangeService.GitOperationResult(false, "该文件没有未提交改动");
        }
        if ("U".equals(code)) {
            return new ChangeService.GitOperationResult(false, "文件处于合并冲突状态，请先手动解决冲突，拒绝自动删除");
        }
        if ("??".equals(code)) {
            return new ChangeService.GitOperationResult(false, "未跟踪的新文件不支持放弃未暂存改动");
        }
        if (ChangeServiceGitSupport.run(root, List.of("git", "diff", "--quiet", "--", ":(literal)" + path))
            .getExitCode() == 0) {
            return new ChangeService.GitOperationResult(false, "该文件没有未暂存改动");
        }
        ChangeServiceGitSupport.CommandResult result =
            ChangeServiceGitSupport.run(root, List.of("git", "restore", "--worktree", "--", ":(literal)" + path));
        if (result.getExitCode() != 0) {
            // 兼容 git 2.23 之前无 restore 子命令的环境
            result = ChangeServiceGitSupport.run(root, List.of("git", "checkout", "--", ":(literal)" + path));
        }
        return result.getExitCode() == 0 ? new ChangeService.GitOperationResult(true, null)
            : new ChangeService.GitOperationResult(false,
                ChangeServiceGitSupport.firstUsefulError(result.getOutput(), "放弃文件改动失败"));
    }

    /** 仅将单个已跟踪文件中的指定 Hunk 块加入暂存区。 */
    static ChangeService.GitOperationResult stageHunk(Path workspace, String rawPath, String rawHunkPatch) {
        HunkContext target = prepareHunk(workspace, rawPath, rawHunkPatch, "未跟踪的新文件不支持按块暂存");
        if (target.getError() != null) {
            return target.getError();
        }
        if (ChangeServiceGitSupport.runWithStdin(target.getRoot(),
            List.of("git", "apply", "--cached", "--reverse", "--check", "--recount", "--whitespace=nowarn", "-"),
            target.getPatch()).getExitCode() == 0) {
            return new ChangeService.GitOperationResult(true, null);
        }
        ChangeServiceGitSupport.CommandResult result = ChangeServiceGitSupport.runWithStdin(target.getRoot(),
            List.of("git", "apply", "--cached", "--recount", "--whitespace=nowarn", "-"), target.getPatch());
        return result.getExitCode() == 0 ? new ChangeService.GitOperationResult(true, null)
            : new ChangeService.GitOperationResult(false,
                ChangeServiceGitSupport.firstUsefulError(result.getOutput(), "暂存此改动块失败"));
    }

    /** 仅将单个已跟踪文件中的指定 Hunk 块从暂存区移回未暂存区，保留工作区内容。 */
    static ChangeService.GitOperationResult unstageHunk(Path workspace, String rawPath, String rawHunkPatch) {
        HunkContext target = prepareHunk(workspace, rawPath, rawHunkPatch, "未跟踪的新文件不支持按块取消暂存");
        if (target.getError() != null) {
            return target.getError();
        }
        ChangeServiceGitSupport.CommandResult result = ChangeServiceGitSupport.runWithStdin(target.getRoot(),
            List.of("git", "apply", "--cached", "--reverse", "--recount", "--whitespace=nowarn", "-"),
            target.getPatch());
        return result.getExitCode() == 0 ? new ChangeService.GitOperationResult(true, null)
            : new ChangeService.GitOperationResult(false,
                ChangeServiceGitSupport.firstUsefulError(result.getOutput(), "取消暂存此改动块失败"));
    }

    /** 仅反向撤销单个已跟踪文件中的指定 Hunk 块（支持未暂存与已暂存块），保留同文件其他改动。 */
    static ChangeService.GitOperationResult discardHunk(Path workspace, String rawPath, String rawHunkPatch) {
        HunkContext target = prepareHunk(workspace, rawPath, rawHunkPatch, "未跟踪的新文件不支持按块撤销");
        if (target.getError() != null) {
            return target.getError();
        }
        boolean stagedInIndex = ChangeServiceGitSupport.runWithStdin(target.getRoot(),
            List.of("git", "apply", "--cached", "--reverse", "--check", "--recount", "--whitespace=nowarn", "-"),
            target.getPatch()).getExitCode() == 0;
        if (stagedInIndex) return discardStagedHunk(target);
        ChangeServiceGitSupport.CommandResult result = ChangeServiceGitSupport.runWithStdin(target.getRoot(),
            List.of("git", "apply", "--reverse", "--recount", "--whitespace=nowarn", "-"), target.getPatch());
        return result.getExitCode() == 0 ? new ChangeService.GitOperationResult(true, null)
            : new ChangeService.GitOperationResult(false,
                ChangeServiceGitSupport.firstUsefulError(result.getOutput(), "撤销此改动块失败"));
    }

    private static ChangeService.GitOperationResult discardStagedHunk(HunkContext target) {
        ChangeServiceGitSupport.CommandResult unstage = ChangeServiceGitSupport.runWithStdin(target.getRoot(),
            List.of("git", "apply", "--cached", "--reverse", "--recount", "--whitespace=nowarn", "-"),
            target.getPatch());
        if (unstage.getExitCode() != 0) {
            return new ChangeService.GitOperationResult(false,
                ChangeServiceGitSupport.firstUsefulError(unstage.getOutput(), "撤销此已暂存改动块失败"));
        }
        boolean applicableToWorktree = ChangeServiceGitSupport.runWithStdin(target.getRoot(),
            List.of("git", "apply", "--reverse", "--check", "--recount", "--whitespace=nowarn", "-"),
            target.getPatch()).getExitCode() == 0;
        if (!applicableToWorktree) return new ChangeService.GitOperationResult(true, null);
        ChangeServiceGitSupport.CommandResult worktree = ChangeServiceGitSupport.runWithStdin(target.getRoot(),
            List.of("git", "apply", "--reverse", "--recount", "--whitespace=nowarn", "-"), target.getPatch());
        if (worktree.getExitCode() == 0) return new ChangeService.GitOperationResult(true, null);
        ChangeServiceGitSupport.runWithStdin(target.getRoot(),
            List.of("git", "apply", "--cached", "--recount", "--whitespace=nowarn", "-"), target.getPatch());
        return new ChangeService.GitOperationResult(false,
            ChangeServiceGitSupport.firstUsefulError(worktree.getOutput(), "撤销工作区改动块失败"));
    }

    private static List<String> resolveRestoreTargets(List<String> paths, boolean all, Map<String, String> codes,
        List<ChangeService.RestoreFailure> failed) {
        if (all) {
            return List.copyOf(codes.keySet());
        }
        List<String> filtered = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : paths == null ? List.<String>of() : paths) {
            String path = ChangeServiceGitSupport.safeRelative(raw);
            if (path == null) {
                failed.add(new ChangeService.RestoreFailure(String.valueOf(raw), "路径不在工作区内，已拒绝"));
            } else if (seen.add(path)) {
                filtered.add(path);
            }
        }
        return List.copyOf(filtered);
    }

    private static void restoreSingle(Path root, String path, String code, boolean head, List<String> restored,
        List<String> deleted, List<ChangeService.RestoreFailure> failed) {
        if (code == null) {
            failed.add(new ChangeService.RestoreFailure(path, "没有未提交的改动"));
            return;
        }
        if ("U".equals(code)) {
            failed.add(new ChangeService.RestoreFailure(path, "文件处于合并冲突状态，请先手动解决冲突，拒绝自动删除"));
            return;
        }
        if (code.indexOf('?') >= 0 || code.indexOf('A') >= 0) {
            deleteUntrackedOrAdded(root, path, code, deleted, failed);
            return;
        }
        if (!head) {
            failed.add(new ChangeService.RestoreFailure(path, "仓库还没有提交，没有可回退的版本"));
            return;
        }
        ChangeServiceGitSupport.CommandResult result = ChangeServiceGitSupport.run(root,
            List.of("git", "restore", "--source=HEAD", "--staged", "--worktree", "--", ":(literal)" + path));
        if (result.getExitCode() != 0) {
            // 兼容 git 2.23 之前无 restore 或路径不在 HEAD 里的场景
            result = ChangeServiceGitSupport.run(root, List.of("git", "checkout", "HEAD", "--", ":(literal)" + path));
        }
        if (result.getExitCode() == 0) {
            restored.add(path);
        } else {
            failed.add(new ChangeService.RestoreFailure(path,
                ChangeServiceGitSupport.firstUsefulError(result.getOutput(), "git 撤销失败")));
        }
    }

    private static void deleteUntrackedOrAdded(Path root, String path, String code, List<String> deleted,
        List<ChangeService.RestoreFailure> failed) {
        if (code.indexOf('A') >= 0) {
            ChangeServiceGitSupport.run(root, List.of("git", "rm", "--cached", "--force", "--", ":(literal)" + path));
        }
        try {
            if (Files.deleteIfExists(root.resolve(path))) {
                deleted.add(path);
            } else {
                failed.add(new ChangeService.RestoreFailure(path, "文件已不存在"));
            }
        } catch (IOException e) {
            failed.add(new ChangeService.RestoreFailure(path, "删除失败：" + e.getMessage()));
        }
    }

    private static HunkContext prepareHunk(Path workspace, String rawPath, String rawHunkPatch, String untrackedError) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeServiceGitSupport.hasGitMetadata(root)) {
            return HunkContext.fail(new ChangeService.GitOperationResult(false, "当前工作区不是 Git 仓库"));
        }
        String path = ChangeServiceGitSupport.safeRelative(rawPath);
        if (path == null || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) {
            return HunkContext.fail(new ChangeService.GitOperationResult(false, "路径不在工作区内，已拒绝"));
        }
        if (rawHunkPatch == null || rawHunkPatch.isBlank() || rawHunkPatch.length() > MAX_HUNK_PATCH_CHARS) {
            return HunkContext.fail(new ChangeService.GitOperationResult(false, "差异块内容无效"));
        }
        String normalizedHunk = rawHunkPatch.replace("\r\n", "\n").replace('\r', '\n');
        String[] hunkLines = normalizedHunk.split("\n", -1);
        int effectiveLen = hunkLines.length;
        while (effectiveLen > 1 && hunkLines[effectiveLen - 1].isEmpty()) {
            effectiveLen--;
        }
        if (effectiveLen < 2 || !HUNK_HEADER.matcher(hunkLines[0]).matches()) {
            return HunkContext.fail(new ChangeService.GitOperationResult(false, "仅支持标准的单个差异块操作"));
        }
        for (int i = 1; i < effectiveLen; i++) {
            String line = hunkLines[i];
            if (line.isEmpty()) {
                continue;
            }
            char prefix = line.charAt(0);
            if (prefix != ' ' && prefix != '+' && prefix != '-' && prefix != '\\') {
                return HunkContext.fail(new ChangeService.GitOperationResult(false, "差异块包含非法文件头或多块内容，已拒绝"));
            }
        }
        StringBuilder cleanHunk = new StringBuilder(normalizedHunk.length() + 1);
        for (int i = 0; i < effectiveLen; i++) {
            cleanHunk.append(hunkLines[i]).append('\n');
        }
        String code = ChangeServiceGitSupport.statuses(root).getCodes().get(path);
        if (code == null) {
            return HunkContext.fail(new ChangeService.GitOperationResult(false, "该文件没有未提交改动"));
        }
        if ("U".equals(code)) {
            return HunkContext.fail(new ChangeService.GitOperationResult(false, "文件处于合并冲突状态，请先手动解决冲突"));
        }
        if ("??".equals(code)) {
            return HunkContext.fail(new ChangeService.GitOperationResult(false, untrackedError));
        }
        boolean needsQuote = path.contains(" ") || path.contains("\t") || path.contains("\"") || path.contains("\\");
        String escaped = path.replace("\\", "\\\\").replace("\"", "\\\"");
        String aPath = needsQuote ? "\"a/" + escaped + "\"" : "a/" + path;
        String bPath = needsQuote ? "\"b/" + escaped + "\"" : "b/" + path;
        String patch = "diff --git " + aPath + " " + bPath + "\n--- " + aPath + "\n+++ " + bPath + "\n" + cleanHunk;
        return new HunkContext(root, path, code, patch, null);
    }

    @Getter
    private static class HunkContext {
        private final Path root; // 归一化后的工作区根目录
        private final String path; // 目标文件相对路径
        private final String code; // 当前 Git 状态码
        private final String patch; // 拼装完整文件头后的单块补丁
        private final ChangeService.GitOperationResult error; // 预检失败结果（正常时为 null）

        HunkContext(Path root, String path, String code, String patch, ChangeService.GitOperationResult error) {
            this.root = root;
            this.path = path;
            this.code = code;
            this.patch = patch;
            this.error = error;
        }

        private static HunkContext fail(ChangeService.GitOperationResult error) {
            return new HunkContext(null, null, null, null, error);
        }
    }
}
