package com.pilot.server.git;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.nativebridge.PilotNativeGit;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Git worktree 底层命令执行、仓库探测、临时索引与路径安全校验工具。
 */
@Slf4j
final class GitWorktreeProcess {

    private static final int PATHSPEC_BATCH_SIZE = 100; // 单批 git pathspec 参数上限
    private static final long GIT_TIMEOUT_SECONDS = 60; // 单个 git 命令执行超时秒数
    private static final long MAX_OUTPUT_BYTES = 20_000_000L; // 单次 git 输出字节上限
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 空白字符匹配

    private GitWorktreeProcess() {
    }

    /** 只读展示执行位置；尚无提交的分支也能识别，detached HEAD 明示提交。优先进程内零 fork 读取。 */
    static String currentBranch(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) return "";
        var nativeInfo = PilotNativeGit.repoInfo(workspace);
        if (nativeInfo.isPresent()) {
            String fromNative = resolveNativeBranch(nativeInfo.get());
            if (fromNative != null) return fromNative;
        }
        CommandResult branch = git(workspace, "symbolic-ref", "--short", "-q", "HEAD");
        if (branch.getExit() == 0) return branch.getOutput().strip();
        CommandResult commit = git(workspace, "rev-parse", "--short", "HEAD");
        return commit.getExit() == 0 ? "detached @ " + commit.getOutput().strip() : "";
    }

    /** 游离 HEAD 没有分支名，能取到提交编号时就显示它的前几位。 */
    private static String resolveNativeBranch(PilotNativeGit.RepoInfo info) {
        if (!info.gitRepo()) return "";
        if (!info.branch().isBlank()) return info.branch();
        if (info.detached() && !info.headSha().isBlank()) {
            return "detached @ " + info.headSha().substring(0, Math.min(7, info.headSha().length()));
        }
        return null;
    }

    /** 只读判断目录是否位于 Git 仓库内（兼容普通仓库与 worktree）。优先进程内零 fork 探测。 */
    static boolean isGitRepository(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return false;
        }
        var nativeInfo = PilotNativeGit.repoInfo(workspace);
        if (nativeInfo.isPresent()) {
            return nativeInfo.get().gitRepo();
        }
        return git(workspace.toAbsolutePath().normalize(), "rev-parse", "--show-toplevel").getExit() == 0;
    }

    /** 只读枚举主仓与全部 linked worktree 元数据（优先进程内解析 {@code .git/worktrees/*} 零 fork）。 */
    static Optional<PilotNativeGit.WorktreesResult> inspectWorktreesNative(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return Optional.empty();
        }
        return PilotNativeGit.worktrees(workspace).filter(PilotNativeGit.WorktreesResult::gitRepo);
    }

    /** 传进来的可能是仓库子目录，后续路径都要从 Git 认定的仓库根目录算起。 */
    static Path toplevel(Path workspace) {
        Checks.isNotNull(workspace, "workspace 不能为空");
        CommandResult exec = git(workspace.toAbsolutePath().normalize(), "rev-parse", "--show-toplevel");
        Checks.isTrue(exec.getExit() == 0, "当前目录不是 git 仓库");
        return Path.of(exec.getOutput().strip());
    }

    static CommandResult git(Path directory, String... args) {
        return command(directory, Map.of(), null, args);
    }

    /** 输出落临时文件后再等进程，避免输出管道填满或 readAllBytes 绕过超时。 */
    static CommandResult command(Path directory, Map<String, String> env, String input, String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-c");
        command.add("core.longpaths=true");
        command.addAll(List.of(args));
        Path output = null;
        Process process = null;
        try {
            // 大补丁先写入临时文件，避免进程的输出管道写满后卡住。
            output = Files.createTempFile("pilot-git-", ".out");
            ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(output.toFile());
            builder.environment().putAll(env);
            process = builder.start();
            Process child = process;
            // 输入也可能很大，另起线程写，让等待进程的线程仍能控制超时。
            Thread writer = Thread.ofVirtual().start(() -> writeProcessInput(child, input));
            if (!process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                return new CommandResult(-1, "git 超时");
            }
            writer.join(1000);
            // 先看输出大小再读进内存，不能只截半份补丁去交回。
            if (Files.size(output) > MAX_OUTPUT_BYTES) {
                return new CommandResult(-1, "改动超过 20 MB，请拆分或手动交回");
            }
            return new CommandResult(process.exitValue(), ProcessSupport.decode(Files.readAllBytes(output)));
        } catch (IOException e) {
            return new CommandResult(-1, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandResult(-1, "git 被中断");
        } finally {
            // 等待时被中断也要把仍在运行的子进程和临时文件收掉。
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            deleteQuietly(output);
        }
    }

    /** 即使没有补丁要传，也得关掉输入流，免得 Git 一直等下文。 */
    private static void writeProcessInput(Process child, String input) {
        try (var stream = child.getOutputStream()) {
            if (input != null) stream.write(input.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.debug("向 git 子进程写入标准输入失败（子进程可能已提前退出）：{}", e.getMessage());
        }
    }

    private static void deleteQuietly(Path output) {
        if (output == null) return;
        try {
            Files.deleteIfExists(output);
        } catch (IOException e) {
            log.debug("清理 git 临时输出文件 {} 失败：{}", output, e.getMessage());
        }
    }

    static String checked(CommandResult result) {
        Checks.isTrue(result.getExit() == 0,
            () -> new IllegalArgumentException("Git 操作失败：" + result.getOutput().strip()));
        return result.getOutput();
    }

    /**
     * 严格沿用仓库/全局 Git 用户身份提交；仅在用户未配置 git user.name/user.email 时，
     * 优先继承 HEAD 提交作者，其次回退到本机系统用户名，绝不把 Pilot 写入贡献者记录。
     */
    static void commitAsRepoUser(Path directory, String message) {
        List<String> args = new ArrayList<>();
        // 只给这次命令补缺少的身份信息，不修改用户的 Git 配置。
        if (git(directory, "config", "--get", "user.name").getOutput().isBlank()) {
            String fallbackName = resolveFallbackIdentity(directory, "%an", System.getProperty("user.name", "local"));
            args.addAll(List.of("-c", "user.name=" + fallbackName));
        }
        // 姓名和邮箱可能只配了一个，另一个单独找。
        if (git(directory, "config", "--get", "user.email").getOutput().isBlank()) {
            String osUser = WHITESPACE.matcher(System.getProperty("user.name", "local")).replaceAll("");
            String fallbackEmail =
                resolveFallbackIdentity(directory, "%ae", (osUser.isBlank() ? "local" : osUser) + "@localhost");
            args.addAll(List.of("-c", "user.email=" + fallbackEmail));
        }
        args.addAll(List.of("commit", "--no-verify", "-m", message));
        checked(git(directory, args.toArray(String[]::new)));
    }

    /** 仓库没配置提交人时先查最近一条提交，还没有提交才用本机信息。 */
    private static String resolveFallbackIdentity(Path directory, String format, String defaultValue) {
        CommandResult head = git(directory, "log", "-1", "--format=" + format);
        if (head.getExit() == 0 && !head.getOutput().isBlank()) {
            return head.getOutput().strip();
        }
        return defaultValue.isBlank() ? "local" : defaultValue.strip();
    }

    /** 一次传太多文件名可能超过系统命令行长度限制，按批次交给 Git。 */
    static void runBatchedPathCommand(Path root, Map<String, String> env, List<String> prefix, List<String> paths) {
        for (int i = 0; i < paths.size(); i += PATHSPEC_BATCH_SIZE) {
            List<String> batch = paths.subList(i, Math.min(paths.size(), i + PATHSPEC_BATCH_SIZE));
            List<String> args = new ArrayList<>(prefix.size() + batch.size());
            args.addAll(prefix);
            args.addAll(batch);
            checked(command(root, env, null, args.toArray(String[]::new)));
        }
    }

    /** 申请临时 Git 索引路径并立即删空文件（Git 不接受 0 字节文件作为 index）。 */
    static Path createTempIndex(String prefix) throws IOException {
        Path index = Files.createTempFile(prefix, ".index");
        Files.delete(index);
        return index;
    }

    static Map<String, String> indexEnv(Path index) {
        return Map.of("GIT_INDEX_FILE", index.toAbsolutePath().toString());
    }

    /** 清理临时索引时把 Git 可能留下的同名锁文件也删掉。 */
    static void deleteTempIndex(Path index) {
        if (index == null) {
            return;
        }
        try {
            Files.deleteIfExists(index);
            Files.deleteIfExists(Path.of(index + ".lock"));
        } catch (IOException e) {
            log.debug("清理临时 git 索引 {} 失败：{}", index, e.getMessage());
        }
    }

    /** 目录还在时用真实路径匹配，已经移除时仍能用绝对路径查登记。 */
    static String normalizePath(Path path) {
        try {
            return path.toRealPath().toString();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize().toString();
        }
    }

    /** 除了文件本身，中间目录也可能是通往仓库外的链接。 */
    static boolean hasSymlinkComponent(Path root, String relativePath) {
        Path current = root.toAbsolutePath().normalize();
        for (String part : relativePath.split("/")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                return true;
            }
        }
        return false;
    }

    /** 目录条目和自带 Git 记录的仓库都不能按普通文件搬运。 */
    static boolean isSubmoduleOrNestedRepo(Path root, String relativePath) {
        if (relativePath.endsWith("/")) {
            return true;
        }
        Path target = root.resolve(relativePath);
        return Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)
            && Files.exists(target.resolve(".git"), LinkOption.NOFOLLOW_LINKS);
    }

    /** 进程刚退出时系统可能还占着文件，等一会儿再试几次。 */
    static void deleteWithRetry(Path path) throws IOException {
        IOException failure = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
            failure = tryDeleteOnce(path);
            if (failure == null) return;
            if (attempt == 3) break;
            sleepBeforeRetry(attempt, failure);
        }
        throw failure;
    }

    private static IOException tryDeleteOnce(Path path) {
        try {
            FileTrees.delete(path);
            return null;
        } catch (IOException e) {
            return e;
        }
    }

    /** 重试间隔逐次加长，如果等待被打断，仍保留最初的删除错误。 */
    private static void sleepBeforeRetry(int attempt, IOException cause) throws IOException {
        try {
            Thread.sleep(50L << attempt);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            cause.addSuppressed(interrupted);
            throw cause;
        }
    }

    @Getter
    static class CommandResult {
        private final int exit; // 超时、中断或进程启动失败时为 -1
        private final String output; // 合并后的标准输出与错误输出

        CommandResult(int exit, String output) {
            this.exit = exit;
            this.output = output;
        }
    }
}
