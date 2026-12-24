package com.pilot.server.workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.command.CommandChangeTracker;
import com.pilot.kit.util.Checks;
import com.pilot.server.workspace.RunSnapshotCommandTracker.CommandBaseline;

import lombok.extern.slf4j.Slf4j;

/**
 * 命令级 Shadow Git 后置快照核对、降级扫描与 Git 忽略过滤协作者。
 */
@Slf4j
class RunSnapshotCommandFallback {

    private static final long GIT_IGNORE_TIMEOUT_MILLIS = 2_000L;
    private static final long GIT_STATUS_TIMEOUT_MILLIS = 3_000L;
    private static final int FALLBACK_LIGHTWEIGHT_MAX_FILES = 4_000;
    private static final long FALLBACK_LIGHTWEIGHT_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(1_500L);
    private static final long FALLBACK_MTIME_SKEW_MILLIS = 2_000L;
    private static final long MAX_FALLBACK_FILE_BYTES = 8L * 1024 * 1024;

    private final RunSnapshotStore store; // 快照存储与路径辅助
    private final ShadowGitSnapshotStore shadowGit; // Shadow Git 对象仓
    private volatile Function<Path, Optional<String>> shadowPostCaptureOverride; // 测试注入的后置树捕获桩
    private volatile Function<Path, Optional<List<String>>> gitStatusOverride; // 测试注入的 git status 桩

    RunSnapshotCommandFallback(RunSnapshotStore store, ShadowGitSnapshotStore shadowGit) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.shadowGit = shadowGit;
    }

    void setOverrides(Function<Path, Optional<String>> shadowPostCapture,
        Function<Path, Optional<List<String>>> gitStatus) {
        this.shadowPostCaptureOverride = shadowPostCapture;
        this.gitStatusOverride = gitStatus;
    }

    CommandChangeTracker.Result finishShadowCommand(CommandChangeTracker.Handle handle, Path workspace,
        CommandBaseline baseline, ExternalChangeSink externalChanges) {
        String beforeTree = baseline.getShadowTree();
        Optional<String> afterTreeOpt = captureShadowPostTreeWithRetry(workspace);
        if (afterTreeOpt.isEmpty()) {
            log.warn("Shadow Git 命令后置快照连续两次捕获失败，尝试降级核对变更 runId={} commandId={} workspace={} beforeTree={}",
                handle.runId(), handle.id(), workspace, beforeTree);
            return fallbackAfterShadowCaptureFailure(handle, workspace, baseline, externalChanges);
        }
        Optional<List<String>> diffOpt = shadowGit.diffNames(workspace, beforeTree, afterTreeOpt.get());
        if (diffOpt.isEmpty()) {
            log.warn("Shadow Git diff-tree 失败，尝试降级核对变更 runId={} commandId={} workspace={} beforeTree={}",
                handle.runId(), handle.id(), workspace, beforeTree);
            return fallbackAfterShadowCaptureFailure(handle, workspace, baseline, externalChanges);
        }
        List<String> changed = filterGitIgnored(workspace, diffOpt.get());
        recordExternalChangesFromTree(handle.runId(), workspace, beforeTree, changed, externalChanges);
        return new CommandChangeTracker.Result(changed, true, "");
    }

    /** 跨平台调用 {@code git status --porcelain=v1 -z --untracked-files=all} 提取变更与未跟踪相对路径。 */
    static Optional<List<String>> gitStatusPorcelainPaths(Path workspace, long timeoutMillis) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return Optional.empty();
        }
        var builder = new ProcessBuilder("git", "status", "--porcelain=v1", "-z", "--untracked-files=all")
            .directory(workspace.toFile());
        try {
            var captured = ProcessSupport.captureStdoutUtf8WithStdin(builder, new byte[0],
                Duration.ofMillis(timeoutMillis), 4 * 1024 * 1024);
            if (captured.exitCode() != 0) {
                return Optional.empty();
            }
            return Optional.of(parseGitStatusPorcelainZ(captured.output()));
        } catch (IOException | TimeoutException | RuntimeException failure) {
            log.debug("读取工作区 git status 失败 workspace={}", workspace, failure);
            return Optional.empty();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    static List<String> parseGitStatusPorcelainZ(String raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        String[] tokens = raw.split("\0", -1);
        Set<String> paths = new LinkedHashSet<>();
        for (int i = 0; i < tokens.length; i++) {
            String entry = tokens[i];
            if (entry.length() < 4) {
                continue;
            }
            char statusX = entry.charAt(0);
            char statusY = entry.charAt(1);
            String path = entry.substring(3).replace('\\', '/');
            if (!path.isEmpty() && !path.endsWith("/")) {
                paths.add(path);
            }
            if ((statusX != 'R' && statusX != 'C' && statusY != 'R' && statusY != 'C') || i + 1 >= tokens.length) {
                continue;
            }
            String oldPath = tokens[++i].replace('\\', '/');
            if (!oldPath.isEmpty() && !oldPath.endsWith("/")) paths.add(oldPath);
        }
        return paths.stream().sorted().toList();
    }

    /** 过滤构建命令生成的 Git 忽略未跟踪产物；非 Git 目录、git 不可用或超时一律保留原清单。 */
    static Set<String> gitIgnoredUntracked(Path workspace, List<String> relativePaths) {
        if (workspace == null || relativePaths == null || relativePaths.isEmpty()
            || !WorkspaceGit.insideGitRepo(workspace)) {
            return Set.of();
        }
        ByteArrayOutputStream stdin = new ByteArrayOutputStream();
        for (String path : relativePaths) {
            stdin.writeBytes(path.getBytes(StandardCharsets.UTF_8));
            stdin.write(0);
        }
        var builder = new ProcessBuilder("git", "check-ignore", "--stdin", "-z").directory(workspace.toFile());
        try {
            var captured = ProcessSupport.captureStdoutUtf8WithStdin(builder, stdin.toByteArray(),
                Duration.ofMillis(GIT_IGNORE_TIMEOUT_MILLIS), 4 * 1024 * 1024);
            if (captured.exitCode() != 0 || captured.output().isEmpty()) {
                return Set.of();
            }
            return parseNullSeparatedPaths(captured.output());
        } catch (IOException | TimeoutException | RuntimeException ignored) {
            return Set.of();
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return Set.of();
        }
    }

    static List<String> filterGitIgnored(Path workspace, List<String> paths) {
        if (paths.isEmpty()) {
            return List.of();
        }
        Set<String> ignoredOutputs = gitIgnoredUntracked(workspace, paths);
        if (ignoredOutputs.isEmpty()) {
            return paths;
        }
        return paths.stream().filter(name -> !ignoredOutputs.contains(name)).toList();
    }

    private Optional<String> captureShadowPostTreeWithRetry(Path workspace) {
        Optional<String> afterTreeOpt = captureShadowPostTree(workspace);
        if (afterTreeOpt.isPresent()) return afterTreeOpt;
        // 进程刚退出时 Windows 或构建工具可能仍在短暂释放句柄，退避一次后重试，避免误判失败
        try {
            Thread.sleep(150L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return captureShadowPostTree(workspace);
    }

    private Optional<String> captureShadowPostTree(Path workspace) {
        Function<Path, Optional<String>> override = this.shadowPostCaptureOverride;
        return override != null ? override.apply(workspace) : shadowGit.captureTree(workspace);
    }

    private CommandChangeTracker.Result fallbackAfterShadowCaptureFailure(CommandChangeTracker.Handle handle,
        Path workspace, CommandBaseline baseline, ExternalChangeSink externalChanges) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            log.warn("Shadow Git 后置快照降级失败：工作区不存在 runId={} workspace={}", handle.runId(), workspace);
            return new CommandChangeTracker.Result(List.of(), false, "命令执行后捕获 Shadow Git 快照失败，且工作区不可访问无法降级核对");
        }
        if (WorkspaceGit.insideGitRepo(workspace)) {
            return fallbackViaGitStatus(handle, workspace, baseline, externalChanges);
        }
        return fallbackViaLightweightScan(handle, workspace, baseline, externalChanges);
    }

    private CommandChangeTracker.Result fallbackViaGitStatus(CommandChangeTracker.Handle handle, Path workspace,
        CommandBaseline baseline, ExternalChangeSink externalChanges) {
        Function<Path, Optional<List<String>>> override = this.gitStatusOverride;
        Optional<List<String>> afterStatusOpt = override != null ? override.apply(workspace)
            : gitStatusPorcelainPaths(workspace, GIT_STATUS_TIMEOUT_MILLIS);
        if (afterStatusOpt.isEmpty()) {
            log.warn("Shadow Git 后置快照降级失败：git status 不可用 runId={} workspace={}", handle.runId(), workspace);
            return new CommandChangeTracker.Result(List.of(), false,
                "命令执行后捕获 Shadow Git 快照失败，且工作区 git status --porcelain 降级核对失败");
        }
        Set<String> candidates = new LinkedHashSet<>(baseline.getBeforeGitStatusPaths());
        candidates.addAll(afterStatusOpt.get());
        List<String> visible = filterGitIgnored(workspace, new ArrayList<>(candidates));
        List<String> changed = verifyChangedCandidatesAgainstTree(handle.runId(), workspace, baseline.getShadowTree(),
            visible, externalChanges);
        log.warn("Shadow Git 后置快照已降级完成变更核对 mode=git-status runId={} commandId={} changedCount={}", handle.runId(),
            handle.id(), changed.size());
        return new CommandChangeTracker.Result(changed, true, "Shadow Git 后置快照捕获失败，已降级通过工作区 git status 完成变更核对");
    }

    private CommandChangeTracker.Result fallbackViaLightweightScan(CommandChangeTracker.Handle handle, Path workspace,
        CommandBaseline baseline, ExternalChangeSink externalChanges) {
        long minMtime = baseline.getStartedAtMillis() > 0L
            ? Math.max(0L, baseline.getStartedAtMillis() - FALLBACK_MTIME_SKEW_MILLIS) : 0L;
        long deadline = System.nanoTime() + FALLBACK_LIGHTWEIGHT_TIMEOUT_NANOS;
        List<String> recentlyTouched = new ArrayList<>();
        int[] visited = {0};
        String[] abortReason = {null};
        Path snapshotRoot = store.getRoot();
        try {
            Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    if (System.nanoTime() >= deadline) {
                        abortReason[0] = "扫描超时";
                        return FileVisitResult.TERMINATE;
                    }
                    if (!directory.equals(workspace)
                        && (directory.toAbsolutePath().normalize().startsWith(snapshotRoot)
                            || RunSnapshotStore.COMMAND_IGNORED_DIRECTORIES.contains(directory.getFileName().toString()))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    if (!attributes.isRegularFile() || Files.isSymbolicLink(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    visited[0]++;
                    if (visited[0] > FALLBACK_LIGHTWEIGHT_MAX_FILES) {
                        abortReason[0] = "文件数超过轻量核对上限 " + FALLBACK_LIGHTWEIGHT_MAX_FILES;
                        return FileVisitResult.TERMINATE;
                    }
                    if ((visited[0] & 0x3F) == 0 && System.nanoTime() >= deadline) {
                        abortReason[0] = "扫描超时";
                        return FileVisitResult.TERMINATE;
                    }
                    if (minMtime == 0L || attributes.lastModifiedTime().toMillis() >= minMtime) {
                        recentlyTouched.add(workspace.relativize(file).toString().replace('\\', '/'));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | RuntimeException failure) {
            log.warn("Shadow Git 后置快照轻量降级扫描失败 runId={} workspace={}", handle.runId(), workspace, failure);
            return new CommandChangeTracker.Result(List.of(), false,
                "命令执行后捕获 Shadow Git 快照失败，且轻量文件核对失败：" + RunSnapshotStore.describe(failure));
        }
        if (abortReason[0] != null) {
            log.warn("Shadow Git 后置快照轻量降级中止 runId={} workspace={} reason={}", handle.runId(), workspace,
                abortReason[0]);
            return new CommandChangeTracker.Result(List.of(), false,
                "命令执行后捕获 Shadow Git 快照失败，且轻量文件核对中止（" + abortReason[0] + "）");
        }
        List<String> changed = verifyChangedCandidatesAgainstTree(handle.runId(), workspace, baseline.getShadowTree(),
            recentlyTouched, externalChanges);
        log.warn("Shadow Git 后置快照已降级完成变更核对 mode=lightweight-scan runId={} commandId={} changedCount={}",
            handle.runId(), handle.id(), changed.size());
        return new CommandChangeTracker.Result(changed, true, "Shadow Git 后置快照捕获失败，已降级通过轻量文件变更核对");
    }

    private List<String> verifyChangedCandidatesAgainstTree(String runId, Path workspace, String beforeTree,
        List<String> candidates, ExternalChangeSink externalChanges) {
        List<String> changed = new ArrayList<>();
        for (String name : candidates) {
            verifySingleCandidate(runId, workspace, beforeTree, name, changed, externalChanges);
        }
        return changed.stream().distinct().sorted().toList();
    }

    private void verifySingleCandidate(String runId, Path workspace, String beforeTree, String name,
        List<String> changed, ExternalChangeSink externalChanges) {
        Path resolved = workspace.resolve(name).normalize();
        if (!resolved.startsWith(workspace)) return;
        byte[] beforeBytes = shadowGit.readBlob(workspace, beforeTree, name).orElse(null);
        boolean existsNow = Files.isRegularFile(resolved);
        if (beforeBytes == null && !existsNow) return;
        if (beforeBytes == null) {
            changed.add(name);
            externalChanges.record(runId, resolved, new SnapshotSink.FileSnapshot(false, null, ""));
            return;
        }
        if (existsNow && !isDiskFileDifferent(resolved, beforeBytes)) return;
        changed.add(name);
        externalChanges.record(runId, resolved,
            new SnapshotSink.FileSnapshot(true, beforeBytes, RunSnapshotStore.hash(beforeBytes)));
    }

    private void recordExternalChangesFromTree(String runId, Path workspace, String beforeTree, List<String> changed,
        ExternalChangeSink externalChanges) {
        for (String name : changed) {
            Optional<byte[]> beforeBytes = shadowGit.readBlob(workspace, beforeTree, name);
            boolean existed = beforeBytes.isPresent();
            byte[] content = beforeBytes.orElse(null);
            String beforeHash = existed ? RunSnapshotStore.hash(content) : "";
            externalChanges.record(runId, workspace.resolve(name),
                new SnapshotSink.FileSnapshot(existed, content, beforeHash));
        }
    }

    private static boolean isDiskFileDifferent(Path file, byte[] beforeBytes) {
        try {
            long size = Files.size(file);
            if (size != beforeBytes.length || size > MAX_FALLBACK_FILE_BYTES) {
                return true;
            }
            return !Arrays.equals(beforeBytes, Files.readAllBytes(file));
        } catch (IOException unreadable) {
            return true;
        }
    }

    private static Set<String> parseNullSeparatedPaths(String raw) {
        Set<String> ignored = new HashSet<>();
        for (String token : raw.split("\0", -1)) {
            if (!token.isEmpty()) {
                ignored.add(token.replace('\\', '/'));
            }
        }
        return ignored;
    }

    @FunctionalInterface
    interface ExternalChangeSink {
        void record(String runId, Path file, SnapshotSink.FileSnapshot original);
    }
}
