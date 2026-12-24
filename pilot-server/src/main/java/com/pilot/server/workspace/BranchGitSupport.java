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

    /** 按文件状态清单组装分支差异，补丁放不下时尽量留下文件名和行数。 */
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
            // 二进制文件没有能按行展示的内容。
            chunk = chunk.startsWith("Binary files ") || chunk.contains("\nBinary files ") ? "" : chunk;
            if (chunk.length() > MAX_FILE_PATCH_CHARS) {
                chunk = completeLines(chunk, MAX_FILE_PATCH_CHARS) + "… 该文件 diff 已截断 …\n";
                truncated = true;
            }
            // 单文件没超限，所有文件加起来也可能超限。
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

    /** 手动指定的基线必须能用，没指定时才自动找。 */
    static String resolveBaseRef(Path root, String requestedBase) {
        if (requestedBase != null && !requestedBase.isBlank()) {
            String clean = requestedBase.strip();
            validateGitRefToken(clean, "基线分支");
            Checks.isTrue(verifyCommitRef(root, clean), "找不到指定的基线引用：" + clean);
            return clean;
        }
        // 先尊重远端自己的默认分支，查不到再试常用名字。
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

    /** 发起合并请求需要的是分支名，要去掉本地跟踪引用里的远端前缀。 */
    static String resolvePrBaseBranch(Path root, String requestedBase) {
        String ref = requestedBase.isBlank() ? resolveBaseRef(root, null) : requestedBase;
        if (ref.isBlank()) {
            return "main";
        }
        return ref.startsWith("origin/") ? ref.substring("origin/".length()) : ref;
    }

    /** 最多列出最近 20 条待推提交，新分支按所有远端都没有的提交计算。 */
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

    /** 优先用分支配置的远端，没配置再从上游和已有远端里找。 */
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

    /** 按空字符分隔 Git 的输出，文件名里的空格和换行都要保留。 */
    static Map<String, String> parseNameStatusZ(String output) {
        Map<String, String> result = new LinkedHashMap<>();
        String[] tokens = output == null ? new String[0] : output.split("\u0000", -1);
        for (int i = 0; i < tokens.length; i++) {
            if (tokens[i].isEmpty()) {
                continue;
            }
            String code = tokens[i].substring(0, 1);
            // 重命名和复制会带上两个路径，用新路径和后面的补丁对应。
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

    /** 按最终路径汇总增删行数，重命名时要把缩写的路径还原。 */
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

    /** 把整份 diff 按文件拆开，路径只从前面拿到的文件清单里认。 */
    static Map<String, String> splitPatches(String diffOutput, List<String> paths) {
        Map<String, String> chunks = new LinkedHashMap<>();
        String current = null;
        StringBuilder buf = new StringBuilder();
        for (String line : (diffOutput == null ? "" : diffOutput).split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                // 遇到下一个文件头时，先保存上一个文件积累的内容。
                flushPatch(chunks, current, buf);
                current = matchPatchPath(line, paths);
            }
            if (current == null) continue;
            buf.append(line).append('\n');
        }
        // 最后一个文件后面不会再有文件头，要单独收一次。
        flushPatch(chunks, current, buf);
        return chunks;
    }

    private static void flushPatch(Map<String, String> chunks, String current, StringBuilder buf) {
        if (current != null) chunks.put(current, buf.toString());
        buf.setLength(0);
    }

    /** 文件名本身可能带空格，按已知路径匹配，不能直接按空格拆。 */
    private static String matchPatchPath(String line, List<String> paths) {
        for (String p : paths) {
            if (line.equals("diff --git a/" + p + " b/" + p) || line.endsWith(" b/" + p)) return p;
        }
        return null;
    }

    /** 把克隆地址换成仓库网页地址，供不同平台生成合并请求链接。 */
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
            // 形如 git@主机:仓库 的写法没有协议头，不能按普通网址解析。
            Matcher scp = SCP_REMOTE.matcher(trimmed);
            if (scp.matches()) {
                host = scp.group(1);
                path = "/" + scp.group(2);
            }
        }
        if (host.isBlank() || path.isBlank()) {
            return new RemoteWebInfo("", "", "local");
        }
        // 网页地址不带末尾的 .git，也不用带登录信息。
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

    /** 不同平台在对比链接里放源分支和目标分支的顺序不同。 */
    static String buildCompareUrl(RemoteWebInfo web, String base, String branch, String title, String body) {
        if (web.getWebBaseUrl().isBlank()) {
            return "";
        }
        // 分支名可能带斜杠，要分别编码后再拼到网址里。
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

    /** 先直接读 HEAD 指向的分支，这样刚初始化还没提交的仓库也能取到名字。 */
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

    /** Git 给二进制文件标的增删行数是横杠，展示时按零处理。 */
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

    /** 命令输出里可能混进 Git 的警告，别把它们拼进补丁。 */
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

    /** 在指定仓库内执行命令，把超时、启动失败和用户中断分开返回。 */
    static CommandResult runProcess(Path root, List<String> command, Map<String, String> env, String stdin,
        Duration timeout) {
        ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile());
        builder.environment().putAll(env);
        try {
            // 只有确实要给命令传正文时才写入标准输入，输出大小两种情况都要限制。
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

    /** 重命名路径可能只在大括号里写出变化的部分，前后公共路径也要拼回来。 */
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

    /** 尽量在行尾截断，整行都放不下才按字符截。 */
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
