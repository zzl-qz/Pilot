package com.pilot.server.workspace;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;

/**
 * 当前分支整体 Diff 审阅与受显式确认的 Git 进阶写操作（Amend / Push 预检与推送 / Create PR）。
 */
@Component
public class BranchGitOperationsService {

    private static final int MAX_MESSAGE_CHARS = 4_000; // Amend 提交说明最大字符数
    private static final Set<String> PROTECTED_BRANCHES = Set.of("main", "master", "production", "prod", "release");
    private static final Pattern PR_URL = Pattern.compile("https?://\\S+"); // gh CLI 输出中的 PR 链接

    private final Predicate<Path> ghCliProbe; // GitHub CLI 可用性探测钩子

    @Autowired
    public BranchGitOperationsService() {
        this(root -> BranchGitSupport
            .runProcess(root, List.of("gh", "--version"), BranchGitSupport.GH_ENV, null, Duration.ofSeconds(5))
            .getExitCode() == 0);
    }

    BranchGitOperationsService(Predicate<Path> ghCliProbe) {
        this.ghCliProbe = Checks.isNotNull(ghCliProbe, "ghCliProbe 不能为空");
    }

    public record BranchFileDiff(String path, String status, int additions, int deletions, String patch) {
    }

    public record BranchDiffReport(boolean gitRepository, String branch, String baseRef, String mergeBase,
        int commitCount, List<BranchFileDiff> files, boolean truncated, String error) {
    }

    public record CommitSummary(String sha, String subject) {
    }

    public record PushPreview(boolean gitRepository, String branch, String remote, String upstream, int ahead,
        int behind, String headSubject, String headSha, boolean hasUpstream, boolean requiresForce,
        boolean protectedBranch, List<CommitSummary> commits, String error) {
    }

    public record AmendResult(String sha, String subject, String branch) {
    }

    public record PushResult(boolean ok, String remote, String branch, String output) {
    }

    public record CreatePrResult(boolean created, String url, String output, String compareUrl, String fallbackReason,
        String title, String body) {
    }

    public static class AlreadyPushedException extends RuntimeException {
        public AlreadyPushedException(String message) {
            super(message);
        }
    }

    public static class GitCommandFailedException extends RuntimeException {
        public GitCommandFailedException(String message) {
            super(message);
        }
    }

    /** 审阅当前分支相对基线分支（merge-base..HEAD）的完整改动。 */
    public BranchDiffReport inspectBranch(Path workspace, String requestedBase) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeService.hasGitMetadata(root)) {
            return new BranchDiffReport(false, "", "", "", 0, List.of(), false, "当前工作区不是 Git 仓库");
        }
        String branch = BranchGitSupport.currentBranch(root);
        if (!BranchGitSupport.hasHead(root)) {
            return new BranchDiffReport(true, branch, "", "", 0, List.of(), false, "当前仓库尚无提交记录");
        }
        String baseRef = BranchGitSupport.resolveBaseRef(root, requestedBase);
        if (baseRef.isEmpty()) {
            return new BranchDiffReport(true, branch, "", "", 0, List.of(), false, "未检测到基线分支（可显式指定 base 参数）");
        }
        // 从双方最后一个共同提交开始比，别把基线分支后来加的改动算到这里。
        BranchGitSupport.CommandResult mbRes = BranchGitSupport.git(root, "merge-base", baseRef, "HEAD");
        if (mbRes.getExitCode() != 0 || mbRes.getOutput().isBlank()) {
            return new BranchDiffReport(true, branch, baseRef, "", 0, List.of(), false,
                BranchGitSupport.firstUsefulError(mbRes.getOutput(), "无法计算与基线分支的 merge-base"));
        }
        String mergeBase = mbRes.getOutput().strip();
        int commits = BranchGitSupport.parseInt(BranchGitSupport.git(root, "rev-list", "--count", mergeBase + "..HEAD")
            .getOutput());
        // 先取文件清单，没改文件就不用再读整份补丁。
        BranchGitSupport.CommandResult statusRes = BranchGitSupport.gitDiff(root, mergeBase, "--name-status", "-z");
        if (statusRes.getExitCode() != 0) {
            return new BranchDiffReport(true, branch, baseRef, mergeBase, commits, List.of(), false,
                BranchGitSupport.firstUsefulError(statusRes.getOutput(), "读取分支文件改动失败"));
        }
        Map<String, String> statusMap = BranchGitSupport.parseNameStatusZ(statusRes.getOutput());
        if (statusMap.isEmpty()) {
            return new BranchDiffReport(true, branch, baseRef, mergeBase, commits, List.of(), false, null);
        }
        // 统计行数和展示具体改动需要两份输出，最后按文件名对齐。
        Map<String, int[]> stats =
            BranchGitSupport.parseNumstat(BranchGitSupport.gitDiff(root, mergeBase, "--numstat", "--no-color").getOutput());
        String rawDiff =
            BranchGitSupport.stripNoise(BranchGitSupport.gitDiff(root, mergeBase, "--no-color", "--unified=3").getOutput());
        return BranchGitSupport.assembleBranchReport(branch, baseRef, mergeBase, commits, statusMap, stats,
            BranchGitSupport.splitPatches(rawDiff, List.copyOf(statusMap.keySet())));
    }

    /** 生成当前分支的推送预检报告（远端、上游追踪、领先/落后计数与受保护分支提示）。 */
    public PushPreview pushPreview(Path workspace) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeService.hasGitMetadata(root)) {
            return new PushPreview(false, "", "", "", 0, 0, "", "", false, false, false, List.of(), "当前工作区不是 Git 仓库");
        }
        String branch = BranchGitSupport.currentBranch(root);
        boolean head = BranchGitSupport.hasHead(root);
        String headSha = head ? BranchGitSupport.git(root, "rev-parse", "HEAD").getOutput().strip() : "";
        String headSubject =
            head ? BranchGitSupport.git(root, "log", "-1", "--pretty=format:%s", "HEAD").getOutput().strip() : "";
        // 先看当前分支实际跟踪谁，远端和本地分支名不一定一样。
        BranchGitSupport.CommandResult upRes =
            BranchGitSupport.git(root, "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{upstream}");
        boolean hasUpstream = upRes.getExitCode() == 0 && !upRes.getOutput().isBlank();
        String upstream = hasUpstream ? upRes.getOutput().strip() : "";
        String remote = BranchGitSupport.resolveRemote(root, branch, upstream);

        int ahead = 0;
        int behind = 0;
        if (head && hasUpstream) {
            // 左边是上游独有的提交，右边才是本地还没推的。
            String[] parts = BranchGitSupport.git(root, "rev-list", "--left-right", "--count", upstream + "...HEAD")
                .getOutput().strip().split("\\s+");
            if (parts.length >= 2) {
                behind = BranchGitSupport.parseInt(parts[0]);
                ahead = BranchGitSupport.parseInt(parts[1]);
            }
        } else if (head) {
            // 新分支未设置上游，改数所有已知远端都没有的提交。
            ahead = BranchGitSupport.parseInt(
                BranchGitSupport.git(root, "rev-list", "--count", "HEAD", "--not", "--remotes").getOutput());
        }
        List<CommitSummary> commits = head ? BranchGitSupport.loadPendingCommits(root, hasUpstream, upstream) : List.of();
        String lower = branch.toLowerCase(Locale.ROOT);
        boolean isProtected = PROTECTED_BRANCHES.contains(lower) || lower.startsWith("release/");
        return new PushPreview(true, branch, remote, upstream, ahead, behind, headSubject, headSha, hasUpstream,
            hasUpstream && behind > 0, isProtected, commits, null);
    }

    /** 受显式确认的 Amend 操作；已推送提交默认拒绝，需显式开启 allowPushed。 */
    public AmendResult amend(Path workspace, String message, boolean confirmed, boolean allowPushed) {
        Checks.isTrue(confirmed, "修改上次提交必须先勾选显式确认（confirmed=true）");
        Path root = workspace.toAbsolutePath().normalize();
        Checks.isTrue(ChangeService.hasGitMetadata(root), "当前工作区不是 Git 仓库");
        Checks.isTrue(BranchGitSupport.hasHead(root), "当前仓库尚无提交，无法执行 Amend");
        String cleanMessage = message == null ? "" : message.strip();
        Checks.isTrue(cleanMessage.length() <= MAX_MESSAGE_CHARS, "提交说明不能超过 " + MAX_MESSAGE_CHARS + " 个字符");

        // 本地没有领先上游时，修改最近一次提交可能会改写别人已经拉到的历史。
        PushPreview preview = pushPreview(root);
        if (preview.hasUpstream() && preview.ahead() == 0 && !allowPushed) {
            throw new AlreadyPushedException("当前 HEAD 提交已推送至远端分支，直接 Amend 会改写共享历史；如确需改写请勾选允许改写已推送提交");
        }
        // 没填新说明就保留原文，填了则从标准输入读，保留换行。
        BranchGitSupport.CommandResult res = cleanMessage.isEmpty()
            ? BranchGitSupport.git(root, "commit", "--amend", "--no-edit")
            : BranchGitSupport.runProcess(root, List.of("git", "commit", "--amend", "-F", "-"),
                BranchGitSupport.GIT_ENV, cleanMessage + "\n", BranchGitSupport.READ_TIMEOUT);
        if (res.getExitCode() != 0) {
            throw new GitCommandFailedException(
                "Amend 失败：" + BranchGitSupport.firstUsefulError(res.getOutput(), "git commit --amend 失败"));
        }
        return new AmendResult(BranchGitSupport.git(root, "rev-parse", "HEAD").getOutput().strip(),
            BranchGitSupport.git(root, "log", "-1", "--pretty=format:%s", "HEAD").getOutput().strip(),
            BranchGitSupport.currentBranch(root));
    }

    /** 受显式确认的推送操作（强推使用 --force-with-lease 并要求二次确认）。 */
    public PushResult push(Path workspace, String remote, String branch, boolean force, boolean confirmed,
        boolean forceConfirmed) {
        Checks.isTrue(confirmed, "推送前必须勾选显式确认（confirmed=true）");
        Checks.isTrue(!force || forceConfirmed, "启用 --force-with-lease 强推必须完成二次确认（forceConfirmed=true）");
        Path root = workspace.toAbsolutePath().normalize();
        Checks.isTrue(ChangeService.hasGitMetadata(root), "当前工作区不是 Git 仓库");
        Checks.isTrue(BranchGitSupport.hasHead(root), "当前仓库尚无提交，无法推送");

        // 只补用户没指定的目标，明确填了远端和分支时按填写的值推。
        PushPreview preview = pushPreview(root);
        String defaultRemote = preview.remote().isBlank() ? "origin" : preview.remote();
        String targetRemote = remote != null && !remote.isBlank() ? remote.strip() : defaultRemote;
        String targetBranch = branch != null && !branch.isBlank() ? branch.strip() : preview.branch();
        BranchGitSupport.validateGitRefToken(targetRemote, "远端名称");
        Checks.isTrue(!targetBranch.isBlank() && !"HEAD".equals(targetBranch), "当前处于游离 HEAD，请先切换到具名分支后再推送");
        BranchGitSupport.validateGitRefToken(targetBranch, "分支名称");

        List<String> cmd = new ArrayList<>(List.of("git", "push"));
        // 即使允许强推，也要让 Git 核对远端是否又有新提交。
        if (force) {
            cmd.add("--force-with-lease");
        }
        // 第一次推送顺便记住上游，之后就能直接算出领先和落后的数量。
        if (!preview.hasUpstream()) {
            cmd.add("-u");
        }
        cmd.addAll(List.of(targetRemote, targetBranch));
        BranchGitSupport.CommandResult res =
            BranchGitSupport.runProcess(root, cmd, BranchGitSupport.GIT_ENV, null, BranchGitSupport.NETWORK_TIMEOUT);
        return new PushResult(res.getExitCode() == 0, targetRemote, targetBranch, res.getOutput().strip());
    }

    /** 受显式确认的 PR 创建：优先调用 gh CLI，非 GitHub 或缺少 CLI 时优雅降级为浏览器对比链接。 */
    public CreatePrResult createPr(Path workspace, String title, String body, String base, boolean draft,
        boolean confirmed) {
        Checks.isTrue(confirmed, "创建 PR 前必须勾选显式确认（confirmed=true）");
        String cleanTitle = Checks.isNotBlank(title, "PR 标题不能为空");
        String cleanBody = body == null ? "" : body.strip();
        String requestedBase = base == null ? "" : base.strip();
        if (!requestedBase.isEmpty()) {
            BranchGitSupport.validateGitRefToken(requestedBase, "基线分支");
        }
        Path root = workspace.toAbsolutePath().normalize();
        Checks.isTrue(ChangeService.hasGitMetadata(root), "当前工作区不是 Git 仓库");
        String branch = BranchGitSupport.currentBranch(root);
        Checks.isTrue(!branch.isBlank() && !"HEAD".equals(branch), "当前处于游离 HEAD，无法创建 PR");

        // 先从实际远端地址判断代码托管在哪个平台。
        PushPreview preview = pushPreview(root);
        String targetBase = BranchGitSupport.resolvePrBaseBranch(root, requestedBase);
        String remoteUrl = BranchGitSupport
            .git(root, "remote", "get-url", preview.remote().isBlank() ? "origin" : preview.remote()).getOutput()
            .strip();
        BranchGitSupport.RemoteWebInfo web = BranchGitSupport.parseRemoteWeb(remoteUrl);
        // 先备好网页对比链接，平台不支持或没装 gh 时，用户还能接着手动创建。
        String compareUrl = BranchGitSupport.buildCompareUrl(web, targetBase, branch, cleanTitle, cleanBody);
        if (!"github".equals(web.getProvider())) {
            String target = web.getHost().isEmpty() ? remoteUrl : web.getHost();
            String reason =
                remoteUrl.isBlank() ? "未配置远端仓库，无法自动创建 PR" : "当前远端（" + target + "）非 GitHub 仓库，请通过浏览器对比链接创建合并请求";
            return new CreatePrResult(false, null, "", compareUrl, reason, cleanTitle, cleanBody);
        }
        if (!ghCliProbe.test(root)) {
            return new CreatePrResult(false, null, "", compareUrl, "未检测到 GitHub CLI (gh)，请点击下方浏览器对比链接创建 Pull Request",
                cleanTitle, cleanBody);
        }
        // 命令行创建只走 GitHub，标题和正文分别作为独立参数传入。
        List<String> cmd = new ArrayList<>(List.of("gh", "pr", "create", "--title", cleanTitle, "--body", cleanBody));
        if (!targetBase.isBlank()) {
            cmd.addAll(List.of("--base", targetBase));
        }
        if (draft) {
            cmd.add("--draft");
        }
        BranchGitSupport.CommandResult res =
            BranchGitSupport.runProcess(root, cmd, BranchGitSupport.GH_ENV, null, BranchGitSupport.NETWORK_TIMEOUT);
        String out = res.getOutput().strip();
        if (res.getExitCode() == 0) {
            // 优先给出新建请求的地址，输出里没找到链接时仍可打开对比页。
            Matcher matcher = PR_URL.matcher(out);
            return new CreatePrResult(true, matcher.find() ? matcher.group() : compareUrl, out, compareUrl, null,
                cleanTitle, cleanBody);
        }
        return new CreatePrResult(false, null, out, compareUrl, BranchGitSupport.firstUsefulError(out, "gh pr create 执行失败"),
            cleanTitle, cleanBody);
    }

    static void validateGitRefToken(String value, String label) {
        BranchGitSupport.validateGitRefToken(value, label);
    }
}
