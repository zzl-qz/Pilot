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
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 分支整体 Diff 审阅与远端 PR 协作工具：负责 Git 进程调用、基线分支探测、补丁解析组装、引用安全校验与多平台对比链接构建。
 */
final class BranchGitSupport {

    static final Map<String, String> GIT_ENV = Map.of("GIT_TERMINAL_PROMPT", "0"); // 禁止 Git 弹交互式凭据提示
    static final Map<String, String> GH_ENV = Map.of("GH_PROMPT_DISABLED", "1"); // 禁止 gh CLI 弹交互提示
    static final Duration READ_TIMEOUT = Duration.ofSeconds(20); // 本地只读与 amend 命令超时
    static final Duration NETWORK_TIMEOUT = Duration.ofSeconds(45); // 推送与创建 PR 网络超时

    private static final int MAX_FILES = 200; // 分支差异清单最多展示的文件数
    private static final int MAX_FILE_PATCH_CHARS = 60_000; // 单文件补丁字符上限
    private static final int MAX_TOTAL_PATCH_CHARS = 240_000; // 整份分支补丁总字符上限
    private static final int MAX_OUTPUT_BYTES = 4 * 1024 * 1024; // 子进程输出缓存上限
    private static final Pattern SCP_REMOTE = Pattern.compile("^(?:[^@\\s]+@)?([A-Za-z0-9.-]+):([^\\s]+)$");
    private static final Pattern TRAILING_SLASHES = Pattern.compile("/+$");
    private static final Pattern TRAILING_DOT_GIT = Pattern.compile("\\.git$");

    private BranchGitSupport() {
    }

    static BranchGitOperationsService.BranchDiffReport assembleBranchReport(String branch, String baseRef,
        String mergeBase, int commitCount, Map<String, String> statusMap, Map<String, int[]> stats,
        Map<String, String> patches) {
        List<BranchGitOperationsService.BranchFileDiff> files = new ArrayList<>();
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
            files.add(new BranchGitOperationsService.BranchFileDiff(path, entry.getValue(), stat[0], stat[1], chunk));
        }
        return new BranchGitOperationsService.BranchDiffReport(true, branch, baseRef, mergeBase, commitCount,
            List.copyOf(files), truncated, null);
    }

    static String resolveBaseRef(Path root, String requestedBase) {
        if (requestedBase != null && !requestedBase.isBlank()) {
            String clean = requestedBase.strip();
            validateGitRefToken(clean, "基线分支");
            Checks.isTrue(verifyCommitRef(root, clean), "找不到指定的基线引用：" + clean);
            return clean;
        }
        CommandResult originHead = git(root, "symbolic-ref", "--quiet", "--short", "refs/remotes/origin/HEAD");
        if (originHead.getExitCode() == 0 && !originHead.getOutput().isBlank()
            && verifyCommitRef(root, originHead.getOutput().strip())) {
            return originHead.getOutput().strip();
        }
        for (String candidate : List.of("origin/main", "origin/master", "main", "master")) {
            if (verifyCommitRef(root, candidate)) {
                return candidate;
            }
        }
        return "";
    }

    static String resolvePrBaseBranch(Path root, String requestedBase) {
        String ref = requestedBase.isBlank() ? resolveBaseRef(root, null) : requestedBase;
        if (ref.isBlank()) {
            return "main";
        }
        return ref.startsWith("origin/") ? ref.substring("origin/".length()) : ref;
    }

    static List<BranchGitOperationsService.CommitSummary> loadPendingCommits(Path root, boolean hasUpstream,
        String upstream) {
        CommandResult res = hasUpstream ? git(root, "log", "-n", "20", "--pretty=format:%h%x1f%s", upstream + "..HEAD")
            : git(root, "log", "-n", "20", "--pretty=format:%h%x1f%s", "HEAD", "--not", "--remotes");
        if (res.getExitCode() != 0 || res.getOutput().isBlank()) {
            return List.of();
        }
        return res.getOutput().lines().filter(line -> !line.isBlank()).map(line -> {
            String[] parts = line.split("\u001f", 2);
            return new BranchGitOperationsService.CommitSummary(parts[0], parts.length > 1 ? parts[1] : "");
        }).toList();
    }

    static String resolveRemote(Path root, String branch, String upstream) {
        String configured = configuredBranchRemote(root, branch);
        if (!configured.isEmpty()) return configured;
        if (!upstream.isBlank() && upstream.contains("/")) {
            return upstream.substring(0, upstream.indexOf('/'));
        }
        List<String> remotes =
            git(root, "remote").getOutput().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
        if (remotes.contains("origin")) {
            return "origin";
        }
        return remotes.isEmpty() ? "" : remotes.getFirst();
    }

    private static String configuredBranchRemote(Path root, String branch) {
        if (branch.isBlank() || "HEAD".equals(branch)) return "";
        CommandResult cfg = git(root, "config", "--get", "branch." + branch + ".remote");
        return cfg.getExitCode() == 0 && !cfg.getOutput().isBlank() ? cfg.getOutput().strip() : "";
    }

    /** 校验 Git 引用或远端名称，防止连字符选项注入与非法引用语法。 */
    static void validateGitRefToken(String value, String label) {
        Checks.isTrue(value != null && !value.isEmpty(), label + "不能为空");
        Checks.isTrue(!value.startsWith("-"), label + "不能以 '-' 开头：" + value);
        Checks.isTrue(!value.contains("..") && !value.contains("@{") && !value.endsWith(".lock"),
            label + "包含非法 Git 引用语法：" + value);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c == 0x7f || "~^:?*[\\".indexOf(c) >= 0) {
                throw new IllegalArgumentException(label + "包含非法字符：" + value);
            }
        }
    }

    static Map<String, String> parseNameStatusZ(String output) {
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

    static Map<String, int[]> parseNumstat(String output) {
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

    static Map<String, String> splitPatches(String diffOutput, List<String> paths) {
        Map<String, String> chunks = new LinkedHashMap<>();
        String current = null;
        StringBuilder buf = new StringBuilder();
        for (String line : (diffOutput == null ? "" : diffOutput).split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                flushPatch(chunks, current, buf);
                current = matchPatchPath(line, paths);
            }
            if (current == null) continue;
            buf.append(line).append('\n');
        }
        flushPatch(chunks, current, buf);
        return chunks;
    }

    private static void flushPatch(Map<String, String> chunks, String current, StringBuilder buf) {
        if (current != null) chunks.put(current, buf.toString());
        buf.setLength(0);
    }

    private static String matchPatchPath(String line, List<String> paths) {
        for (String p : paths) {
            if (line.equals("diff --git a/" + p + " b/" + p) || line.endsWith(" b/" + p)) return p;
        }
        return null;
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
        String cleanPath = TRAILING_DOT_GIT.matcher(TRAILING_SLASHES.matcher(path).replaceAll("")).replaceAll("");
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

    static String buildCompareUrl(RemoteWebInfo web, String base, String branch, String title, String body) {
        if (web.getWebBaseUrl().isBlank()) {
            return "";
        }
        String encBase = URLEncoder.encode(base == null ? "" : base, StandardCharsets.UTF_8);
        String encBranch = URLEncoder.encode(branch == null ? "" : branch, StandardCharsets.UTF_8);
        return switch (web.getProvider()) {
            case "github" -> web.getWebBaseUrl() + "/compare/" + encBase + "..." + encBranch + "?expand=1&title="
                + URLEncoder.encode(title, StandardCharsets.UTF_8)
                + (body.isBlank() ? "" : "&body=" + URLEncoder.encode(body, StandardCharsets.UTF_8));
            case "gitlab" -> web.getWebBaseUrl() + "/-/merge_requests/new?merge_request[source_branch]=" + encBranch
                + "&merge_request[target_branch]=" + encBase;
            case "gitee" -> web.getWebBaseUrl() + "/pull/new/" + encBranch + "..." + encBase;
            default -> web.getWebBaseUrl() + "/compare/" + encBase + "..." + encBranch;
        };
    }

    static String currentBranch(Path root) {
        CommandResult sym = git(root, "symbolic-ref", "--quiet", "--short", "HEAD");
        if (sym.getExitCode() == 0 && !sym.getOutput().isBlank()) {
            return sym.getOutput().strip();
        }
        CommandResult rev = git(root, "rev-parse", "--abbrev-ref", "HEAD");
        return rev.getExitCode() == 0 ? rev.getOutput().strip() : "";
    }

    static boolean hasHead(Path root) {
        return git(root, "rev-parse", "--verify", "--quiet", "HEAD").getExitCode() == 0;
    }

    static CommandResult gitDiff(Path root, String mergeBase, String... flags) {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "core.quotePath=false", "diff", "--no-ext-diff"));
        cmd.addAll(List.of(flags));
        cmd.addAll(List.of(mergeBase, "HEAD"));
        return runProcess(root, cmd, GIT_ENV, null, READ_TIMEOUT);
    }

    static CommandResult git(Path root, String... args) {
        List<String> cmd = new ArrayList<>(args.length + 1);
        cmd.add("git");
        cmd.addAll(List.of(args));
        return runProcess(root, cmd, GIT_ENV, null, READ_TIMEOUT);
    }

    static int parseInt(String raw) {
        if (raw == null || raw.isBlank() || "-".equals(raw.strip())) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.strip()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String stripNoise(String text) {
        return text == null || text.isEmpty() ? ""
            : String.join("\n", text.lines().filter(line -> !line.startsWith("warning: ")).toList());
    }

    static String firstUsefulError(String output, String fallback) {
        if (output == null || output.isBlank()) {
            return fallback;
        }
        List<String> lines =
            output.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("warning: ")).limit(4).toList();
        return lines.isEmpty() ? fallback : String.join("；", lines);
    }

    static CommandResult runProcess(Path root, List<String> command, Map<String, String> env, String stdin,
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

    private static boolean verifyCommitRef(Path root, String ref) {
        return git(root, "rev-parse", "--verify", "--quiet", ref + "^{commit}").getExitCode() == 0;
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

    private static String completeLines(String text, int limit) {
        int cut = text.length() <= limit ? text.length() : text.lastIndexOf('\n', Math.max(0, limit - 1)) + 1;
        return cut > 0 ? text.substring(0, cut) : text.substring(0, Math.min(text.length(), limit));
    }

    @Getter
    static class RemoteWebInfo {
        private final String host; // 远端域名
        private final String webBaseUrl; // 仓库 HTTPS 根地址
        private final String provider; // 托管平台标识（github/gitlab/gitee/other/local/none/unknown）

        RemoteWebInfo(String host, String webBaseUrl, String provider) {
            this.host = host;
            this.webBaseUrl = webBaseUrl;
            this.provider = provider;
        }
    }

    @Getter
    static class CommandResult {
        private final int exitCode; // 退出码（超时或启动失败时为 -1）
        private final String output; // 合并后的标准输出与错误输出

        CommandResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }
}
