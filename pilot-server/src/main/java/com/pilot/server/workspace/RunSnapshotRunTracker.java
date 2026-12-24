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

    /** 在当前线程和运行编号下都登记一份，后台命令换线程后还能找回这次任务。 */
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
            // 等太久就先让命令继续，下次写入或收尾还有机会取回结果。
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
            // 等待期间其他线程可能已经处理了同一个结果，不能重复覆盖。
            if (context.getBaseline() != pending) {
                return;
            }
            context.setBaseline(null);
            context.setBeforeTree(tree);
            if (tree == null) return;
            try {
                persist(context);
            } catch (RuntimeException e) {
                log.debug("写入运行前 Shadow Git 基线失败 {}", context.getRunId(), e);
            }
        }
    }

    /** 任务结束时把本轮实际写出的内容固定下来，方便以后查看或回退。 */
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
                    // 优先用工具写完那一刻的指纹，不能把后来用户的编辑也算成本轮写入。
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
            // 某个文件无法确认状态时，任务可以结束，但整份快照不能标为完整。
            context.setCompleted(unavailable.isEmpty());
            captureAfterTree(context);
            SnapshotMeta meta = persist(context);
            // 到这里快照才算保存完，后面生成的差异只用于查看。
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

    /** 后台线程临时借用指定任务的快照，处理完再恢复它原来的关联。 */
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
        // 线程可能本来就在替另一轮任务工作，退出时不能一律清空。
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

    /** 收尾后同时移除按编号和按线程保存的记录，避免后台任务继续写旧快照。 */
    void clear() {
        // 正常收尾时也让后台基线落盘，避免只读轮次丢失基线
        RunSnapshotRunContext context = current.get();
        if (context == null) {
            current.remove();
            return;
        }
        try {
            settleBaseline(context);
        } finally {
            activeContexts.remove(context.getRunId(), context);
            current.remove();
        }
    }

    /** 仅返回写前快照与当前原始字节完全一致的文件；缺失或越界基线不能证明已还原。 */
    Set<String> restoredPaths() {
        RunSnapshotRunContext context = current.get();
        if (context == null) return Set.of();
        synchronized (context) {
            Set<String> restored = new LinkedHashSet<>();
            for (SnapshotEntry entry : context.getEntries()) {
                if (isEntryRestored(context.getWorkspace(), entry)) restored.add(entry.path());
            }
            return Set.copyOf(restored);
        }
    }

    /** 读取本轮第一次写入前的文本，后面又编辑过几次都不影响这份内容。 */
    String originalText(String relativePath) {
        RunSnapshotRunContext context = current.get();
        Checks.isTrue(context != null && relativePath != null && !relativePath.isBlank(),
            () -> new IllegalStateException("当前运行没有可用的写前快照"));
        synchronized (context) {
            String key = relativePath.replace('\\', '/');
            SnapshotEntry entry =
                Checks.isNotNull(context.findEntry(key), () -> new IllegalStateException("缺少写前快照: " + key));
            // 确认是本轮新建的文件才返回空值，缺少记录本身是错误。
            if (!entry.existed()) {
                return null;
            }
            Path filesDir = context.getDirectory().resolve(RunSnapshotStore.FILES_DIR).toAbsolutePath().normalize();
            Path backup = RunSnapshotStore.storagePath(filesDir, entry);
            Checks.isTrue(!backup.equals(filesDir) && backup.startsWith(filesDir) && Files.isRegularFile(backup),
                () -> new IllegalStateException("写前快照不可读: " + key));
            try {
                // 超大文件和二进制内容不适合拿来做文本检查。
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

    /** 每个文件一轮只存一份原件，后续写入都以第一次修改前为准。 */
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
            // 同一路径再次写入时别覆盖旧备份，先看是否有人在两次写入之间改过。
            if (!context.getRecorded().add(key)) {
                checkExternalConflict(context, key, absolute);
                return;
            }

            boolean existed = Files.isRegularFile(absolute);
            String originalHash;
            try {
                originalHash = RunSnapshotStore.hashIfRegularFile(absolute);
            } catch (IOException e) {
                // 指纹没读到，撤掉刚登记的标记，让下次写入还能重新备份。
                context.getRecorded().remove(key);
                throw new UncheckedIOException("读取文件指纹失败: " + key, e);
            }
            SnapshotEntry entry = new SnapshotEntry(key, existed, originalHash, null, resolved.getRoot());
            if (existed) {
                backupOriginalFile(context, absolute, entry, key);
            }
            // 先把原件存好，再把可恢复的条目写到清单里。
            context.getEntries().add(entry);
            persist(context);
        }
    }

    /** 工具写完就记住这一版，别等任务结束时再把别人的修改一起收进来。 */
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
            // 没有做过写前登记的文件，不能只凭写后通知就生成撤销记录。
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
                // 无法确认工具最后写了什么，后续回退就不能直接覆盖。
                context.getConflicts().add(key);
                throw new UncheckedIOException("记录工具写入指纹失败: " + key, e);
            }
            // 把文件内容和刚记下的指纹一起留好，方便之后展示这轮改动。
            store.copyCompletedSnapshot(context.getWorkspace(),
                context.getDirectory().resolve(RunSnapshotStore.COMPLETED_DIR), entry,
                context.getWrittenHashes().get(key), true);
        }
    }

    /** 外部命令已经写完文件，原件只能用执行前留下的那一份。 */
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
                // 这轮已经改过的文件要保留最早的原件，只更新最后的结果。
                if (!context.getRecorded().add(key)) {
                    updateExistingExternalChange(context, key, original, currentHash);
                    return;
                }
                boolean existed = original != null && original.existed();
                byte[] content = original == null ? null : original.content();
                String originalHash = original == null ? null : original.hash();
                // 有内容却没附指纹时，就从命令开始前的那份内容计算。
                if (existed && content != null && (originalHash == null || originalHash.isBlank())) {
                    originalHash = RunSnapshotStore.hash(content);
                }
                SnapshotEntry entry = new SnapshotEntry(key, existed, originalHash, currentHash, resolved.getRoot());
                // 并非每个文件都有原件可写，命令新建的文件只记录它原来不存在。
                if (existed && content != null) {
                    Path filesDir =
                        context.getDirectory().resolve(RunSnapshotStore.FILES_DIR).toAbsolutePath().normalize();
                    Path target = RunSnapshotStore.storagePath(filesDir, entry);
                    Checks.isTrue(!target.equals(filesDir) && target.startsWith(filesDir),
                        () -> new IllegalStateException("非法命令快照路径: " + key));
                    Files.createDirectories(target.getParent());
                    Files.write(target, content);
                }
                // 先保存原件，再登记命令执行结果，最后更新快照清单。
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

    /** 给第一次写入前的文件留副本，超过大小限制时仍保留前面算好的指纹。 */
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
            // 备份没完成就撤销登记，避免后续写入以为已有原件。
            context.getRecorded().remove(key);
            throw new UncheckedIOException("备份 " + key + " 失败", e);
        }
    }

    /** 上一次工具写完和这条命令开始前的内容不同，说明中间还有别的修改。 */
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

    /** 每次把已有文件和冲突一起记到磁盘，任务中断时能从这里接着查。 */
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

    /** 没有文件写入也没有运行命令时，开始和结束可以共用同一棵树。 */
    private void captureAfterTree(RunSnapshotRunContext context) {
        if (shadowGit == null || !shadowGit.isAvailable() || !Files.isDirectory(context.getWorkspace())) return;
        if (context.getEntries().isEmpty() && !context.isTrackedCommand()) {
            // 只读轮次直接沿用运行前基线，省去收尾整仓 write-tree
            context.setAfterTree(context.getBeforeTree());
        } else if (!Thread.currentThread().isInterrupted()) {
            context.setAfterTree(shadowGit.captureTree(context.getWorkspace()).orElse(null));
        }
    }

    /** 判断改动是否已被撤回，新建文件要已消失，旧文件要和原件内容一致。 */
    private static boolean isEntryRestored(Path workspace, SnapshotEntry entry) {
        try {
            Path rootDir = RunSnapshotStore.entryRoot(workspace, entry);
            Path file = RunSnapshotStore.entryTarget(workspace, entry);
            if (!file.startsWith(rootDir) || Files.isSymbolicLink(file)) return false;
            if (!entry.existed()) return Files.notExists(file, LinkOption.NOFOLLOW_LINKS);
            return entry.originalHash() != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                && file.toRealPath().startsWith(rootDir.toRealPath())
                && entry.originalHash().equals(RunSnapshotStore.hashIfRegularFile(file));
        } catch (IOException | RuntimeException ignored) {
            // 检查失败的路径保守视为仍已改动
            return false;
        }
    }

    /** 把磁盘现状和上次写完的指纹比对，发现中间的外部编辑就记为冲突。 */
    private static void checkExternalConflict(RunSnapshotRunContext context, String key, Path absolute) {
        if (!context.getWrittenHashes().containsKey(key)) return;
        try {
            if (!Objects.equals(context.getWrittenHashes().get(key), RunSnapshotStore.hashIfRegularFile(absolute))) {
                context.getConflicts().add(key);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("检查外部修改失败: " + key, e);
        }
    }

    /** 后台命令优先按运行编号找所属任务，找不到再看当前线程。 */
    private RunSnapshotRunContext resolveContext(String runId) {
        RunSnapshotRunContext active = runId == null || runId.isBlank() ? null : activeContexts.get(runId);
        return active != null ? active : current.get();
    }
}
