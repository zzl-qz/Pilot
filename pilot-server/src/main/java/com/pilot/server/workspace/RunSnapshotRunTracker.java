package com.pilot.server.workspace;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.server.workspace.ChangeService.RunChangeReport;
import com.pilot.server.workspace.RunSnapshotRunContext.ResolvedTarget;
import com.pilot.server.workspace.RunSnapshotService.SnapshotEntry;
import com.pilot.server.workspace.RunSnapshotService.SnapshotMeta;

import lombok.extern.slf4j.Slf4j;

/**
 * 活跃运行上下文与写前/写后文件快照追踪协作者：维护线程绑定上下文、后台基线收敛及本轮差异落盘。
 */
@Slf4j
class RunSnapshotRunTracker {

    /** 运行前基线后台捕获有界线程池：突发并发时使用 CallerRunsPolicy，守护线程不阻塞进程退出。 */
    private static final ExecutorService BASELINE_EXECUTOR =
        new ThreadPoolExecutor(0, 4, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(64), task -> {
            Thread thread = new Thread(task, "pilot-run-baseline");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.CallerRunsPolicy());

    private final RunSnapshotStore store; // 快照存储与路径辅助
    private final ShadowGitSnapshotStore shadowGit; // Shadow Git 对象仓
    private final ThreadLocal<RunSnapshotRunContext> current = new ThreadLocal<>(); // 当前线程绑定的运行上下文
    private final Map<String, RunSnapshotRunContext> activeContexts = new ConcurrentHashMap<>(); // 活跃运行上下文登记表

    RunSnapshotRunTracker(RunSnapshotStore store, ShadowGitSnapshotStore shadowGit) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.shadowGit = shadowGit;
    }

    void bind(String runId, Path workspace, List<Path> extraRoots) {
        RunSnapshotRunContext context =
            RunSnapshotRunContext.create(runId, workspace, store.runDirectory(runId), extraRoots);
        Path normalizedWorkspace = context.getWorkspace();
        if (shadowGit != null && shadowGit.isAvailable() && Files.isDirectory(normalizedWorkspace)) {
            // 大仓库捕获基线耗时较长，改为后台并行并在任何写入口前 settleBaseline 等待落盘
            context.setBaseline(
                CompletableFuture.supplyAsync(() -> shadowGit.captureTree(normalizedWorkspace), BASELINE_EXECUTOR));
        }
        current.set(context);
        activeContexts.put(runId, context);
    }

    RunSnapshotRunContext currentContext() {
        return current.get();
    }

    RunSnapshotRunContext activeContext(String runId) {
        return activeContexts.get(runId);
    }

    boolean isActive(String runId) {
        return activeContexts.containsKey(runId);
    }

    void settleCurrentBaseline() {
        settleBaseline(current.get());
    }

    /** 等后台基线捕获完成并写入落盘；等待发生在全局锁之外，不阻塞其他会话。 */
    void settleBaseline(RunSnapshotRunContext context) {
        if (context == null) {
            return;
        }
        CompletableFuture<Optional<String>> pending = context.getBaseline();
        if (pending == null) {
            return;
        }
        String tree = null;
        try {
            tree = pending.get(5, TimeUnit.SECONDS).orElse(null);
        } catch (TimeoutException e) {
            log.warn("等待运行前 Shadow Git 基线超时，先继续执行，避免命令入口被快照卡死 {}", context.getRunId());
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (ExecutionException e) {
            log.debug("捕获运行前 Shadow Git 基线失败 {}", context.getRunId(), e);
        }
        synchronized (context) {
            if (context.getBaseline() != pending) {
                return;
            }
            context.setBaseline(null);
            context.setBeforeTree(tree);
            if (tree != null) {
                try {
                    persist(context);
                } catch (RuntimeException e) {
                    log.debug("写入运行前 Shadow Git 基线失败 {}", context.getRunId(), e);
                }
            }
        }
    }

    void finish(Consumer<RunSnapshotRunContext> commandCleanup) {
        settleBaseline(current.get());
        RunSnapshotRunContext context = current.get();
        if (context == null) {
            return;
        }
        synchronized (context) {
            if (context.isFinished()) {
                return;
            }
            Set<String> unavailable = new LinkedHashSet<>();
            for (int i = 0; i < context.getEntries().size(); i++) {
                SnapshotEntry entry = context.getEntries().get(i);
                try {
                    Path rootDir = RunSnapshotStore.entryRoot(context.getWorkspace(), entry);
                    Path file = RunSnapshotStore.entryTarget(context.getWorkspace(), entry);
                    String completedHash =
                        context.getWrittenHashes().containsKey(entry.path())
                            ? context.getWrittenHashes().get(entry.path())
                            : file.startsWith(rootDir) ? RunSnapshotStore.hashIfRegularFile(file) : null;
                    SnapshotEntry updated = new SnapshotEntry(entry.path(), entry.existed(), entry.originalHash(),
                        completedHash, entry.root());
                    context.getEntries().set(i, updated);
                    store.copyCompletedSnapshot(context.getWorkspace(),
                        context.getDirectory().resolve(RunSnapshotStore.COMPLETED_DIR), updated, completedHash, false);
                } catch (IOException e) {
                    unavailable.add(entry.path());
                    log.warn("读取 {} 的完成态指纹失败", entry.path(), e);
                }
            }
            context.setCompleted(unavailable.isEmpty());
            if (shadowGit != null && shadowGit.isAvailable() && Files.isDirectory(context.getWorkspace())) {
                if (context.getEntries().isEmpty() && !context.isTrackedCommand()) {
                    // 只读轮次直接沿用运行前基线，省去收尾整仓 write-tree
                    context.setAfterTree(context.getBeforeTree());
                } else if (!Thread.currentThread().isInterrupted()) {
                    context.setAfterTree(shadowGit.captureTree(context.getWorkspace()).orElse(null));
                }
            }
            SnapshotMeta meta = persist(context);
            context.setFinished(true);
            activeContexts.remove(context.getRunId(), context);
            try {
                RunChangeReport changes = RunSnapshotDiff.capture(meta,
                    context.getDirectory().resolve(RunSnapshotStore.FILES_DIR),
                    context.getDirectory().resolve(RunSnapshotStore.COMPLETED_DIR), unavailable);
                store.writeChanges(context.getDirectory(), changes);
            } catch (Throwable e) {
                // 审阅差异属于事后审计，不能把已完成的运行判失败
                log.warn("保存本轮差异失败 {}", context.getRunId(), e);
            }
            if (commandCleanup != null) {
                commandCleanup.accept(context);
            }
        }
    }

    AutoCloseable attachToRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return () -> {
            };
        }
        RunSnapshotRunContext target = activeContexts.get(runId);
        if (target == null) {
            log.warn("未找到运行 {} 的活跃快照上下文，后台写入将不记录快照", runId);
            return () -> {
            };
        }
        RunSnapshotRunContext previous = current.get();
        current.set(target);
        return () -> {
            if (previous == null) {
                current.remove();
            } else {
                current.set(previous);
            }
        };
    }

    void clear() {
        // 正常收尾时也让后台基线落盘，避免只读轮次丢失基线
        RunSnapshotRunContext context = current.get();
        if (context != null) {
            try {
                settleBaseline(context);
            } finally {
                activeContexts.remove(context.getRunId(), context);
            }
        }
        current.remove();
    }

    /** 仅返回写前快照与当前原始字节完全一致的文件；缺失或越界基线不能证明已还原。 */
    Set<String> restoredPaths() {
        RunSnapshotRunContext context = current.get();
        if (context == null) {
            return Set.of();
        }
        synchronized (context) {
            Set<String> restored = new LinkedHashSet<>();
            for (SnapshotEntry entry : context.getEntries()) {
                try {
                    Path rootDir = RunSnapshotStore.entryRoot(context.getWorkspace(), entry);
                    Path file = RunSnapshotStore.entryTarget(context.getWorkspace(), entry);
                    if (!file.startsWith(rootDir) || Files.isSymbolicLink(file)) {
                        continue;
                    }
                    if (!entry.existed()) {
                        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                            restored.add(entry.path());
                        }
                    } else if (entry.originalHash() != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        && file.toRealPath().startsWith(rootDir.toRealPath())
                        && entry.originalHash().equals(RunSnapshotStore.hashIfRegularFile(file))) {
                        restored.add(entry.path());
                    }
                } catch (IOException | RuntimeException ignored) {
                    // 检查失败的路径保守视为仍已改动
                }
            }
            return Set.copyOf(restored);
        }
    }

    String originalText(String relativePath) {
        RunSnapshotRunContext context = current.get();
        Checks.isTrue(context != null && relativePath != null && !relativePath.isBlank(),
            () -> new IllegalStateException("当前运行没有可用的写前快照"));
        synchronized (context) {
            String key = relativePath.replace('\\', '/');
            SnapshotEntry entry =
                Checks.isNotNull(context.findEntry(key), () -> new IllegalStateException("缺少写前快照: " + key));
            if (!entry.existed()) {
                return null;
            }
            Path filesDir = context.getDirectory().resolve(RunSnapshotStore.FILES_DIR).toAbsolutePath().normalize();
            Path backup = RunSnapshotStore.storagePath(filesDir, entry);
            Checks.isTrue(!backup.equals(filesDir) && backup.startsWith(filesDir) && Files.isRegularFile(backup),
                () -> new IllegalStateException("写前快照不可读: " + key));
            try {
                Checks.isTrue(Files.size(backup) <= RunSnapshotStore.MAX_SNAPSHOT_BYTES,
                    () -> new IllegalStateException("写前快照超过文本检查上限: " + key));
                byte[] bytes = Files.readAllBytes(backup);
                Checks.isTrue(!Texts.isBinary(bytes), () -> new IllegalStateException("写前快照不是文本: " + key));
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException("读取写前快照失败: " + key, e);
            }
        }
    }

    void beforeWrite(Path file) {
        settleBaseline(current.get());
        RunSnapshotRunContext context = current.get();
        if (context == null) {
            return;
        }
        synchronized (context) {
            if (context.isFinished()) {
                return;
            }
            Path absolute = file.toAbsolutePath().normalize();
            ResolvedTarget resolved = Checks.isNotNull(context.resolveTarget(absolute),
                () -> new IllegalStateException("拒绝快照工作区之外的路径: " + absolute));
            String key = resolved.getKey();
            if (!context.getRecorded().add(key)) {
                try {
                    if (context.getWrittenHashes().containsKey(key) && !Objects.equals(
                        context.getWrittenHashes().get(key), RunSnapshotStore.hashIfRegularFile(absolute))) {
                        context.getConflicts().add(key);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException("检查外部修改失败: " + key, e);
                }
                return;
            }

            boolean existed = Files.isRegularFile(absolute);
            String originalHash;
            try {
                originalHash = RunSnapshotStore.hashIfRegularFile(absolute);
            } catch (IOException e) {
                context.getRecorded().remove(key);
                throw new UncheckedIOException("读取文件指纹失败: " + key, e);
            }
            SnapshotEntry entry = new SnapshotEntry(key, existed, originalHash, null, resolved.getRoot());
            if (existed) {
                backupOriginalFile(context, absolute, entry, key);
            }
            context.getEntries().add(entry);
            persist(context);
        }
    }

    void afterWrite(Path file) {
        RunSnapshotRunContext context = current.get();
        if (context == null) {
            return;
        }
        synchronized (context) {
            if (context.isFinished()) {
                return;
            }
            Path absolute = file.toAbsolutePath().normalize();
            ResolvedTarget resolved = context.resolveTarget(absolute);
            if (resolved == null) {
                return;
            }
            String key = resolved.getKey();
            if (!context.getRecorded().contains(key)) {
                return;
            }
            SnapshotEntry entry = context.findEntry(key);
            if (entry == null) {
                return;
            }
            try {
                context.getWrittenHashes().put(key, RunSnapshotStore.hashIfRegularFile(file));
            } catch (IOException e) {
                context.getConflicts().add(key);
                throw new UncheckedIOException("记录工具写入指纹失败: " + key, e);
            }
            store.copyCompletedSnapshot(context.getWorkspace(),
                context.getDirectory().resolve(RunSnapshotStore.COMPLETED_DIR), entry,
                context.getWrittenHashes().get(key), true);
        }
    }

    void externalChangeForRun(String runId, Path file, SnapshotSink.FileSnapshot original) {
        settleBaseline(resolveContext(runId));
        RunSnapshotRunContext context = resolveContext(runId);
        if (context == null) {
            return;
        }
        synchronized (context) {
            if (context.isFinished()) {
                return;
            }
            Path absolute = file.toAbsolutePath().normalize();
            ResolvedTarget resolved = Checks.isNotNull(context.resolveTarget(absolute),
                () -> new IllegalStateException("拒绝记录工作区之外的命令变更: " + absolute));
            String key = resolved.getKey();
            try {
                String currentHash = RunSnapshotStore.hashIfRegularFile(absolute);
                if (!context.getRecorded().add(key)) {
                    updateExistingExternalChange(context, key, original, currentHash);
                    return;
                }
                boolean existed = original != null && original.existed();
                byte[] content = original == null ? null : original.content();
                String originalHash = original == null ? null : original.hash();
                if (existed && content != null && (originalHash == null || originalHash.isBlank())) {
                    originalHash = RunSnapshotStore.hash(content);
                }
                SnapshotEntry entry = new SnapshotEntry(key, existed, originalHash, currentHash, resolved.getRoot());
                if (existed && content != null) {
                    Path filesDir =
                        context.getDirectory().resolve(RunSnapshotStore.FILES_DIR).toAbsolutePath().normalize();
                    Path target = RunSnapshotStore.storagePath(filesDir, entry);
                    Checks.isTrue(!target.equals(filesDir) && target.startsWith(filesDir),
                        () -> new IllegalStateException("非法命令快照路径: " + key));
                    Files.createDirectories(target.getParent());
                    Files.write(target, content);
                }
                context.getEntries().add(entry);
                context.getWrittenHashes().put(key, currentHash);
                store.copyCompletedSnapshot(context.getWorkspace(),
                    context.getDirectory().resolve(RunSnapshotStore.COMPLETED_DIR), entry, currentHash, true);
                persist(context);
            } catch (IOException e) {
                throw new UncheckedIOException("记录命令变更失败: " + key, e);
            }
        }
    }

    private void backupOriginalFile(RunSnapshotRunContext context, Path absolute, SnapshotEntry entry, String key) {
        try {
            long size = Files.size(absolute);
            if (size > RunSnapshotStore.MAX_SNAPSHOT_BYTES) {
                log.warn("{} 有 {} 字节，超过快照上限，跳过备份；本次运行无法回滚这个文件", key, size);
                return;
            }
            Path filesDir = context.getDirectory().resolve(RunSnapshotStore.FILES_DIR).toAbsolutePath().normalize();
            Path target = RunSnapshotStore.storagePath(filesDir, entry);
            Checks.isTrue(!target.equals(filesDir) && target.startsWith(filesDir),
                () -> new IllegalStateException("非法快照备份路径: " + key));
            Files.createDirectories(target.getParent());
            Files.copy(absolute, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            context.getRecorded().remove(key);
            throw new UncheckedIOException("备份 " + key + " 失败", e);
        }
    }

    private void updateExistingExternalChange(RunSnapshotRunContext context, String key,
        SnapshotSink.FileSnapshot original, String currentHash) {
        String expected = context.getWrittenHashes().get(key);
        if (expected != null && original != null && original.hash() != null && !original.hash().isBlank()
            && !Objects.equals(expected, original.hash())) {
            context.getConflicts().add(key);
        }
        context.getWrittenHashes().put(key, currentHash);
        SnapshotEntry existing = context.findEntry(key);
        if (existing != null) {
            store.copyCompletedSnapshot(context.getWorkspace(),
                context.getDirectory().resolve(RunSnapshotStore.COMPLETED_DIR), existing, currentHash, true);
        }
        persist(context);
    }

    private SnapshotMeta persist(RunSnapshotRunContext context) {
        try {
            SnapshotMeta meta = new SnapshotMeta(context.getRunId(), context.getWorkspace().toString(),
                List.copyOf(context.getEntries()), context.isCompleted(), List.copyOf(context.getConflicts()),
                context.getBeforeTree(), context.getAfterTree(), false);
            store.writeMeta(context.getDirectory(), meta);
            return meta;
        } catch (IOException e) {
            throw new UncheckedIOException("写入快照元数据失败", e);
        }
    }

    private RunSnapshotRunContext resolveContext(String runId) {
        if (runId != null && !runId.isBlank()) {
            RunSnapshotRunContext active = activeContexts.get(runId);
            if (active != null) {
                return active;
            }
        }
        return current.get();
    }
}
