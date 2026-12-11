package com.pilot.server.workspace;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.kit.util.Checks;

/** 当前分支整体 Diff 审阅与受显式确认的 Git 进阶写操作（Amend / Push 预检与推送 / Create PR）。 */
@Component
public class BranchGitOperationsService {
    private static final int MAX_FILES = 200;
    private static final int MAX_FILE_PATCH_CHARS = 60_000;
    private static final int MAX_TOTAL_PATCH_CHARS = 240_000;
    private static final int MAX_OUTPUT_BYTES = 4 * 1024 * 1024;
    private static final int MAX_MESSAGE_CHARS = 4_000;
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration NETWORK_TIMEOUT = Duration.ofSeconds(45);
    private static final Map<String, String> GIT_ENV = Map.of("GIT_TERMINAL_PROMPT", "0");
    private static final Map<String, String> GH_ENV = Map.of("GH_PROMPT_DISABLED", "1");
    private static final Set<String> PROTECTED_BRANCHES = Set.of("main", "master", "production", "prod", "release");
    private static final Pattern SCP_REMOTE = Pattern.compile("^(?:[^@\\s]+@)?([A-Za-z0-9.-]+):([^\\s]+)$");
    private static final Pattern PR_URL = Pattern.compile("https?://\\S+");

    private final Predicate<Path> ghCliProbe;

    @Autowired
    public BranchGitOperationsService() {
        this(root -> runProcess(root, List.of("gh", "--version"), GH_ENV, null, Duration.ofSeconds(5)).exitCode() == 0);
    }

    BranchGitOperationsService(Predicate<Path> ghCliProbe) {
        this.ghCliProbe = ghCliProbe;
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

    public static final class AlreadyPushedException extends RuntimeException {
        public AlreadyPushedException(String message) {
            super(message);
        }
    }

    public static final class GitCommandFailedException extends RuntimeException {
        public GitCommandFailedException(String message) {
            super(message);
        }
    }

    public BranchDiffReport inspectBranch(Path workspace, String requestedBase) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeService.hasGitMetadata(root)) {
            return new BranchDiffReport(false, "", "", "", 0, List.of(), false, "当前工作区不是 Git 仓库");
        }
        String branch = currentBranch(root);
        if (!hasHead(root)) {
            return new BranchDiffReport(true, branch, "", "", 0, List.of(), false, "当前仓库尚无提交记录");
        }
        String baseRef = resolveBaseRef(root, requestedBase);
        if (baseRef.isEmpty()) {
            return new BranchDiffReport(true, branch, "", "", 0, List.of(), false, "未检测到基线分支（可显式指定 base 参数）");
        }
        CommandResult mbRes = git(root, "merge-base", baseRef, "HEAD");
        if (mbRes.exitCode() != 0 || mbRes.output().isBlank()) {
            return new BranchDiffReport(true, branch, baseRef, "", 0, List.of(), false,
                firstUsefulError(mbRes.output(), "无法计算与基线分支的 merge-base"));
        }
        String mergeBase = mbRes.output().strip();
        int commits = parseInt(git(root, "rev-list", "--count", mergeBase + "..HEAD").output());
        CommandResult statusRes = gitDiff(root, mergeBase, "--name-status", "-z");
        if (statusRes.exitCode() != 0) {
            return new BranchDiffReport(true, branch, baseRef, mergeBase, commits, List.of(), false,
                firstUsefulError(statusRes.output(), "读取分支文件改动失败"));
        }
        Map<String, String> statusMap = parseNameStatusZ(statusRes.output());
        if (statusMap.isEmpty()) {
            return new BranchDiffReport(true, branch, baseRef, mergeBase, commits, List.of(), false, null);
        }
        Map<String, int[]> stats = parseNumstat(gitDiff(root, mergeBase, "--numstat", "--no-color").output());
        String rawDiff = stripNoise(gitDiff(root, mergeBase, "--no-color", "--unified=3").output());
        return assembleBranchReport(branch, baseRef, mergeBase, commits, statusMap, stats,
            splitPatches(rawDiff, List.copyOf(statusMap.keySet())));
    }

    private BranchDiffReport assembleBranchReport(String branch, String baseRef, String mergeBase, int commitCount,
        Map<String, String> statusMap, Map<String, int[]> stats, Map<String, String> patches) {
        List<BranchFileDiff> files = new ArrayList<>();
        boolean truncated = false;
        int remaining = MAX_TOTAL_PATCH_CHARS;
        for (Map.Entry<String, String> entry : statusMap.entrySet()) {
            if (files.size() >= MAX_FILES) {
                truncated = true;
                break;
            }
            String path = entry.getKey();
            int[] stat = stats.getOrDefault(path, new int[] {0, 0});
            String chunk = patches.getOrDefault(path, "");
            chunk = chunk.startsWith("Binary files ") || chunk.contains("\nBinary files ") ? "" : chunk;
            if (chunk.length() > MAX_FILE_PATCH_CHARS) {
                chunk = completeLines(chunk, MAX_FILE_PATCH_CHARS) + "… 该文件 diff 已截断 …\n";
                truncated = true;
            }
            if (chunk.length() > remaining) {
                chunk = remaining > 0 ? completeLines(chunk, remaining) + "… diff 已截断 …\n" : "";
                remaining = 0;
                truncated = true;
            } else {
                remaining -= chunk.length();
            }
            files.add(new BranchFileDiff(path, entry.getValue(), stat[0], stat[1], chunk));
        }
        return new BranchDiffReport(true, branch, baseRef, mergeBase, commitCount, List.copyOf(files), truncated, null);
    }

    public PushPreview pushPreview(Path workspace) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeService.hasGitMetadata(root)) {
            return new PushPreview(false, "", "", "", 0, 0, "", "", false, false, false, List.of(), "当前工作区不是 Git 仓库");
        }
        String branch = currentBranch(root);
        boolean head = hasHead(root);
        String headSha = head ? git(root, "rev-parse", "HEAD").output().strip() : "";
        String headSubject = head ? git(root, "log", "-1", "--pretty=format:%s", "HEAD").output().strip() : "";
        CommandResult upRes = git(root, "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{upstream}");
        boolean hasUpstream = upRes.exitCode() == 0 && !upRes.output().isBlank();
        String upstream = hasUpstream ? upRes.output().strip() : "";
        String remote = resolveRemote(root, branch, upstream);
        int ahead = 0;
        int behind = 0;
        if (head && hasUpstream) {
            String[] parts =
                git(root, "rev-list", "--left-right", "--count", upstream + "...HEAD").output().strip().split("\\s+");
            if (parts.length >= 2) {
                behind = parseInt(parts[0]);
                ahead = parseInt(parts[1]);
            }
        } else if (head) {
            ahead = parseInt(git(root, "rev-list", "--count", "HEAD", "--not", "--remotes").output());
        }
        List<CommitSummary> commits = head ? loadPendingCommits(root, hasUpstream, upstream) : List.of();
        String lower = branch.toLowerCase(Locale.ROOT);
        boolean isProtected = PROTECTED_BRANCHES.contains(lower) || lower.startsWith("release/");
        return new PushPreview(true, branch, remote, upstream, ahead, behind, headSubject, headSha, hasUpstream,
            hasUpstream && behind > 0, isProtected, commits, null);
    }

    public AmendResult amend(Path workspace, String message, boolean confirmed, boolean allowPushed) {
        Checks.isTrue(confirmed, () -> new IllegalArgumentException("修改上次提交必须先勾选显式确认（confirmed=true）"));
        Path root = workspace.toAbsolutePath().normalize();
        Checks.isTrue(ChangeService.hasGitMetadata(root), () -> new IllegalArgumentException("当前工作区不是 Git 仓库"));
        Checks.isTrue(hasHead(root), () -> new IllegalArgumentException("当前仓库尚无提交，无法执行 Amend"));
        String cleanMessage = message == null ? "" : message.strip();
        Checks.isTrue(cleanMessage.length() <= MAX_MESSAGE_CHARS,
            () -> new IllegalArgumentException("提交说明不能超过 " + MAX_MESSAGE_CHARS + " 个字符"));
        PushPreview preview = pushPreview(root);
        if (preview.hasUpstream() && preview.ahead() == 0 && !allowPushed) {
            throw new AlreadyPushedException("当前 HEAD 提交已推送至远端分支，直接 Amend 会改写共享历史；如确需改写请勾选允许改写已推送提交");
        }
        CommandResult res = cleanMessage.isEmpty() ? git(root, "commit", "--amend", "--no-edit") : runProcess(root,
            List.of("git", "commit", "--amend", "-F", "-"), GIT_ENV, cleanMessage + "\n", READ_TIMEOUT);
        if (res.exitCode() != 0) {
            throw new GitCommandFailedException("Amend 失败：" + firstUsefulError(res.output(), "git commit --amend 失败"));
        }
        return new AmendResult(git(root, "rev-parse", "HEAD").output().strip(),
            git(root, "log", "-1", "--pretty=format:%s", "HEAD").output().strip(), currentBranch(root));
    }

    public PushResult push(Path workspace, String remote, String branch, boolean force, boolean confirmed,
        boolean forceConfirmed) {
        Checks.isTrue(confirmed, () -> new IllegalArgumentException("推送前必须勾选显式确认（confirmed=true）"));
        Checks.isTrue(!force || forceConfirmed,
            () -> new IllegalArgumentException("启用 --force-with-lease 强推必须完成二次确认（forceConfirmed=true）"));
        Path root = workspace.toAbsolutePath().normalize();
        Checks.isTrue(ChangeService.hasGitMetadata(root), () -> new IllegalArgumentException("当前工作区不是 Git 仓库"));
        Checks.isTrue(hasHead(root), () -> new IllegalArgumentException("当前仓库尚无提交，无法推送"));
        PushPreview preview = pushPreview(root);
        String defaultRemote = preview.remote().isBlank() ? "origin" : preview.remote();
        String targetRemote = remote != null && !remote.isBlank() ? remote.strip() : defaultRemote;
        String targetBranch = branch != null && !branch.isBlank() ? branch.strip() : preview.branch();
        validateGitRefToken(targetRemote, "远端名称");
        Checks.isTrue(!targetBranch.isBlank() && !"HEAD".equals(targetBranch),
            () -> new IllegalArgumentException("当前处于游离 HEAD，请先切换到具名分支后再推送"));
        validateGitRefToken(targetBranch, "分支名称");
        List<String> cmd = new ArrayList<>(List.of("git", "push"));
        if (force) {
            cmd.add("--force-with-lease");
        }
        if (!preview.hasUpstream()) {
            cmd.add("-u");
        }
        cmd.addAll(List.of(targetRemote, targetBranch));
        CommandResult res = runProcess(root, cmd, GIT_ENV, null, NETWORK_TIMEOUT);
        return new PushResult(res.exitCode() == 0, targetRemote, targetBranch, res.output().strip());
    }

    public CreatePrResult createPr(Path workspace, String title, String body, String base, boolean draft,
        boolean confirmed) {
        Checks.isTrue(confirmed, () -> new IllegalArgumentException("创建 PR 前必须勾选显式确认（confirmed=true）"));
        String cleanTitle = Checks.isNotBlank(title, () -> new IllegalArgumentException("PR 标题不能为空"));
        String cleanBody = body == null ? "" : body.strip();
        String requestedBase = base == null ? "" : base.strip();
        if (!requestedBase.isEmpty()) {
            validateGitRefToken(requestedBase, "基线分支");
        }
        Path root = workspace.toAbsolutePath().normalize();
        Checks.isTrue(ChangeService.hasGitMetadata(root), () -> new IllegalArgumentException("当前工作区不是 Git 仓库"));
        String branch = currentBranch(root);
        Checks.isTrue(!branch.isBlank() && !"HEAD".equals(branch),
            () -> new IllegalArgumentException("当前处于游离 HEAD，无法创建 PR"));
        PushPreview preview = pushPreview(root);
        String targetBase = resolvePrBaseBranch(root, requestedBase);
        String remoteUrl =
            git(root, "remote", "get-url", preview.remote().isBlank() ? "origin" : preview.remote()).output().strip();
        RemoteWebInfo web = parseRemoteWeb(remoteUrl);
        String compareUrl = buildCompareUrl(web, targetBase, branch, cleanTitle, cleanBody);
        if (!"github".equals(web.provider())) {
            String target = web.host().isEmpty() ? remoteUrl : web.host();
            String reason =
                remoteUrl.isBlank() ? "未配置远端仓库，无法自动创建 PR" : "当前远端（" + target + "）非 GitHub 仓库，请通过浏览器对比链接创建合并请求";
            return new CreatePrResult(false, null, "", compareUrl, reason, cleanTitle, cleanBody);
        }
        if (!ghCliProbe.test(root)) {
            return new CreatePrResult(false, null, "", compareUrl, "未检测到 GitHub CLI (gh)，请点击下方浏览器对比链接创建 Pull Request",
                cleanTitle, cleanBody);
        }
        List<String> cmd = new ArrayList<>(List.of("gh", "pr", "create", "--title", cleanTitle, "--body", cleanBody));
        if (!targetBase.isBlank()) {
            cmd.addAll(List.of("--base", targetBase));
        }
        if (draft) {
            cmd.add("--draft");
        }
        CommandResult res = runProcess(root, cmd, GH_ENV, null, NETWORK_TIMEOUT);
        String out = res.output().strip();
        if (res.exitCode() == 0) {
            Matcher m = PR_URL.matcher(out);
            return new CreatePrResult(true, m.find() ? m.group() : compareUrl, out, compareUrl, null, cleanTitle,
                cleanBody);
        }
        return new CreatePrResult(false, null, out, compareUrl, firstUsefulError(out, "gh pr create 执行失败"), cleanTitle,
            cleanBody);
    }

    private String resolveBaseRef(Path root, String requestedBase) {
        if (requestedBase != null && !requestedBase.isBlank()) {
            String clean = requestedBase.strip();
            validateGitRefToken(clean, "基线分支");
            Checks.isTrue(verifyCommitRef(root, clean), () -> new IllegalArgumentException("找不到指定的基线引用：" + clean));
            return clean;
        }
        CommandResult originHead = git(root, "symbolic-ref", "--quiet", "--short", "refs/remotes/origin/HEAD");
        if (originHead.exitCode() == 0 && !originHead.output().isBlank()
            && verifyCommitRef(root, originHead.output().strip())) {
            return originHead.output().strip();
        }
        for (String candidate : List.of("origin/main", "origin/master", "main", "master")) {
            if (verifyCommitRef(root, candidate)) {
                return candidate;
            }
        }
        return "";
    }

    private String resolvePrBaseBranch(Path root, String requestedBase) {
        String ref = requestedBase.isBlank() ? resolveBaseRef(root, null) : requestedBase;
        if (ref.isBlank()) {
            return "main";
        }
        return ref.startsWith("origin/") ? ref.substring("origin/".length()) : ref;
    }

    private boolean verifyCommitRef(Path root, String ref) {
        return git(root, "rev-parse", "--verify", "--quiet", ref + "^{commit}").exitCode() == 0;
    }

    private List<CommitSummary> loadPendingCommits(Path root, boolean hasUpstream, String upstream) {
        CommandResult res = hasUpstream ? git(root, "log", "-n", "20", "--pretty=format:%h%x1f%s", upstream + "..HEAD")
            : git(root, "log", "-n", "20", "--pretty=format:%h%x1f%s", "HEAD", "--not", "--remotes");
        if (res.exitCode() != 0 || res.output().isBlank()) {
            return List.of();
        }
        return res.output().lines().filter(l -> !l.isBlank()).map(line -> {
            String[] parts = line.split("\u001f", 2);
            return new CommitSummary(parts[0], parts.length > 1 ? parts[1] : "");
        }).toList();
    }

    private String resolveRemote(Path root, String branch, String upstream) {
        if (!branch.isBlank() && !"HEAD".equals(branch)) {
            CommandResult cfg = git(root, "config", "--get", "branch." + branch + ".remote");
            if (cfg.exitCode() == 0 && !cfg.output().isBlank()) {
                return cfg.output().strip();
            }
        }
        if (!upstream.isBlank() && upstream.contains("/")) {
            return upstream.substring(0, upstream.indexOf('/'));
        }
        List<String> remotes =
            git(root, "remote").output().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
        if (remotes.contains("origin")) {
            return "origin";
        }
        return remotes.isEmpty() ? "" : remotes.getFirst();
    }

    static void validateGitRefToken(String value, String label) {
        Checks.isTrue(value != null && !value.isEmpty(), () -> new IllegalArgumentException(label + "不能为空"));
        Checks.isTrue(!value.startsWith("-"), () -> new IllegalArgumentException(label + "不能以 '-' 开头：" + value));
        Checks.isTrue(!value.contains("..") && !value.contains("@{") && !value.endsWith(".lock"),
            () -> new IllegalArgumentException(label + "包含非法 Git 引用语法：" + value));
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c == 0x7f || "~^:?*[\\".indexOf(c) >= 0) {
                throw new IllegalArgumentException(label + "包含非法字符：" + value);
            }
        }
    }

    private static Map<String, String> parseNameStatusZ(String output) {
        Map<String, String> result = new LinkedHashMap<>();
        String[] tokens = output == null ? new String[0] : output.split("\u0000", -1);
        for (int i = 0; i < tokens.length; i++) {
            if (tokens[i].isEmpty()) {
                continue;
            }
            String code = tokens[i].substring(0, 1);
            if (("R".equals(code) || "C".equals(code)) && i + 2 < tokens.length) {
                result.put(tokens[i + 2], code);
                i += 2;
            } else if (i + 1 < tokens.length) {
                result.put(tokens[i + 1], code);
                i += 1;
            }
        }
        return result;
    }

    private static Map<String, int[]> parseNumstat(String output) {
        Map<String, int[]> result = new LinkedHashMap<>();
        if (output == null || output.isBlank()) {
            return result;
        }
        for (String line : output.lines().toList()) {
            String[] parts = line.split("\t", 3);
            if (parts.length == 3 && !parts[2].isBlank()) {
                result.put(renameDestination(parts[2].strip()), new int[] {parseInt(parts[0]), parseInt(parts[1])});
            }
        }
        return result;
    }

    private static String renameDestination(String path) {
        int arrow = path.indexOf(" => ");
        if (arrow < 0) {
            return path;
        }
        int open = path.indexOf('{');
        int close = path.lastIndexOf('}');
        if (open >= 0 && close > arrow) {
            String inner = path.substring(open + 1, close);
            int idx = inner.indexOf(" => ");
            return path.substring(0, open) + (idx < 0 ? inner : inner.substring(idx + 4)) + path.substring(close + 1);
        }
        return path.substring(arrow + 4);
    }

    private static Map<String, String> splitPatches(String diffOutput, List<String> paths) {
        Map<String, String> chunks = new LinkedHashMap<>();
        String current = null;
        StringBuilder buf = new StringBuilder();
        for (String line : (diffOutput == null ? "" : diffOutput).split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                if (current != null) {
                    chunks.put(current, buf.toString());
                }
                current =
                    paths.stream().filter(p -> line.equals("diff --git a/" + p + " b/" + p) || line.endsWith(" b/" + p))
                        .findFirst().orElse(null);
                buf.setLength(0);
            }
            if (current != null) {
                buf.append(line).append('\n');
            }
        }
        if (current != null) {
            chunks.put(current, buf.toString());
        }
        return chunks;
    }

    private record RemoteWebInfo(String host, String webBaseUrl, String provider) {
    }

    static RemoteWebInfo parseRemoteWeb(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return new RemoteWebInfo("", "", "none");
        }
        String trimmed = rawUrl.strip();
        String host = "";
        String path = "";
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("ssh://")) {
            try {
                URI uri = URI.create(trimmed);
                host = uri.getHost() == null ? "" : uri.getHost();
                path = uri.getPath() == null ? "" : uri.getPath();
            } catch (IllegalArgumentException ignored) {
                return new RemoteWebInfo("", "", "unknown");
            }
        } else {
            Matcher scp = SCP_REMOTE.matcher(trimmed);
            if (scp.matches()) {
                host = scp.group(1);
                path = "/" + scp.group(2);
            }
        }
        if (host.isBlank() || path.isBlank()) {
            return new RemoteWebInfo("", "", "local");
        }
        String cleanPath = path.replaceAll("/+$", "").replaceAll("\\.git$", "");
        String lowerHost = host.toLowerCase(Locale.ROOT);
        String provider = "other";
        if ("github.com".equals(lowerHost)) {
            provider = "github";
        } else if ("gitee.com".equals(lowerHost)) {
            provider = "gitee";
        } else if (lowerHost.contains("gitlab")) {
            provider = "gitlab";
        }
        return new RemoteWebInfo(host, "https://" + host + cleanPath, provider);
    }

    private static String buildCompareUrl(RemoteWebInfo web, String base, String branch, String title, String body) {
        if (web.webBaseUrl().isBlank()) {
            return "";
        }
        String encBase = URLEncoder.encode(base == null ? "" : base, StandardCharsets.UTF_8);
        String encBranch = URLEncoder.encode(branch == null ? "" : branch, StandardCharsets.UTF_8);
        return switch (web.provider()) {
            case "github" -> web.webBaseUrl() + "/compare/" + encBase + "..." + encBranch + "?expand=1&title="
                + URLEncoder.encode(title, StandardCharsets.UTF_8)
                + (body.isBlank() ? "" : "&body=" + URLEncoder.encode(body, StandardCharsets.UTF_8));
            case "gitlab" -> web.webBaseUrl() + "/-/merge_requests/new?merge_request[source_branch]=" + encBranch
                + "&merge_request[target_branch]=" + encBase;
            case "gitee" -> web.webBaseUrl() + "/pull/new/" + encBranch + "..." + encBase;
            default -> web.webBaseUrl() + "/compare/" + encBase + "..." + encBranch;
        };
    }

    private String currentBranch(Path root) {
        CommandResult sym = git(root, "symbolic-ref", "--quiet", "--short", "HEAD");
        if (sym.exitCode() == 0 && !sym.output().isBlank()) {
            return sym.output().strip();
        }
        CommandResult rev = git(root, "rev-parse", "--abbrev-ref", "HEAD");
        return rev.exitCode() == 0 ? rev.output().strip() : "";
    }

    private boolean hasHead(Path root) {
        return git(root, "rev-parse", "--verify", "--quiet", "HEAD").exitCode() == 0;
    }

    private CommandResult gitDiff(Path root, String mergeBase, String... flags) {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "core.quotePath=false", "diff", "--no-ext-diff"));
        cmd.addAll(List.of(flags));
        cmd.addAll(List.of(mergeBase, "HEAD"));
        return runProcess(root, cmd, GIT_ENV, null, READ_TIMEOUT);
    }

    private CommandResult git(Path root, String... args) {
        List<String> cmd = new ArrayList<>(args.length + 1);
        cmd.add("git");
        cmd.addAll(List.of(args));
        return runProcess(root, cmd, GIT_ENV, null, READ_TIMEOUT);
    }

    private static int parseInt(String raw) {
        if (raw == null || raw.isBlank() || "-".equals(raw.strip())) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.strip()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String completeLines(String text, int limit) {
        int cut = text.length() <= limit ? text.length() : text.lastIndexOf('\n', Math.max(0, limit - 1)) + 1;
        return cut > 0 ? text.substring(0, cut) : text.substring(0, Math.min(text.length(), limit));
    }

    private static String stripNoise(String text) {
        return text == null || text.isEmpty() ? ""
            : String.join("\n", text.lines().filter(line -> !line.startsWith("warning: ")).toList());
    }

    private static String firstUsefulError(String output, String fallback) {
        if (output == null || output.isBlank()) {
            return fallback;
        }
        List<String> lines =
            output.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("warning: ")).limit(4).toList();
        return lines.isEmpty() ? fallback : String.join("；", lines);
    }

    private record CommandResult(int exitCode, String output) {
    }

    private static CommandResult runProcess(Path root, List<String> command, Map<String, String> env, String stdin,
        Duration timeout) {
        ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile());
        builder.environment().putAll(env);
        try {
            ProcessSupport.CapturedOutput captured =
                stdin == null ? ProcessSupport.captureUtf8(builder, timeout, MAX_OUTPUT_BYTES) : ProcessSupport
                    .captureUtf8WithStdin(builder, stdin.getBytes(StandardCharsets.UTF_8), timeout, MAX_OUTPUT_BYTES);
            return new CommandResult(captured.exitCode(), captured.output());
        } catch (TimeoutException e) {
            return new CommandResult(-1, "命令执行超时");
        } catch (IOException e) {
            return new CommandResult(-1, e.getMessage() == null ? "无法启动命令" : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandResult(-1, "操作被中断");
        }
    }
}
