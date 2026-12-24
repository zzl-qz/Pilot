package com.pilot.core.tool.git;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.tool.Availability;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * 跨平台 Git 工具公共执行、仓库探测与受限路径校验辅助
 */
final class GitReadSupport {

    static final int MAX_BYTES = 256 * 1024; // 单次 git 输出捕获字节上限（256 KiB）

    private static final Duration TIMEOUT = Duration.ofSeconds(15); // 单次 git 命令执行超时

    private GitReadSupport() {
    }

    static Availability availability(PathValidator paths) {
        return isInsideGitRepo(paths.root()) ? Availability.ready() : Availability.unavailable("当前工作区不是 Git 仓库");
    }

    static String repositoryError(PathValidator paths) {
        return isInsideGitRepo(paths.root()) ? null : "ERROR: 当前工作区不是 Git 仓库";
    }

    // 沿父目录向上找非软链 .git 标识（兼容主仓 .git 目录和 worktree 的 .git 指针文件）
    static boolean isInsideGitRepo(Path start) {
        for (Path dir = start.toAbsolutePath().normalize(); dir != null; dir = dir.getParent()) {
            Path dotGit = dir.resolve(".git");
            if (!Files.isSymbolicLink(dotGit) && Files.exists(dotGit, LinkOption.NOFOLLOW_LINKS)) {
                return true;
            }
        }
        return false;
    }

    // 把工作区内相对路径归一化成 git 字面 pathspec（:(literal)...），防通配符误展开
    static String resolvePathspec(PathValidator paths, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        Path resolved = paths.resolve(rawPath);
        String relative = paths.display(resolved).replace('\\', '/');
        if (relative.isEmpty() || ".".equals(relative)) {
            return null;
        }
        return ":(literal)" + relative;
    }

    // 带 AgentScope 权限边界校验的 pathspec 解析：子代理路径受限时必须给出允许范围内的具体路径
    static String resolveScopedPathspec(PathValidator paths, AgentScope scope, String rawPath) {
        if (scope == null) {
            return resolvePathspec(paths, rawPath);
        }

        // 受限子代理禁止空 path 或 "." 扫全仓，只能查询白名单范围内的具体子路径
        boolean restricted = !scope.allowFiles().isEmpty() || !scope.denyFiles().isEmpty();
        if (rawPath == null || rawPath.isBlank()) {
            Checks.isTrue(!restricted, "AgentScope 路径受限时必须指定 path");
            return null;
        }
        Path resolved = paths.resolve(rawPath);
        String relative = paths.display(resolved).replace('\\', '/');
        if (relative.isEmpty() || ".".equals(relative)) {
            Checks.isTrue(!restricted, "AgentScope 路径受限时必须指定具体的允许路径");
            return null;
        }
        Checks.isTrue(scope.allowsPath(relative), "路径不在 AgentScope 允许范围内");
        return ":(literal)" + relative;
    }

    /**
     * 统一处理仓库校验、受限路径解析、附加 pathspec、执行 git 与标准失败格式化
     */
    static String runScoped(PathValidator paths, AgentScope scope, String rawPath, String commandLabel,
                            List<String> baseCommand, Function<RunResult, String> formatter) {
        // 先核对工作区在 Git 仓库内并解析安全 pathspec
        String repositoryError = repositoryError(paths);
        if (repositoryError != null) {
            return repositoryError;
        }
        String pathspec;
        try {
            pathspec = resolveScopedPathspec(paths, scope, rawPath);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }

        // 拼上 -- <pathspec> 执行 git，交给调用方 formatter 渲染，返回 null 时走统一错误兜底
        List<String> command = new ArrayList<>(baseCommand);
        if (pathspec != null) {
            command.add("--");
            command.add(pathspec);
        }
        RunResult result = run(paths.root(), command);
        String formatted = formatter.apply(result);
        if (formatted != null) {
            return formatted;
        }
        String detail = result.getError() != null ? result.getError() : result.getOutput().strip();
        return "ERROR: git " + commandLabel + " 失败：" + detail;
    }

    static RunResult run(Path workspace, List<String> gitArgs) {
        return execute(workspace, gitArgs, false);
    }

    /**
     * 执行可能触发仓库 Hooks 的 Git 写命令（如 git commit 需运行 pre-commit / commit-msg 校验）
     */
    static RunResult runWithHooks(Path workspace, List<String> gitArgs) {
        return execute(workspace, gitArgs, true);
    }

    // 清洗环境变量并带超时/字节上限执行 git 子进程，禁用交互式凭据弹窗和分页器
    private static RunResult execute(Path workspace, List<String> gitArgs, boolean allowHooks) {
        // 统一禁用 quotepath、fsmonitor、外部 diff 与默认 hooks，确保三平台输出稳定安全
        List<String> command = new ArrayList<>(gitArgs.size() + 12);
        command.add("git");
        command.add("-c");
        command.add("core.quotepath=false");
        command.add("-c");
        command.add("core.fsmonitor=false");
        command.add("-c");
        command.add("diff.external=");
        if (!allowHooks) {
            command.add("-c");
            command.add("core.hooksPath=");
        }
        if (!gitArgs.isEmpty() && "diff".equals(gitArgs.getFirst())) {
            command.add("diff");
            command.add("--no-ext-diff");
            command.add("--no-textconv");
            command.addAll(gitArgs.subList(1, gitArgs.size()));
        } else {
            command.addAll(gitArgs);
        }

        ProcessBuilder builder = new ProcessBuilder(command).directory(workspace.toFile());
        Map<String, String> env = builder.environment();
        env.clear();
        env.putAll(EnvironmentSanitizer.defaults().inherit(System.getenv()));
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_PAGER", "cat");
        try {
            ProcessSupport.CapturedOutput captured = ProcessSupport.captureUtf8(builder, TIMEOUT, MAX_BYTES);
            return new RunResult(captured.exitCode(), captured.output(), null);
        } catch (TimeoutException e) {
            return new RunResult(-1, "", "git 命令超时（超过 " + TIMEOUT.toSeconds() + " 秒）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new RunResult(-1, "", "git 命令被中断");
        } catch (IOException e) {
            return new RunResult(-1, "", "无法执行 git：" + e.getMessage());
        }
    }

    // 把超长 git 输出按行上限截断，并在末尾附上总行数与缩小范围的操作建议
    static String truncateLines(String raw, int maxLines, String hint) {
        // 先统一换行符再拆行，没超上限直接去掉末尾空白返回
        String normalized = raw == null ? "" : raw.replace("\r\n", "\n").replace('\r', '\n');
        List<String> lines = normalized.lines().toList();
        if (lines.size() <= maxLines) {
            return normalized.stripTrailing();
        }

        // 只拼前 maxLines 行并补截断提示尾巴
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < maxLines; i++) {
            if (i > 0) {
                out.append('\n');
            }
            out.append(lines.get(i));
        }
        out.append("\n…（共 ").append(lines.size()).append(" 行，仅展示前 ").append(maxLines).append(" 行");
        if (hint != null && !hint.isBlank()) {
            out.append("；").append(hint);
        }
        out.append("）");
        return out.toString();
    }

    @Getter
    static class RunResult {
        private final int exitCode; // 进程退出码（启动失败或超时为 -1）
        private final String output; // 捕获到的标准输出与错误输出文本
        private final String error; // 执行层失败原因（超时、中断或进程启动异常）

        RunResult(int exitCode, String output, String error) {
            this.exitCode = exitCode;
            this.output = output;
            this.error = error;
        }

        boolean ok() {
            return error == null && exitCode == 0;
        }
    }
}
