package com.pilot.server.coordination;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 隔离 Git worktree 子会话分支的安全合并工具。
 *
 * <p>合并前严格校验同仓归属、具名分支与主/子工作树干净度；出现合并冲突时立即执行
 * {@code git merge --abort} 恢复主工作区干净状态并返回冲突文件清单。
 */
@Slf4j
final class DelegationWorktreeMerger {

    private static final Duration GIT_MERGE_TIMEOUT = Duration.ofSeconds(30); // 单次 git 子进程超时
    private static final int GIT_MAX_OUTPUT_BYTES = 1024 * 1024; // 单次 git 输出截断上限
    private static final Map<String, String> GIT_NON_INTERACTIVE_ENV = Map.of("GIT_TERMINAL_PROMPT", "0"); // 禁止交互式凭据提示

    private DelegationWorktreeMerger() {
    }

    /** worktree 分支安全合并执行结果。 */
    @Getter
    static class WorktreeMergeOutcome {
        private final boolean merged; // 是否成功合并
        private final String branch; // 子会话分支名
        private final String targetBranch; // 主工作区目标分支名
        private final String summary; // 合并或冲突回滚摘要
        private final List<String> conflictFiles; // 冲突文件列表

        WorktreeMergeOutcome(boolean merged, String branch, String targetBranch, String summary,
            List<String> conflictFiles) {
            this.merged = merged;
            this.branch = branch;
            this.targetBranch = targetBranch;
            this.summary = summary;
            this.conflictFiles = conflictFiles;
        }
    }

    static WorktreeMergeOutcome mergeWorktreeBranch(Path masterWorkspace, Path workerWorkspace, String delegationId) {
        Path masterTop = resolveGitTopLevel(masterWorkspace, "主工作区");
        Path workerTop = resolveGitTopLevel(workerWorkspace, "子会话工作区");
        Checks.isTrue(!workerTop.equals(masterTop), () -> new IllegalArgumentException("子会话工作区与主工作区相同，不是独立 worktree"));

        Path workerGitFile = workerTop.resolve(".git");
        Checks.isTrue(Files.isRegularFile(workerGitFile, LinkOption.NOFOLLOW_LINKS),
            () -> new IllegalArgumentException("子会话工作区缺少有效的 Git worktree 指针文件"));
        Path masterCommon = resolveGitCommonDir(masterTop);
        Path workerCommon = resolveGitCommonDir(workerTop);
        Checks.isTrue(masterCommon.equals(workerCommon), () -> new IllegalArgumentException("子会话工作区不属于主工作区关联的 Git 仓库"));

        String workerBranch = requireNamedBranch(workerTop, "子会话 worktree");
        String targetBranch = requireNamedBranch(masterTop, "主工作区");
        Checks.isTrue(!workerBranch.equals(targetBranch),
            () -> new IllegalStateException("子会话分支与主工作区目标分支相同（" + targetBranch + "），无需合并"));

        ensureWorkerCleanForMerge(workerTop);
        ensureMasterCleanForMerge(masterTop, workerBranch);

        List<String> mergeCmd = buildMergeCommand(masterTop, delegationId, workerBranch, targetBranch);
        GitExec mergeRes = runGit(masterTop, mergeCmd);
        if (mergeRes.getExitCode() == 0) {
            String summary = summarizeSuccessfulMerge(masterTop, workerBranch, targetBranch, mergeRes.getOutput());
            return new WorktreeMergeOutcome(true, workerBranch, targetBranch, summary, List.of());
        }

        // 合并失败时识别冲突并立即中止，避免主工作区残留 MERGE_HEAD 或冲突标记
        List<String> conflictFiles = collectUnmergedFiles(masterTop);
        boolean mergeInProgress =
            runGit(masterTop, List.of("rev-parse", "--verify", "-q", "MERGE_HEAD")).getExitCode() == 0;
        if (mergeInProgress || !conflictFiles.isEmpty()) {
            abortMergeCleanly(masterTop);
            String summary = "合并分支 " + workerBranch + " 至 " + targetBranch + " 存在 " + conflictFiles.size()
                + " 个冲突文件，已自动执行 git merge --abort 恢复主工作区干净状态";
            return new WorktreeMergeOutcome(false, workerBranch, targetBranch, summary, conflictFiles);
        }
        throw new IllegalStateException("合并分支失败：" + firstGitError(mergeRes.getOutput(), "git merge 失败"));
    }

    private static Path resolveGitTopLevel(Path dir, String label) {
        Checks.isTrue(dir != null && Files.isDirectory(dir), () -> new IllegalArgumentException(label + "目录不存在"));
        GitExec res = runGit(dir, List.of("rev-parse", "--show-toplevel"));
        Checks.isTrue(res.getExitCode() == 0 && !res.getOutput().isBlank(),
            () -> new IllegalArgumentException(label + "不是有效的 Git 仓库"));
        return normalizeRealPath(Path.of(res.getOutput().strip()));
    }

    private static Path resolveGitCommonDir(Path repoTop) {
        GitExec res = runGit(repoTop, List.of("rev-parse", "--git-common-dir"));
        Checks.isTrue(res.getExitCode() == 0 && !res.getOutput().isBlank(),
            () -> new IllegalArgumentException("无法解析 Git 仓库共享元数据目录"));
        Path raw = Path.of(res.getOutput().strip());
        return normalizeRealPath(raw.isAbsolute() ? raw : repoTop.resolve(raw));
    }

    private static String requireNamedBranch(Path repoTop, String label) {
        GitExec sym = runGit(repoTop, List.of("symbolic-ref", "--short", "-q", "HEAD"));
        String branch = sym.getExitCode() == 0 ? sym.getOutput().strip() : "";
        Checks.isTrue(
            !branch.isEmpty() && !branch.startsWith("-")
                && runGit(repoTop, List.of("check-ref-format", "--branch", branch)).getExitCode() == 0,
            () -> new IllegalStateException(label + "当前未位于有效具名分支（可能是游离 HEAD），无法合并"));
        return branch;
    }

    private static void ensureWorkerCleanForMerge(Path workerTop) {
        GitExec tracked = runGit(workerTop, List.of("status", "--porcelain", "--untracked-files=no"));
        Checks.isTrue(tracked.getExitCode() == 0 && tracked.getOutput().isBlank(),
            () -> new IllegalStateException("子会话工作树存在未提交改动，请先提交后再合并分支"));
        List<String> untracked = listNonPilotUntracked(workerTop);
        Checks.isTrue(untracked.isEmpty(),
            () -> new IllegalStateException("子会话工作树存在未跟踪文件（" + String.join(", ", untracked) + "），请先提交或清理后再合并"));
    }

    private static void ensureMasterCleanForMerge(Path masterTop, String workerBranch) {
        Checks.isTrue(runGit(masterTop, List.of("rev-parse", "--verify", "-q", "MERGE_HEAD")).getExitCode() != 0,
            () -> new IllegalStateException("主工作区存在未完成的合并操作，请先处理后再合并"));
        GitExec tracked = runGit(masterTop, List.of("status", "--porcelain", "--untracked-files=no"));
        Checks.isTrue(tracked.getExitCode() == 0 && tracked.getOutput().isBlank(),
            () -> new IllegalStateException("主工作区存在未提交改动，请先提交或暂存后再合并子会话分支"));
        List<String> untracked = listNonPilotUntracked(masterTop);
        if (untracked.isEmpty()) {
            return;
        }
        GitExec incoming = runGit(masterTop, List.of("diff", "--name-only", "-z", "HEAD..." + workerBranch));
        if (incoming.getExitCode() != 0 || incoming.getOutput().isBlank()) {
            return;
        }
        Set<String> incomingFiles = new LinkedHashSet<>(
            Arrays.stream(incoming.getOutput().split("\u0000")).filter(s -> !s.isEmpty()).toList());
        List<String> colliding = untracked.stream().filter(incomingFiles::contains).toList();
        Checks.isTrue(colliding.isEmpty(),
            () -> new IllegalStateException("主工作区存在与子会话分支冲突的未跟踪文件（" + String.join(", ", colliding) + "），请先清理后再合并"));
    }

    private static List<String> listNonPilotUntracked(Path repoTop) {
        GitExec res = runGit(repoTop, List.of("ls-files", "--others", "--exclude-standard", "-z"));
        if (res.getExitCode() != 0 || res.getOutput().isEmpty()) {
            return List.of();
        }
        return Arrays.stream(res.getOutput().split("\u0000"))
            .filter(p -> !p.isEmpty() && !p.equals(".pilot") && !p.startsWith(".pilot/")).toList();
    }

    private static List<String> buildMergeCommand(Path masterTop, String delegationId, String workerBranch,
        String targetBranch) {
        List<String> cmd = new ArrayList<>();
        if (runGit(masterTop, List.of("config", "--get", "user.name")).getOutput().isBlank()) {
            String fallbackName = resolveFallbackAuthor(masterTop, "%an", System.getProperty("user.name", "local"));
            cmd.addAll(List.of("-c", "user.name=" + fallbackName));
        }
        if (runGit(masterTop, List.of("config", "--get", "user.email")).getOutput().isBlank()) {
            String osUser = System.getProperty("user.name", "local").replaceAll("\\s+", "");
            String fallbackEmail =
                resolveFallbackAuthor(masterTop, "%ae", (osUser.isBlank() ? "local" : osUser) + "@localhost");
            cmd.addAll(List.of("-c", "user.email=" + fallbackEmail));
        }
        cmd.addAll(List.of("merge", "--no-ff", "-m",
            "Merge delegation " + delegationId + " (" + workerBranch + ") into " + targetBranch, "--", workerBranch));
        return cmd;
    }

    private static String resolveFallbackAuthor(Path repoTop, String format, String defaultValue) {
        GitExec head = runGit(repoTop, List.of("log", "-1", "--format=" + format));
        if (head.getExitCode() == 0 && !head.getOutput().isBlank()) {
            return head.getOutput().strip();
        }
        return defaultValue.isBlank() ? "local" : defaultValue.strip();
    }

    private static String summarizeSuccessfulMerge(Path masterTop, String workerBranch, String targetBranch,
        String output) {
        if (output.contains("Already up to date") || output.contains("Already up-to-date")) {
            return "分支 " + workerBranch + " 已全部包含在 " + targetBranch + " 中，无需新增合并提交";
        }
        String shortSha = runGit(masterTop, List.of("rev-parse", "--short", "HEAD")).getOutput().strip();
        GitExec changed = runGit(masterTop, List.of("diff", "--name-only", "-z", "HEAD^1", "HEAD"));
        long count = changed.getExitCode() == 0 && !changed.getOutput().isEmpty()
            ? Arrays.stream(changed.getOutput().split("\u0000")).filter(s -> !s.isEmpty()).count() : 0L;
        return "已将分支 " + workerBranch + " 安全合并至 " + targetBranch + "（提交 " + shortSha + "，变更 " + count + " 个文件）";
    }

    private static List<String> collectUnmergedFiles(Path masterTop) {
        GitExec diff = runGit(masterTop, List.of("diff", "--name-only", "--diff-filter=U", "-z"));
        if (diff.getExitCode() != 0 || diff.getOutput().isEmpty()) {
            return List.of();
        }
        return Arrays.stream(diff.getOutput().split("\u0000")).filter(s -> !s.isEmpty()).distinct().sorted().toList();
    }

    private static void abortMergeCleanly(Path masterTop) {
        GitExec aborted = runGit(masterTop, List.of("merge", "--abort"));
        if (aborted.getExitCode() != 0) {
            log.warn("git merge --abort 返回非零退出码 {}，尝试 git reset --merge 兜底恢复：{}", aborted.getExitCode(),
                aborted.getOutput().strip());
            runGit(masterTop, List.of("reset", "--merge"));
        }
    }

    private static Path normalizeRealPath(Path path) {
        try {
            return path.toAbsolutePath().normalize().toRealPath();
        } catch (IOException e) {
            log.debug("解析路径真实地址失败，回退标准化路径：{}", e.getMessage());
            return path.toAbsolutePath().normalize();
        }
    }

    private static String firstGitError(String output, String fallback) {
        if (output == null || output.isBlank()) {
            return fallback;
        }
        List<String> lines = output.lines().map(String::strip).filter(l -> !l.isEmpty()).limit(3).toList();
        return lines.isEmpty() ? fallback : String.join("；", lines);
    }

    private static GitExec runGit(Path workingDir, List<String> gitArgs) {
        List<String> cmd = new ArrayList<>(gitArgs.size() + 3);
        cmd.add("git");
        cmd.add("-c");
        cmd.add("core.quotePath=false");
        cmd.addAll(gitArgs);
        ProcessBuilder builder = new ProcessBuilder(cmd).directory(workingDir.toFile());
        builder.environment().putAll(GIT_NON_INTERACTIVE_ENV);
        try {
            ProcessSupport.CapturedOutput captured =
                ProcessSupport.captureUtf8(builder, GIT_MERGE_TIMEOUT, GIT_MAX_OUTPUT_BYTES);
            return new GitExec(captured.exitCode(), captured.output());
        } catch (TimeoutException e) {
            return new GitExec(-1, "git 操作超时");
        } catch (IOException e) {
            return new GitExec(-1, DelegationPromptSupport.safeMessage(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new GitExec(-1, "git 操作被中断");
        }
    }

    @Getter
    private static class GitExec {
        private final int exitCode; // 子进程退出码
        private final String output; // 标准输出与错误合并文本

        GitExec(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }
}
