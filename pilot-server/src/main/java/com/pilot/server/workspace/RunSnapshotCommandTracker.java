package com.pilot.server.workspace;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.command.CommandChangeTracker;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.workspace.RunSnapshotCommandFallback.ExternalChangeSink;
import com.pilot.server.workspace.RunSnapshotService.CommandFile;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 命令执行前后的文件基线追踪协作者：管理 Shadow Git 树基线与传统目录清点、分段结算锁及临时快照回收。
 */
@Slf4j
class RunSnapshotCommandTracker {

    static final long COMMAND_BASELINE_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(3); // 命令前基线超时预算，超时降级为元数据指纹
    private static final int MAX_COMMAND_FILES = 100_000;
    private static final long MAX_COMMAND_HASH_BYTES = 64L * 1024 * 1024;
    private static final long MAX_COMMAND_BACKUP_BYTES = 128L * 1024 * 1024;
    private static final long GIT_STATUS_PRE_TIMEOUT_MILLIS = 500L;
    private static final long COMMAND_BASELINE_MAX_AGE_SECONDS = 24L * 3600L;
    private static final Pattern COMMAND_ID_PATTERN = Pattern.compile("^command_[A-Za-z0-9-]{1,160}$");

    private final RunSnapshotStore store; // 快照存储与路径辅助
    private final ShadowGitSnapshotStore shadowGit; // Shadow Git 对象仓
    private final RunSnapshotCommandFallback fallback; // Shadow Git 结算与降级核对协作者
    private final Object[] finishLocks = createLockStripe(32); // 非活跃运行结算分段锁

    RunSnapshotCommandTracker(RunSnapshotStore store, ShadowGitSnapshotStore shadowGit,
        RunSnapshotCommandFallback fallback) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.shadowGit = shadowGit;
        this.fallback = Checks.isNotNull(fallback, "fallback 不能为空");
    }

    /** 命令还没执行时先留一份对照，后面才分得清哪些是命令改的。 */
    CommandChangeTracker.Handle beginTracked(RunSnapshotRunContext context, Path workspace, long budgetNanos,
        boolean allowShadowGit, CommandFileRecorder recorder) {
        if (context == null) {
            return CommandChangeTracker.Handle.none();
        }
        synchronized (context) {
            Path requested = workspace.toAbsolutePath().normalize();
            Checks.isTrue(RunSnapshotStore.sameWorkspace(requested, context.getWorkspace()),
                () -> new IllegalStateException("命令工作区与当前运行快照不一致"));
            context.setTrackedCommand(true);
            // 保持 bind() 记录的词法根路径，避免 macOS /var 与 /private/var 别名导致条目键不一致
            Path normalized = context.getWorkspace();
            String id = "command_" + UUID.randomUUID();
            Path directory = commandTrackingDirectory(context.getRunId(), id);
            try {
                Files.createDirectories(directory);
                // 优先记下整棵树，拿不到才逐个文件建立清单。
                CommandChangeTracker.Handle shadowHandle =
                    tryBeginShadowBaseline(context, normalized, directory, id, budgetNanos, allowShadowGit);
                if (shadowHandle != null) return shadowHandle;
                long deadline = System.nanoTime() + budgetNanos;
                CommandBaseline baseline = commandInventory(normalized, directory.resolve(RunSnapshotStore.FILES_DIR),
                    deadline, Map.of(), recorder);
                Files.writeString(directory.resolve("baseline.json"), store.getMapper().writeValueAsString(baseline));
                return new CommandChangeTracker.Handle(context.getRunId(), id);
            } catch (IOException | RuntimeException e) {
                // 没建完的目录不能留给后续恢复流程当成有效快照。
                try {
                    FileTrees.delete(directory);
                } catch (IOException cleanupFailure) {
                    log.warn("建立命令前文件基线失败后清理目录失败 {}", directory, cleanupFailure);
                }
                if (e instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new UncheckedIOException("建立命令前文件基线失败：" + RunSnapshotStore.describe(e), (IOException)e);
            }
        }
    }

    /** 同一条命令可能被多次查询，只做一次对比，把结果留给后来的请求。 */
    CommandChangeTracker.Result finish(CommandChangeTracker.Handle handle, RunSnapshotRunContext active,
        ExternalChangeSink externalChanges, CommandFileRecorder recorder) {
        if (handle == null || !handle.active()) {
            return CommandChangeTracker.Result.empty();
        }
        // 运行结束后上下文可能已经移除，仍要让同一命令的请求排队处理。
        Object finishLock = active != null ? active : finishLock(handle.runId(), handle.id());
        synchronized (finishLock) {
            Path directory = commandTrackingDirectory(handle.runId(), handle.id());
            Path resultFile = directory.resolve("result.json");
            // 先找已经算好的结果，前一次结束时可能已经清掉临时备份。
            if (Files.isRegularFile(resultFile)) return readCachedResult(directory, resultFile);
            Path baselineFile = directory.resolve("baseline.json");
            if (!Files.isRegularFile(baselineFile)) {
                pruneCommandBaseline(directory);
                return new CommandChangeTracker.Result(List.of(), false, "命令前文件基线不存在或已过期");
            }
            try {
                CommandBaseline baseline =
                    store.getMapper().readValue(Files.readString(baselineFile), CommandBaseline.class);
                Path workspace = Path.of(baseline.getWorkspace()).toAbsolutePath().normalize();
                // 按命令执行前实际保存的格式决定如何比较，不能只看现在有没有 Git。
                if (ShadowGitSnapshotStore.isValidTree(baseline.getShadowTree()) && shadowGit != null) {
                    CommandChangeTracker.Result shadowResult =
                        fallback.finishShadowCommand(handle, workspace, baseline, externalChanges);
                    Files.writeString(resultFile, store.getMapper().writeValueAsString(shadowResult));
                    return shadowResult;
                }
                CommandChangeTracker.Result result =
                    finishInventoryCommand(handle, directory, workspace, baseline, externalChanges, recorder);
                Files.writeString(resultFile, store.getMapper().writeValueAsString(result));
                return result;
            } catch (IOException | RuntimeException e) {
                CommandChangeTracker.Result result = new CommandChangeTracker.Result(List.of(), false,
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                // 失败也尽量记下来，避免下次只能看到一条“基线不存在”。
                try {
                    Files.writeString(resultFile, store.getMapper().writeValueAsString(result));
                } catch (IOException writeFailure) {
                    log.warn("写入命令差异结果文件失败 {}", resultFile, writeFailure);
                }
                return result;
            } finally {
                // 对比完只留结果，命令开始前的大份文件备份就可以释放了。
                pruneCommandBaseline(directory);
            }
        }
    }

    /** 列出工作区内能跟踪的文件，不能读取的路径另记，不能混同于已删除。 */
    CommandBaseline commandInventory(Path workspace, Path backupRoot, long deadlineNanos,
        Map<String, CommandFile> beforeFiles, CommandFileRecorder recorder) throws IOException {
        LinkedHashMap<String, CommandFile> files = new LinkedHashMap<>();
        LinkedHashSet<String> skipped = new LinkedHashSet<>();
        int[] count = {0};
        long[] backedUpBytes = {0L};
        boolean[] degraded = {false};
        Path snapshotRoot = store.getRoot();
        Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                if (!directory.equals(workspace) && (directory.toAbsolutePath().normalize().startsWith(snapshotRoot)
                    || RunSnapshotStore.COMMAND_IGNORED_DIRECTORIES.contains(directory.getFileName().toString()))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (!attributes.isRegularFile() || Files.isSymbolicLink(file)) {
                    return FileVisitResult.CONTINUE;
                }
                count[0]++;
                Checks.isTrue(count[0] <= MAX_COMMAND_FILES,
                    () -> new IOException("工作区可跟踪文件超过上限 " + MAX_COMMAND_FILES));
                String relative = workspace.relativize(file).toString().replace('\\', '/');
                if (!degraded[0] && backupRoot != null && ((count[0] - 1) & 0x1F) == 0
                    && System.nanoTime() - deadlineNanos >= 0) {
                    // 超时后降级为大小+修改时间指纹，保留完整基线范围
                    degraded[0] = true;
                }
                CommandFile before = beforeFiles.get(relative);
                // 开始时只记了大小和时间的文件，结束时也得用同一套方式比较。
                if (degraded[0] || (before != null && before.metadataOnly())) {
                    files.put(relative, new CommandFile(
                        "stat:" + attributes.size() + ":" + attributes.lastModifiedTime().toMillis(), false));
                    return FileVisitResult.CONTINUE;
                }
                Path target = backupRoot == null ? null : backupRoot.resolve(relative).normalize();
                Checks.isTrue(target == null || target.startsWith(backupRoot.normalize()),
                    () -> new IOException("非法命令基线路径"));
                try {
                    files.put(relative, recorder.record(file, attributes, target, backedUpBytes));
                } catch (IOException e) {
                    // 被占用、无权限或临时消失的文件跳过并由 finish 明确报告
                    skipped.add(relative);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                if (workspace.equals(file)) {
                    throw error;
                }
                skipped.add(workspace.relativize(file).toString().replace('\\', '/'));
                return FileVisitResult.CONTINUE;
            }
        });
        return new CommandBaseline(workspace.toString(), Map.copyOf(files), List.copyOf(skipped));
    }

    /** 能判断文件变没变和有足够空间保存原件是两回事。 */
    CommandFile defaultRecordCommandFile(Path file, BasicFileAttributes attributes, Path backupTarget,
        long[] backedUpBytes) throws IOException {
        long size = attributes.size();
        String hash = size <= MAX_COMMAND_HASH_BYTES ? RunSnapshotStore.hashIfRegularFile(file)
            : "large:" + size + ":" + attributes.lastModifiedTime().toMillis();
        boolean canBackup = backupTarget != null && size <= RunSnapshotStore.MAX_SNAPSHOT_BYTES
            && backedUpBytes[0] + size <= MAX_COMMAND_BACKUP_BYTES;
        if (!canBackup) return new CommandFile(hash, false);
        Files.createDirectories(backupTarget.getParent());
        Files.copy(file, backupTarget, StandardCopyOption.REPLACE_EXISTING);
        backedUpBytes[0] += size;
        return new CommandFile(hash, true);
    }

    /** 命令可能还在后台跑，只清理已经过期的记录。 */
    void cleanupCommandSnapshots(String runId, Path runDirectory) {
        Path commands = runDirectory.resolve(RunSnapshotStore.COMMANDS_DIR);
        if (!Files.isDirectory(commands)) return;
        try {
            Instant staleBefore = Instant.now().minusSeconds(COMMAND_BASELINE_MAX_AGE_SECONDS);
            for (Path entry : listEntries(commands)) {
                deleteIfStaleCommandEntry(entry, staleBefore);
            }
            if (listEntries(commands).isEmpty()) Files.deleteIfExists(commands);
        } catch (IOException e) {
            log.warn("清理命令快照失败 {}", runId, e);
        }
    }

    /** 有影子仓库时记录开始前的树，也保留一份 Git 状态以防结束时拿不到树。 */
    private CommandChangeTracker.Handle tryBeginShadowBaseline(RunSnapshotRunContext context, Path normalized,
        Path directory, String id, long budgetNanos, boolean allowShadowGit) throws IOException {
        if (shadowGit == null || !shadowGit.isAvailable() || budgetNanos <= 0 || !allowShadowGit) return null;
        String tree = shadowGit.captureTree(normalized).orElse(null);
        if (tree == null) return null;
        List<String> preGitStatus = WorkspaceGit.insideGitRepo(normalized)
            ? RunSnapshotCommandFallback.gitStatusPorcelainPaths(normalized, GIT_STATUS_PRE_TIMEOUT_MILLIS)
                .orElse(List.of())
            : List.of();
        CommandBaseline baseline = new CommandBaseline(normalized.toString(), Map.of(), List.of(), tree, preGitStatus,
            System.currentTimeMillis());
        Files.writeString(directory.resolve("baseline.json"), store.getMapper().writeValueAsString(baseline));
        return new CommandChangeTracker.Handle(context.getRunId(), id);
    }

    /** 复用之前算出的结果，即使结果损坏也要收掉遗留的临时备份。 */
    private CommandChangeTracker.Result readCachedResult(Path directory, Path resultFile) {
        try {
            return store.getMapper().readValue(Files.readString(resultFile), CommandChangeTracker.Result.class);
        } catch (IOException e) {
            return new CommandChangeTracker.Result(List.of(), false, "命令变更结果损坏");
        } finally {
            pruneCommandBaseline(directory);
        }
    }

    private static List<Path> listEntries(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.toList();
        }
    }

    /** 有新鲜的命令前快照说明可能还在用，暂时不要碰。 */
    private static void deleteIfStaleCommandEntry(Path entry, Instant staleBefore) throws IOException {
        Path baseline = entry.resolve("baseline.json");
        if (Files.exists(baseline) && !Files.getLastModifiedTime(baseline).toInstant().isBefore(staleBefore)) {
            return;
        }
        FileTrees.delete(entry);
    }

    /** 拿执行前后的文件清单对比，记下改动和没法可靠检查的部分。 */
    private CommandChangeTracker.Result finishInventoryCommand(CommandChangeTracker.Handle handle, Path directory,
        Path workspace, CommandBaseline baseline, ExternalChangeSink externalChanges, CommandFileRecorder recorder)
        throws IOException {
        CommandBaseline after = commandInventory(workspace, null, 0, baseline.getFiles(), recorder);
        // 任意一次读不到的文件都单独提示，不能误判成新建或删除。
        Set<String> untracked = new LinkedHashSet<>(baseline.getSkipped());
        untracked.addAll(after.getSkipped());
        Set<String> names = new LinkedHashSet<>(baseline.getFiles().keySet());
        names.addAll(after.getFiles().keySet());
        names.removeAll(untracked);
        // 比较文件指纹，备份是否成功不参与判断文件有没有变化。
        List<String> changed = names.stream()
            .filter(name -> !Objects.equals(
                baseline.getFiles().get(name) == null ? null : baseline.getFiles().get(name).getHash(),
                after.getFiles().get(name) == null ? null : after.getFiles().get(name).getHash()))
            .sorted().toList();
        changed = RunSnapshotCommandFallback.filterGitIgnored(workspace, changed);
        Path filesRoot = directory.resolve(RunSnapshotStore.FILES_DIR).normalize();
        // 撤销时需要的是命令前的内容，不能再从当前工作区取。
        for (String name : changed) {
            CommandFile before = baseline.getFiles().get(name);
            byte[] content = readInventoryBackup(filesRoot, name, before);
            externalChanges.record(handle.runId(), workspace.resolve(name),
                new SnapshotSink.FileSnapshot(before != null, content, before == null ? "" : before.getHash()));
        }
        long metadataOnlyFiles = baseline.getFiles().values().stream().filter(CommandFile::metadataOnly).count();
        String warning = appendMetadataOnlyWarning(skippedWarning(untracked), metadataOnlyFiles);
        return new CommandChangeTracker.Result(changed, true, warning);
    }

    /** 本来就没备份和备份意外丢失要区别处理，后者必须报错。 */
    private static byte[] readInventoryBackup(Path filesRoot, String name, CommandFile before) throws IOException {
        if (before == null || !before.isBackedUp()) return null;
        Path backup = filesRoot.resolve(name).normalize();
        Checks.isTrue(backup.startsWith(filesRoot) && Files.isRegularFile(backup),
            () -> new IOException("命令基线备份缺失: " + name));
        return Files.readAllBytes(backup);
    }

    /** 只看大小和时间可能漏掉等长改写，结果里要说清这个限制。 */
    private static String appendMetadataOnlyWarning(String warning, long metadataOnlyFiles) {
        if (metadataOnlyFiles <= 0) return warning;
        String prefix = warning.isBlank() ? "" : warning + "；";
        return prefix + metadataOnlyFiles + " 个文件仅按大小和修改时间检测变化，未保存原内容，可能漏报同大小、同修改时间的改动。";
    }

    /** 释放占磁盘的整仓 files/ 副本与 baseline.json，保留轻量 result.json 供同轮幂等查询。 */
    private void pruneCommandBaseline(Path directory) {
        try {
            Path files = directory.resolve(RunSnapshotStore.FILES_DIR);
            if (Files.exists(files)) {
                FileTrees.delete(files);
            }
            Files.deleteIfExists(directory.resolve("baseline.json"));
        } catch (IOException e) {
            log.warn("清理命令临时快照副本失败 {}", directory, e);
        }
    }

    private Path commandTrackingDirectory(String runId, String id) {
        Checks.isTrue(id != null && COMMAND_ID_PATTERN.matcher(id).matches(),
            () -> new IllegalArgumentException("非法命令基线标识符"));
        return store.runDirectory(runId).resolve(RunSnapshotStore.COMMANDS_DIR).resolve(id).normalize();
    }

    /** 同一条命令每次都能找到同一把锁，也不用一直保存已经结束的命令编号。 */
    private Object finishLock(String runId, String commandId) {
        int slot = Math.floorMod(Objects.hash(runId, commandId), finishLocks.length);
        return finishLocks[slot];
    }

    private static Object[] createLockStripe(int size) {
        Object[] locks = new Object[size];
        for (int i = 0; i < size; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    /** 列几个没查到的文件给用户核对，不让警告本身占满输出。 */
    private static String skippedWarning(Set<String> untracked) {
        if (untracked.isEmpty()) {
            return "";
        }
        List<String> names = untracked.stream().sorted().toList();
        String sample = String.join("、", names.subList(0, Math.min(5, names.size())));
        return untracked.size() + " 个文件读不了（被占用、无权限或临时消失），没有进入命令前文件基线，这些文件的改动不在本轮差异/回滚追踪内，不能据此认为它们没有改动：" + sample
            + (names.size() > 5 ? " 等" : "");
    }

    @FunctionalInterface
    interface CommandFileRecorder {
        CommandFile record(Path file, BasicFileAttributes attributes, Path backupTarget, long[] backedUpBytes)
            throws IOException;
    }

    @Getter
    @Setter
    static class CommandBaseline {

        private String workspace; // 工作区路径
        private Map<String, CommandFile> files = Map.of(); // 命令前文件指纹表
        private List<String> skipped = List.of(); // 扫描跳过的不可读路径
        private String shadowTree; // Shadow Git 基线树 SHA
        private List<String> beforeGitStatusPaths = List.of(); // 命令前已脏路径列表
        private long startedAtMillis; // 基线捕获时间戳

        public CommandBaseline() {
        }

        CommandBaseline(String workspace, Map<String, CommandFile> files, List<String> skipped) {
            this(workspace, files, skipped, null, List.of(), 0L);
        }

        CommandBaseline(String workspace, Map<String, CommandFile> files, List<String> skipped, String shadowTree,
            List<String> beforeGitStatusPaths, long startedAtMillis) {
            this.workspace = workspace;
            this.files = Copies.map(files);
            this.skipped = Copies.list(skipped);
            this.shadowTree = shadowTree == null || shadowTree.isBlank() ? null : shadowTree;
            this.beforeGitStatusPaths = Copies.list(beforeGitStatusPaths);
            this.startedAtMillis = startedAtMillis;
        }

        public void setFiles(Map<String, CommandFile> files) {
            this.files = Copies.map(files);
        }

        public void setSkipped(List<String> skipped) {
            this.skipped = Copies.list(skipped);
        }

        public void setShadowTree(String shadowTree) {
            this.shadowTree = shadowTree == null || shadowTree.isBlank() ? null : shadowTree;
        }

        public void setBeforeGitStatusPaths(List<String> beforeGitStatusPaths) {
            this.beforeGitStatusPaths = Copies.list(beforeGitStatusPaths);
        }
    }
}
