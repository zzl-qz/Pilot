package com.pilot.server.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.nativebridge.PilotNativeGit;

import lombok.Getter;

/**
 * 工作区变更审阅的底层 Git 进程执行、状态扫描、路径规范化与差异文本裁剪工具。
 */
final class ChangeServiceGitSupport {

    static final int MAX_DIFF_CHARS = 200_000; // 整份工作区/运行 diff 字符上限
    static final int MAX_FILE_DIFF_CHARS = 60_000; // 单个文件 diff 字符上限
    static final String DIFF_TRUNCATED = "… diff 已截断 …"; // 整份 diff 截断后缀
    static final String FILE_DIFF_TRUNCATED = "… 该文件 diff 已截断 …"; // 单文件 diff 截断后缀

    private static final long TIMEOUT_SECONDS = 15; // 单个 git 命令执行超时秒数
    private static final int MAX_OUTPUT_BYTES = 4 * 1024 * 1024; // 单个 git 命令最多保留的字节数
    private static final Pattern WINDOWS_DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:.*"); // Windows 盘符绝对路径

    private ChangeServiceGitSupport() {
    }

    /** Git worktree 和分离的 Git 目录使用 .git 文件。 */
    static boolean hasGitMetadata(Path workspace) {
        Path marker = workspace.resolve(".git");
        if (Files.isDirectory(marker)) {
            return true;
        }
        if (!Files.isRegularFile(marker)) {
            return false;
        }
        try (InputStream input = Files.newInputStream(marker)) {
            return "gitdir: ".equals(new String(input.readNBytes(8), StandardCharsets.US_ASCII));
        } catch (IOException e) {
            return false;
        }
    }

    /** 判断仓库是否已有至少一次提交（存在可解析的 HEAD）。 */
    static boolean hasHead(Path root) {
        var info = PilotNativeGit.repoInfo(root);
        if (info.isPresent() && info.get().gitRepo()) {
            return !info.get().headSha().isBlank();
        }
        return !exec(root, List.of("git", "rev-parse", "--verify", "--quiet", "HEAD")).isBlank();
    }

    /** 把工具给的展示路径收敛成工作区内的相对路径；越界或绝对路径一律拒绝。 */
    static String safeRelative(String raw) {
        if (raw == null) {
            return null;
        }
        // 先统一斜杠，再检查绝对路径和盘符，不能只认当前系统的写法。
        String path = raw.replace('\\', '/').strip();
        while (path.startsWith("./")) {
            path = path.substring(2);
        }
        if (path.isEmpty() || path.startsWith("/") || WINDOWS_DRIVE_PREFIX.matcher(path).matches()) {
            return null;
        }
        // 只拦截单独的上级目录段，文件名中间有两个点没关系。
        for (String part : path.split("/")) {
            if ("..".equals(part)) {
                return null;
            }
        }
        return path;
    }

    /**
     * 扫描整个仓库的 porcelain 状态，供后续按期望路径过滤。
     * 不能把 pathspec 传给 git status，否则重命名检测会被关闭并退化成删除加新增。
     */
    static StatusScan statuses(Path root) {
        StatusScan nativeScan = nativeStatuses(root);
        if (nativeScan != null) return nativeScan;
        String output =
            exec(root, List.of("git", "-c", "core.quotePath=false", "status", "--porcelain=v1", "-z", "-uall"));
        Map<String, String> result = new LinkedHashMap<>();
        List<String> renameSources = new ArrayList<>();
        String[] tokens = output.split("\u0000", -1);
        for (int i = 0; i < tokens.length; i++) {
            String token = tokens[i];
            if (token.length() < 4) continue;
            String raw = token.substring(0, 2).strip();
            result.put(token.substring(3), statusCode(raw));
            if (raw.indexOf('R') < 0 && raw.indexOf('C') < 0) continue;
            // 重命名或复制条目后面紧跟着原路径
            if (i + 1 < tokens.length && !tokens[i + 1].isEmpty()) renameSources.add(tokens[++i]);
        }
        return new StatusScan(result, List.copyOf(renameSources));
    }

    /** 原生结果没列全或可能有改名时，交给 Git 命令再查，免得丢掉旧路径。 */
    private static StatusScan nativeStatuses(Path root) {
        PilotNativeGit.StatusResult res =
            PilotNativeGit.statusPorcelain(root, ChangeService.MAX_FILES * 2, true).orElse(null);
        if (res == null || !res.gitRepo() || res.truncated() || res.possibleRename()) return null;
        Map<String, String> mapped = new LinkedHashMap<>();
        for (PilotNativeGit.StatusEntry entry : res.entries()) {
            mapped.put(entry.path(), statusCode(entry.porcelain().strip()));
        }
        return new StatusScan(mapped, List.of());
    }

    /** 两列 porcelain 状态合并为单字符展示码：冲突 > 重命名 > 新增 > 删除 > 未跟踪 > 修改。 */
    static String statusCode(String raw) {
        if (raw.isEmpty()) {
            return "?";
        }
        // 两列分别表示暂存区和工作区，冲突要优先于单独的新增、删除。
        if (raw.indexOf('U') >= 0 || "AA".equals(raw) || "DD".equals(raw) || "AU".equals(raw) || "UA".equals(raw)
            || "DU".equals(raw) || "UD".equals(raw)) {
            return "U";
        }
        if (raw.indexOf('R') >= 0) {
            return "R";
        }
        if (raw.indexOf('A') >= 0) {
            return "A";
        }
        if (raw.indexOf('D') >= 0) {
            return "D";
        }
        if (raw.indexOf('?') >= 0) {
            return "??";
        }
        return raw.strip();
    }

    /** 追加字面量 pathspec 参数，避免路径中的特殊字符被 Git 当成通配符解释。 */
    static List<String> withPathspec(List<String> command, List<String> paths) {
        List<String> full = new ArrayList<>(command);
        full.add("--");
        for (String path : paths) {
            full.add(":(literal)" + path);
        }
        return full;
    }

    /** 截断时只保留完整的补丁行，避免半行源码被当成可引用的改动。 */
    static String completeDiffLines(String diff, int limit) {
        return diff.length() <= limit ? diff : diff.substring(0, diff.lastIndexOf('\n', limit - 1) + 1);
    }

    /** 去掉 git 输出里与 diff 无关的告警行（例如 Windows 的 LF/CRLF 提示）。 */
    static String stripNoise(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (String line : text.split("\n", -1)) {
            // Git 的换行符警告可能和补丁一起出来，不能当成文件内容。
            if (line.startsWith("warning: ")) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(line);
        }
        return out.toString();
    }

    /** 从 Git 命令输出提取前若干条非告警错误信息；无有效内容时回退至默认提示。 */
    static String firstUsefulError(String output, String fallback) {
        if (output == null || output.isBlank()) {
            return fallback;
        }
        List<String> lines =
            output.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("warning: ")).limit(4).toList();
        return lines.isEmpty() ? fallback : String.join("；", lines);
    }

    static String exec(Path workspace, List<String> command) {
        return run(workspace, command).getOutput();
    }

    /** 限定 Git 命令能跑多久、最多能返回多少内容。 */
    static CommandResult run(Path workspace, List<String> command) {
        ProcessBuilder builder = new ProcessBuilder(command).directory(workspace.toFile());
        try {
            ProcessSupport.CapturedOutput result =
                ProcessSupport.captureUtf8(builder, Duration.ofSeconds(TIMEOUT_SECONDS), MAX_OUTPUT_BYTES);
            return new CommandResult(result.exitCode(), result.output());
        } catch (IOException | TimeoutException e) {
            return new CommandResult(-1, "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandResult(-1, "");
        }
    }

    /** 通过标准输入交给 Git 整段提交说明或补丁，不把正文拼进命令参数。 */
    static CommandResult runWithStdin(Path workspace, List<String> command, String stdinText) {
        ProcessBuilder builder = new ProcessBuilder(command).directory(workspace.toFile());
        try {
            // 统一按 UTF-8 写入，避免中文跟着本机默认编码变化。
            ProcessSupport.CapturedOutput result = ProcessSupport.captureUtf8WithStdin(builder,
                stdinText.getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(TIMEOUT_SECONDS), MAX_OUTPUT_BYTES);
            return new CommandResult(result.exitCode(), result.output());
        } catch (TimeoutException e) {
            return new CommandResult(-1, "Git 命令执行超时");
        } catch (IOException e) {
            return new CommandResult(-1, e.getMessage() == null ? "无法启动 git" : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandResult(-1, "操作被中断");
        }
    }

    @Getter
    static class StatusScan {
        private final Map<String, String> codes; // 相对路径 -> 合并后的状态码
        private final List<String> renameSources; // 重命名或复制条目的旧路径

        StatusScan(Map<String, String> codes, List<String> renameSources) {
            this.codes = codes;
            this.renameSources = renameSources;
        }
    }

    @Getter
    static class CommandResult {
        private final int exitCode; // 超时或启动失败时为 -1
        private final String output; // 合并后的标准输出与错误输出

        CommandResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }
}
