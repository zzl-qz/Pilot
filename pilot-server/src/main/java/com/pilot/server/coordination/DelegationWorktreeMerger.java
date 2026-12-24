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
 * 把执行会话在独立工作树里提交的改动合进主目录当前所在的分支。
 * 有冲突先记文件名再撤销本次合并，方便主会话判断哪些地方还得手动处理。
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

    /** 合并前核对两边的目录、分支和本地改动，出冲突时把文件清单带回去。 */
    static WorktreeMergeOutcome mergeWorktreeBranch(Path masterWorkspace, Path workerWorkspace, String delegationId) {
        Path masterTop = resolveGitTopLevel(masterWorkspace, "主工作区");
        Path workerTop = resolveGitTopLevel(workerWorkspace, "子会话工作区");
        Checks.isTrue(!workerTop.equals(masterTop), () -> new IllegalArgumentException("子会话工作区与主工作区相同，不是独立 worktree"));

        // 子目录有个 .git 文件还不够，两棵工作树还得指向同一份 Git 仓库。
        Path workerGitFile = workerTop.resolve(".git");
        Checks.isTrue(Files.isRegularFile(workerGitFile, LinkOption.NOFOLLOW_LINKS),
            () -> new IllegalArgumentException("子会话工作区缺少有效的 Git worktree 指针文件"));
        Path masterCommon = resolveGitCommonDir(masterTop);
        Path workerCommon = resolveGitCommonDir(workerTop);
        Checks.isTrue(masterCommon.equals(workerCommon), () -> new IllegalArgumentException("子会话工作区不属于主工作区关联的 Git 仓库"));

        // 从两边各自当前所在的分支确定合并方向，避免把改动合回自己。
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

        // 一旦撤销合并，Git 就不再列出冲突文件了，先把路径记好。
        List<String> conflictFiles = collectUnmergedFiles(masterTop);
        boolean mergeInProgress =
            runGit(masterTop, List.of("rev-parse", "--verify", "-q", "MERGE_HEAD")).getExitCode() == 0;
        // 没有进入合并状态也没有冲突文件时，保留 Git 的原始报错，别误报成冲突。
        if (!mergeInProgress && conflictFiles.isEmpty()) {
            throw new IllegalStateException("合并分支失败：" + firstGitError(mergeRes.getOutput(), "git merge 失败"));
        }
        abortMergeCleanly(masterTop);
        String summary = "合并分支 " + workerBranch + " 至 " + targetBranch + " 存在 " + conflictFiles.size()
            + " 个冲突文件，已自动执行 git merge --abort 恢复主工作区干净状态";
        return new WorktreeMergeOutcome(false, workerBranch, targetBranch, summary, conflictFiles);
    }

    /** 会话可能只打开项目中的子目录，先找出所在仓库的实际根目录。 */
    private static Path resolveGitTopLevel(Path dir, String label) {
        Checks.isTrue(dir != null && Files.isDirectory(dir), () -> new IllegalArgumentException(label + "目录不存在"));
        GitExec res = runGit(dir, List.of("rev-parse", "--show-toplevel"));
        Checks.isTrue(res.getExitCode() == 0 && !res.getOutput().isBlank(),
            () -> new IllegalArgumentException(label + "不是有效的 Git 仓库"));
        return normalizeRealPath(Path.of(res.getOutput().strip()));
    }

    /** Git 可能返回相对路径，按执行命令的目录补全后再比较两个仓库。 */
    private static Path resolveGitCommonDir(Path repoTop) {
        GitExec res = runGit(repoTop, List.of("rev-parse", "--git-common-dir"));
        Checks.isTrue(res.getExitCode() == 0 && !res.getOutput().isBlank(),
            () -> new IllegalArgumentException("无法解析 Git 仓库共享元数据目录"));
        Path raw = Path.of(res.getOutput().strip());
        return normalizeRealPath(raw.isAbsolute() ? raw : repoTop.resolve(raw));
    }

    /** 游离在某次提交上时没有明确的分支可交回，不能直接继续。 */
    private static String requireNamedBranch(Path repoTop, String label) {
        GitExec sym = runGit(repoTop, List.of("symbolic-ref", "--short", "-q", "HEAD"));
        String branch = sym.getExitCode() == 0 ? sym.getOutput().strip() : "";
        Checks.isTrue(
            !branch.isEmpty() && !branch.startsWith("-")
                && runGit(repoTop, List.of("check-ref-format", "--branch", branch)).getExitCode() == 0,
            () -> new IllegalStateException(label + "当前未位于有效具名分支（可能是游离 HEAD），无法合并"));
        return branch;
    }

    /** 分支只能带回已提交的内容，先提醒执行方处理未提交或未跟踪的文件。 */
    private static void ensureWorkerCleanForMerge(Path workerTop) {
        GitExec tracked = runGit(workerTop, List.of("status", "--porcelain", "--untracked-files=no"));
        Checks.isTrue(tracked.getExitCode() == 0 && tracked.getOutput().isBlank(),
            () -> new IllegalStateException("子会话工作树存在未提交改动，请先提交后再合并分支"));
        List<String> untracked = listNonPilotUntracked(workerTop);
        Checks.isTrue(untracked.isEmpty(),
            () -> new IllegalStateException("子会话工作树存在未跟踪文件（" + String.join(", ", untracked) + "），请先提交或清理后再合并"));
    }

    /** 主目录要先结束上次合并并处理已跟踪文件的修改，再检查未跟踪文件会不会被覆盖。 */
    private static void ensureMasterCleanForMerge(Path masterTop, String workerBranch) {
        Checks.isTrue(runGit(masterTop, List.of("rev-parse", "--verify", "-q", "MERGE_HEAD")).getExitCode() != 0,
            () -> new IllegalStateException("主工作区存在未完成的合并操作，请先处理后再合并"));
        GitExec tracked = runGit(masterTop, List.of("status", "--porcelain", "--untracked-files=no"));
        Checks.isTrue(tracked.getExitCode() == 0 && tracked.getOutput().isBlank(),
            () -> new IllegalStateException("主工作区存在未提交改动，请先提交或暂存后再合并子会话分支"));
        // 主目录里未跟踪的文件可能与这次任务无关，不必一概拒绝。
        List<String> untracked = listNonPilotUntracked(masterTop);
        if (untracked.isEmpty()) {
            return;
        }
        // 从共同起点到执行分支列出改过的文件，只要和本地路径撞名就拦住。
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

    /** 排除 Git 已忽略的文件和 Pilot 自己的目录，保留文件名里的空格与换行。 */
    private static List<String> listNonPilotUntracked(Path repoTop) {
        GitExec res = runGit(repoTop, List.of("ls-files", "--others", "--exclude-standard", "-z"));
        if (res.getExitCode() != 0 || res.getOutput().isEmpty()) {
            return List.of();
        }
        return Arrays.stream(res.getOutput().split("\u0000"))
            .filter(p -> !p.isEmpty() && !p.equals(".pilot") && !p.startsWith(".pilot/")).toList();
    }

    /** 组装这一次合并需要的命令，缺少作者信息时不改用户全局配置。 */
    private static List<String> buildMergeCommand(Path masterTop, String delegationId, String workerBranch,
        String targetBranch) {
        List<String> cmd = new ArrayList<>();
        // 缺哪个字段就临时补哪个，优先取最近一次提交里对应的值。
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
        // 保留单独的合并提交并带上委派编号，后续能查到这次改动来自哪个任务。
        cmd.addAll(List.of("merge", "--no-ff", "-m",
            "Merge delegation " + delegationId + " (" + workerBranch + ") into " + targetBranch, "--", workerBranch));
        return cmd;
    }

    /** 没有可参考的提交时才用本机用户信息。 */
    private static String resolveFallbackAuthor(Path repoTop, String format, String defaultValue) {
        GitExec head = runGit(repoTop, List.of("log", "-1", "--format=" + format));
        if (head.getExitCode() == 0 && !head.getOutput().isBlank()) {
            return head.getOutput().strip();
        }
        return defaultValue.isBlank() ? "local" : defaultValue.strip();
    }

    /** 已经包含的分支不用另记提交，否则按主分支合并前后之差统计文件。 */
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

    /** 中止合并后就查不到这些冲突了，先记下所有仍待解决的路径。 */
    private static List<String> collectUnmergedFiles(Path masterTop) {
        GitExec diff = runGit(masterTop, List.of("diff", "--name-only", "--diff-filter=U", "-z"));
        if (diff.getExitCode() != 0 || diff.getOutput().isEmpty()) {
            return List.of();
        }
        return Arrays.stream(diff.getOutput().split("\u0000")).filter(s -> !s.isEmpty()).distinct().sorted().toList();
    }

    /** 优先让 Git 撤销本次合并，失败再尝试按合并前的状态恢复。 */
    private static void abortMergeCleanly(Path masterTop) {
        GitExec aborted = runGit(masterTop, List.of("merge", "--abort"));
        if (aborted.getExitCode() != 0) {
            log.warn("git merge --abort 返回非零退出码 {}，尝试 git reset --merge 兜底恢复：{}", aborted.getExitCode(),
                aborted.getOutput().strip());
            runGit(masterTop, List.of("reset", "--merge"));
        }
    }

    /** 比较仓库归属时尽量消除符号链接和相对路径造成的差异。 */
    private static Path normalizeRealPath(Path path) {
        try {
            return path.toAbsolutePath().normalize().toRealPath();
        } catch (IOException e) {
            log.debug("解析路径真实地址失败，回退标准化路径：{}", e.getMessage());
            return path.toAbsolutePath().normalize();
        }
    }

    /** 把前几行有用的报错留给主会话，避免整段 Git 帮助文字淹没原因。 */
    private static String firstGitError(String output, String fallback) {
        if (output == null || output.isBlank()) {
            return fallback;
        }
        List<String> lines = output.lines().map(String::strip).filter(l -> !l.isEmpty()).limit(3).toList();
        return lines.isEmpty() ? fallback : String.join("；", lines);
    }

    /** 所有 Git 查询和合并都在指定工作树内执行，输出和耗时都有限制。 */
    private static GitExec runGit(Path workingDir, List<String> gitArgs) {
        List<String> cmd = new ArrayList<>(gitArgs.size() + 3);
        cmd.add("git");
        // 让中文文件名直接出现在输出里，后面还要和本地路径比较。
        cmd.add("-c");
        cmd.add("core.quotePath=false");
        cmd.addAll(gitArgs);
        ProcessBuilder builder = new ProcessBuilder(cmd).directory(workingDir.toFile());
        // 后台合并没有交互终端，不能一直等人输入凭据。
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
            // 给调用方一个失败结果，同时保留中断标记。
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
