package com.pilot.server.git;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.server.git.GitWorktreeProcess.CommandResult;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Git worktree 未提交基线捕获、交回补丁生成、冲突预检与三方合并执行工具。
 */
@Slf4j
final class GitWorktreeHandoff {

    private static final int MAX_PREVIEW_DIFF_CHARS = 200_000; // 预览补丁最大展示字符数
    private static final long MAX_CONFLICT_SCAN_BYTES = 10_000_000L; // 冲突标记扫描的单文件字节上限
    private static final Pattern SUBMODULE_MODE_PATTERN =
        Pattern.compile("(?m)^:(?:160000 [0-9]{6}|[0-9]{6} 160000) "); // Git 子模块条目模式

    private GitWorktreeHandoff() {
    }

    /**
     * 通过临时 index 把原目录当前未提交改动安全带入新建 worktree 并记为基线提交：
     * 不修改原目录及其 .git/index；后续 handoff 从基线提交起算 diff，不会重复应用原目录已有脏改动。
     */
    static String applyUncommittedBaseline(Path root, Path destination, String baseCommit) {
        String dirtyDiff = captureDirtyDiff(root, baseCommit);
        if (dirtyDiff.isBlank()) {
            return null;
        }
        CommandResult applied =
            GitWorktreeProcess.command(destination, Map.of(), dirtyDiff, "apply", "--binary", "--whitespace=nowarn");
        Checks.isTrue(applied.getExit() == 0,
            () -> new IllegalArgumentException("带入当前未提交改动失败：" + applied.getOutput().strip()));
        GitWorktreeProcess.checked(GitWorktreeProcess.git(destination, "add", "--all", "--", "."));
        GitWorktreeProcess.commitAsRepoUser(destination, "worktree baseline from uncommitted changes");
        return GitWorktreeProcess.checked(GitWorktreeProcess.git(destination, "rev-parse", "HEAD")).strip();
    }

    private static String captureDirtyDiff(Path root, String baseCommit) {
        Path index = null;
        try {
            index = GitWorktreeProcess.createTempIndex("pilot-baseline-");
            Map<String, String> env = GitWorktreeProcess.indexEnv(index);
            GitWorktreeProcess.checked(GitWorktreeProcess.command(root, env, null, "read-tree", baseCommit));
            GitWorktreeProcess.checked(GitWorktreeProcess.command(root, env, null, "add", "-u", "--", "."));
            skipTrackedSpecialEntries(root, env, baseCommit);
            List<String> untracked = collectSafeUntracked(root, env);
            GitWorktreeProcess.runBatchedPathCommand(root, env, List.of("--literal-pathspecs", "add", "--"), untracked);
            return GitWorktreeProcess.checked(GitWorktreeProcess.command(root, env, null, "diff", "--cached",
                "--binary", "--full-index", "--no-renames", baseCommit, "--"));
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取当前未提交改动：" + e.getMessage(), e);
        } finally {
            GitWorktreeProcess.deleteTempIndex(index);
        }
    }

    private static void skipTrackedSpecialEntries(Path root, Map<String, String> env, String baseCommit) {
        String raw = GitWorktreeProcess.checked(
            GitWorktreeProcess.command(root, env, null, "diff", "--cached", "--raw", "--no-renames", "-z", baseCommit,
                "--"));
        if (raw.isEmpty()) {
            return;
        }
        String[] tokens = raw.split("\\u0000");
        List<String> skipped = new ArrayList<>();
        for (int i = 0; i + 1 < tokens.length; i++) {
            String meta = tokens[i];
            if (!meta.startsWith(":")) {
                continue;
            }
            String path = tokens[++i];
            if (path.isEmpty()) {
                continue;
            }
            String[] parts = meta.substring(1).split(" ");
            String srcMode = parts.length > 0 ? parts[0] : "";
            String dstMode = parts.length > 1 ? parts[1] : "";
            boolean specialMode = "160000".equals(srcMode) || "160000".equals(dstMode) || "120000".equals(srcMode)
                || "120000".equals(dstMode);
            if (specialMode || GitWorktreeProcess.hasSymlinkComponent(root, path)
                || GitWorktreeProcess.isSubmoduleOrNestedRepo(root, path)) {
                skipped.add(path);
            }
        }
        GitWorktreeProcess.runBatchedPathCommand(root, env,
            List.of("--literal-pathspecs", "reset", "-q", baseCommit, "--"), skipped);
    }

    private static List<String> collectSafeUntracked(Path root, Map<String, String> env) {
        String raw = GitWorktreeProcess.checked(
            GitWorktreeProcess.command(root, env, null, "ls-files", "--others", "--exclude-standard", "-z", "--", "."));
        if (raw.isEmpty()) {
            return List.of();
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        List<String> safe = new ArrayList<>();
        for (String path : raw.split("\\u0000")) {
            if (path.isEmpty() || path.endsWith("/")) {
                continue;
            }
            Path resolved = normalizedRoot.resolve(path).normalize();
            if (!resolved.startsWith(normalizedRoot) || GitWorktreeProcess.hasSymlinkComponent(normalizedRoot, path)
                || GitWorktreeProcess.isSubmoduleOrNestedRepo(normalizedRoot, path)
                || !Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            safe.add(path);
        }
        return safe;
    }

    /** 临时 Git index 捕获相对创建基线的全部提交、工作区改动与新增文件，并计算目标一致性摘要。 */
    static Patch buildPatch(GitWorktrees.Meta meta) {
        Path copy = Path.of(meta.path());
        Path base = Path.of(meta.base());
        Path index = null;
        try {
            index = GitWorktreeProcess.createTempIndex("pilot-handoff-");
            Map<String, String> env = GitWorktreeProcess.indexEnv(index);
            GitWorktreeProcess.checked(GitWorktreeProcess.command(copy, env, null, "read-tree", meta.commit()));
            GitWorktreeProcess.checked(GitWorktreeProcess.command(copy, env, null, "add", "--all", "--", "."));
            String modes = GitWorktreeProcess.checked(
                GitWorktreeProcess.command(copy, env, null, "diff", "--cached", "--raw", meta.commit(), "--"));
            Checks.isTrue(!SUBMODULE_MODE_PATTERN.matcher(modes).find(), "交回涉及子模块，请在 Git 中手动处理");
            String diff = GitWorktreeProcess.checked(GitWorktreeProcess.command(copy, env, null, "diff", "--cached",
                "--binary", "--full-index", meta.commit(), "--"));
            // 补丁保留 Git 的重命名信息，清单则必须同时覆盖旧路径和新路径，供权限检查、预览校验和冲突回滚使用。
            String names = GitWorktreeProcess.checked(GitWorktreeProcess.command(copy, env, null, "diff", "--cached",
                "--no-renames", "--name-only", "-z", meta.commit(), "--"));
            List<String> files = Arrays.stream(names.split("\\u0000")).filter(n -> !n.isEmpty()).toList();
            String revision = computeRevision(meta, copy, base, diff, files);
            CommandResult check = diff.isBlank() ? new CommandResult(0, "")
                : GitWorktreeProcess.command(base, Map.of(), diff, "apply", "--check", "--binary",
                    "--whitespace=nowarn");
            String conflict = check.getExit() == 0 ? "" : "原目录存在冲突，尚未交回任何改动：" + check.getOutput().strip();
            return new Patch(meta, files, diff, revision, conflict);
        } catch (IOException e) {
            throw new IllegalArgumentException("无法准备交回预览：" + e.getMessage(), e);
        } finally {
            GitWorktreeProcess.deleteTempIndex(index);
        }
    }

    private static String computeRevision(GitWorktrees.Meta meta, Path copy, Path base, String diff,
        List<String> files) throws IOException {
        var digest = Sha256.newDigest();
        digest.update(meta.id().getBytes(StandardCharsets.UTF_8));
        digest.update(meta.commit().getBytes(StandardCharsets.UTF_8));
        digest.update(diff.getBytes(StandardCharsets.UTF_8));
        digest.update(GitWorktreeProcess
            .checked(GitWorktreeProcess.git(base, "rev-parse", "HEAD", "--symbolic-full-name", "HEAD"))
            .getBytes(StandardCharsets.UTF_8));
        Path normalizedBase = base.normalize();
        for (String name : files) {
            Path destination = base.resolve(name).normalize();
            Checks.isTrue(destination.startsWith(normalizedBase), () -> new IllegalArgumentException("拒绝越界路径：" + name));
            Path parent = destination;
            while (parent != null && parent.startsWith(base)) {
                Checks.isTrue(!Files.isSymbolicLink(parent),
                    () -> new IllegalArgumentException("交回涉及符号链接，请手动处理：" + name));
                parent = parent.getParent();
            }
            Checks.isTrue(!Files.isSymbolicLink(copy.resolve(name)),
                () -> new IllegalArgumentException("交回涉及符号链接，请手动处理：" + name));
            digest.update(name.getBytes(StandardCharsets.UTF_8));
            digest.update((byte)0);
            if (Files.isRegularFile(destination)) {
                digest.update((byte)1);
                Sha256.update(digest, destination);
            } else {
                digest.update((byte)(Files.exists(destination) ? 2 : 3));
            }
        }
        return Sha256.finishHex(digest);
    }

    static GitWorktrees.Preview toPreview(Patch patch) {
        GitWorktrees.Meta meta = patch.getMeta();
        String diff = patch.getDiff();
        return new GitWorktrees.Preview(meta.base(), meta.path(), meta.commit(), patch.getFiles(),
            diff.substring(0, Math.min(MAX_PREVIEW_DIFF_CHARS, diff.length())), diff.length() > MAX_PREVIEW_DIFF_CHARS,
            patch.getRevision(), patch.getConflict());
    }

    static void applyDirect(Path basePath, String diff) {
        CommandResult applied =
            GitWorktreeProcess.command(basePath, Map.of(), diff, "apply", "--binary", "--whitespace=nowarn");
        Checks.isTrue(applied.getExit() == 0,
            () -> new IllegalArgumentException("交回失败，请检查原目录：" + applied.getOutput().strip()));
    }

    /**
     * 在临时 GIT_INDEX_FILE 中对原目录当前工作区状态建索引并执行 {@code git apply --3way}：
     * 1. 原目录存在未暂存改动（如前一个 worktree 刚交回或用户本地修改）时也能正常三方合并，不会报 does not match index；
     * 2. 不污染用户真实的 .git/index 暂存区。
     */
    static ThreeWayOutcome applyThreeWayWithTempIndex(Path basePath, String diff, List<String> files) {
        Path index = null;
        try {
            index = GitWorktreeProcess.createTempIndex("pilot-3way-");
            Map<String, String> env = GitWorktreeProcess.indexEnv(index);
            CommandResult head = GitWorktreeProcess.git(basePath, "rev-parse", "--verify", "HEAD^{tree}");
            if (head.getExit() == 0) {
                GitWorktreeProcess.checked(GitWorktreeProcess.command(basePath, env, null, "read-tree", "HEAD"));
            }
            if (!files.isEmpty()) {
                // 新文件在主目录和 HEAD 中都可能不存在，git add 会因单个路径不匹配而放弃整批本地修改。
                String paths = String.join("\0", files) + "\0";
                GitWorktreeProcess.checked(
                    GitWorktreeProcess.command(basePath, env, paths, "update-index", "--add", "--remove", "-z",
                        "--stdin"));
            }
            CommandResult merged =
                GitWorktreeProcess.command(basePath, env, diff, "apply", "--3way", "--binary", "--whitespace=nowarn");
            List<String> conflicted = merged.getExit() == 0 ? List.of() : unmergedFiles(basePath, env);
            return new ThreeWayOutcome(merged.getExit(), merged.getOutput().strip(), conflicted);
        } catch (IOException e) {
            return new ThreeWayOutcome(-1, "准备三方合并临时索引失败：" + e.getMessage(), List.of());
        } finally {
            GitWorktreeProcess.deleteTempIndex(index);
        }
    }

    static List<String> existingConflicts(Path basePath, List<String> targetFiles) {
        LinkedHashSet<String> conflicts = new LinkedHashSet<>(unmergedFiles(basePath, Map.of()));
        Path normalizedBase = basePath.toAbsolutePath().normalize();
        for (String name : targetFiles) {
            Path target = normalizedBase.resolve(name).normalize();
            if (target.startsWith(normalizedBase) && hasConflictMarkers(target)) {
                conflicts.add(name);
            }
        }
        return List.copyOf(conflicts);
    }

    private static List<String> unmergedFiles(Path basePath, Map<String, String> env) {
        CommandResult exec =
            GitWorktreeProcess.command(basePath, env, null, "diff", "--name-only", "-z", "--diff-filter=U");
        if (exec.getExit() != 0 || exec.getOutput().isBlank()) {
            return List.of();
        }
        return Arrays.stream(exec.getOutput().split("\\u0000")).filter(s -> !s.isEmpty()).toList();
    }

    private static boolean hasConflictMarkers(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            if (Files.size(file) > MAX_CONFLICT_SCAN_BYTES) {
                return false;
            }
        } catch (IOException e) {
            log.debug("读取文件大小跳过冲突标记检查: {}", file, e);
            return false;
        }
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            return containsConflictMarkers(reader);
        } catch (IOException e) {
            log.debug("读取文件内容跳过冲突标记检查: {}", file, e);
            return false;
        }
    }

    private static boolean containsConflictMarkers(BufferedReader reader) throws IOException {
        boolean sawStart = false;
        boolean sawMid = false;
        String line;
        while ((line = reader.readLine()) != null) {
            if (!sawStart && (line.equals("<<<<<<<") || line.startsWith("<<<<<<< "))) {
                sawStart = true;
            } else if (sawStart && !sawMid && "=======".equals(line)) {
                sawMid = true;
            } else if (sawStart && sawMid && (line.equals(">>>>>>>") || line.startsWith(">>>>>>> "))) {
                return true;
            }
        }
        return false;
    }

    static Map<Path, byte[]> snapshotTargets(Path basePath, List<String> files) {
        Map<Path, byte[]> backup = new LinkedHashMap<>();
        Path normalizedBase = basePath.normalize();
        for (String name : files) {
            Path target = basePath.resolve(name).normalize();
            if (!target.startsWith(normalizedBase)) {
                continue;
            }
            try {
                backup.put(target, Files.isRegularFile(target) ? Files.readAllBytes(target) : null);
            } catch (IOException ignored) {
            }
        }
        return backup;
    }

    static void restoreTargets(Map<Path, byte[]> backup) {
        for (Map.Entry<Path, byte[]> entry : backup.entrySet()) {
            restoreSingleTarget(entry.getKey(), entry.getValue());
        }
    }

    private static void restoreSingleTarget(Path target, byte[] content) {
        try {
            if (content == null) {
                Files.deleteIfExists(target);
                return;
            }
            Path parent = target.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.write(target, content);
        } catch (IOException ignored) {
        }
    }

    static String buildHandoffNote(List<String> files, List<String> conflictedFiles, boolean mergedThreeWay,
        boolean cleaned) {
        if (files.isEmpty()) {
            return cleaned ? "没有需要交回的改动，独立工作区已清理" : "没有需要交回的改动";
        }
        if (!conflictedFiles.isEmpty()) {
            return "已按三方合并写回原目录，以下文件含冲突标记需解决：" + String.join("、", conflictedFiles);
        }
        if (mergedThreeWay) {
            return cleaned ? "已通过三方合并交回原目录，并清理独立工作区" : "已通过三方合并交回原目录，独立工作区保留";
        }
        return cleaned ? "改动已交回原目录，并清理独立工作区" : "改动已交回原目录，独立工作区保留";
    }

    @Getter
    static class Patch {
        private final GitWorktrees.Meta meta; // worktree 登记元数据
        private final List<String> files; // 涉及变更的相对路径清单（覆盖重命名前后路径）
        private final String diff; // 相对基线的完整二进制补丁文本
        private final String revision; // 预览一致性校验摘要
        private final String conflict; // 预检冲突说明（无冲突时为空串）

        Patch(GitWorktrees.Meta meta, List<String> files, String diff, String revision, String conflict) {
            this.meta = meta;
            this.files = files;
            this.diff = diff;
            this.revision = revision;
            this.conflict = conflict;
        }
    }

    @Getter
    static class ThreeWayOutcome {
        private final int exit; // git apply --3way 退出码
        private final String output; // 命令输出摘要
        private final List<String> conflictedFiles; // 仍处于未合并状态的冲突文件列表

        ThreeWayOutcome(int exit, String output, List<String> conflictedFiles) {
            this.exit = exit;
            this.output = output;
            this.conflictedFiles = conflictedFiles;
        }
    }
}
