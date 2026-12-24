package com.pilot.server.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.server.workspace.ChangeService.RunChangeReport;
import com.pilot.server.workspace.RunSnapshotCommandTracker.CommandBaseline;
import com.pilot.server.workspace.RunSnapshotCommandTracker.CommandFileRecorder;
import com.pilot.server.workspace.RunSnapshotService.SnapshotEntry;
import com.pilot.server.workspace.RunSnapshotService.SnapshotMeta;

import lombok.extern.slf4j.Slf4j;

/**
 * 崩溃中断收敛与全绿检查点（Green Checkpoint）捕获/回滚协作者。
 */
@Slf4j
class RunSnapshotCheckpoints {

    private static final String TREE_HANDLE_PREFIX = "tree:";
    private static final String DIR_HANDLE_PREFIX = "dir:";
    private static final int MAX_GREEN_CHECKPOINT_DIRS = 24;

    private final RunSnapshotStore store; // 快照存储与路径辅助
    private final ShadowGitSnapshotStore shadowGit; // Shadow Git 对象仓
    private final RunSnapshotCommandTracker commandTracker; // 目录清点与降级基线协作者

    RunSnapshotCheckpoints(RunSnapshotStore store, ShadowGitSnapshotStore shadowGit,
        RunSnapshotCommandTracker commandTracker) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.shadowGit = shadowGit;
        this.commandTracker = Checks.isNotNull(commandTracker, "commandTracker 不能为空");
    }

    /**
     * 崩溃收敛：结合启动前捕获的 Shadow Git beforeTree 与已落盘的 files/ 备份，
     * 将进程异常中断留下的未完成运行补齐为可回退、可审阅的完整检查点。
     */
    boolean recoverInterruptedRun(String runId, Predicate<String> isActiveRun) {
        // 只补已经中断的任务，仍在写文件的任务要等它自己结束。
        if (runId == null || runId.isBlank() || isActiveRun.test(runId)) {
            return false;
        }
        SnapshotMeta meta = store.meta(runId);
        if (meta == null || meta.completed()) {
            return false;
        }
        // 至少得有一份操作前的记录，不能拿现在的文件冒充原件。
        boolean hasBeforeTree = shadowGit != null && ShadowGitSnapshotStore.isValidTree(meta.beforeTree());
        if (!hasBeforeTree && meta.files().isEmpty()) {
            return false;
        }
        Path workspace = Path.of(meta.workspace()).toAbsolutePath().normalize();
        if (!Files.isDirectory(workspace)) {
            return false;
        }
        Path directory = store.runDirectory(runId);
        Path filesDir = directory.resolve(RunSnapshotStore.FILES_DIR).normalize();
        Path completedDir = directory.resolve(RunSnapshotStore.COMPLETED_DIR).normalize();
        Map<String, SnapshotEntry> entries = new LinkedHashMap<>();
        // 先沿用中断前已经记下的文件，再对照影子仓库找漏掉的改动。
        for (SnapshotEntry existing : meta.files()) {
            entries.put(existing.path(), existing);
        }
        String afterTree = null;
        Set<String> unavailable = new LinkedHashSet<>();
        if (hasBeforeTree && shadowGit.isAvailable()) {
            afterTree = recoverFromShadowTree(workspace, meta.beforeTree(), filesDir, completedDir, entries,
                unavailable);
        }
        // 还没来得及记下完成状态的文件，用现在能读到的内容补齐。
        List<SnapshotEntry> finalized = finalizeRecoveredEntries(workspace, completedDir, entries, unavailable);
        SnapshotMeta updated = new SnapshotMeta(meta.runId(), meta.workspace(), finalized, unavailable.isEmpty(),
            meta.conflicts(), meta.beforeTree(), afterTree, true);
        try {
            store.writeMeta(directory, updated);
            RunChangeReport changes = RunSnapshotDiff.capture(updated, filesDir, completedDir, unavailable);
            store.writeChanges(directory, changes);
        } catch (IOException | RuntimeException e) {
            log.warn("保存崩溃恢复快照失败 {}", runId, e);
            return false;
        }
        // 等快照和差异都保存成功，再清理命令留下的临时备份。
        deleteCommandsDirectory(directory.resolve(RunSnapshotStore.COMMANDS_DIR));
        log.info("已收敛崩溃中断运行的快照 {}（{} 个文件，ShadowGit={}）", runId, finalized.size(), hasBeforeTree);
        return true;
    }

    private static void deleteCommandsDirectory(Path commands) {
        if (!Files.isDirectory(commands)) return;
        try {
            FileTrees.delete(commands);
        } catch (IOException e) {
            log.warn("收敛崩溃恢复快照时清理命令目录失败 {}", commands, e);
        }
    }

    /** 只统计实际补完的任务，仍在运行和已经完成的不重复处理。 */
    int recoverAllInterruptedRuns(Collection<String> runIds, Predicate<String> isActiveRun) {
        if (runIds == null || runIds.isEmpty()) {
            return 0;
        }
        int recovered = 0;
        for (String runId : runIds) {
            if (recoverInterruptedRun(runId, isActiveRun)) {
                recovered++;
            }
        }
        return recovered;
    }

    /** 捕获全绿检查点句柄：优先 Shadow Git 树，不可用时降级为受限目录副本快照。 */
    Optional<String> captureCheckpoint(Path workspace, CommandFileRecorder recorder) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return Optional.empty();
        }
        Path normalized = workspace.toAbsolutePath().normalize();
        try {
            // 能用 Git 树保存就只记树编号，不能用才另建目录备份文件。
            Optional<String> treeHandle = tryCaptureTreeCheckpoint(normalized);
            if (treeHandle.isPresent()) return treeHandle;
            String id = "cp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            Path dir = store.getRoot().resolve(RunSnapshotStore.GREEN_CHECKPOINTS_DIR).resolve(id).normalize();
            Files.createDirectories(dir);
            CommandBaseline baseline = commandTracker.commandInventory(normalized,
                dir.resolve(RunSnapshotStore.FILES_DIR),
                System.nanoTime() + RunSnapshotCommandTracker.COMMAND_BASELINE_BUDGET_NANOS, Map.of(), recorder);
            // 文件和清单都写完再清旧备份，避免新检查点不可用时先丢掉旧的。
            Files.writeString(dir.resolve("baseline.json"), store.getMapper().writeValueAsString(baseline));
            pruneGreenCheckpoints();
            return Optional.of(DIR_HANDLE_PREFIX + id);
        } catch (IOException | RuntimeException e) {
            log.debug("捕获全绿检查点快照失败 workspace={}: {}", normalized, e.getMessage());
            return Optional.empty();
        }
    }

    /** 恢复工作区至全绿检查点，并通过写前后回调同步刷新活跃运行快照；异常时安全降级返回 false。 */
    boolean restoreCheckpoint(Path workspace, String handle, CommandFileRecorder recorder, Consumer<Path> beforeWrite,
        Consumer<Path> afterWrite) {
        if (workspace == null || !Files.isDirectory(workspace) || handle == null || handle.isBlank()) {
            return false;
        }
        Path normalized = workspace.toAbsolutePath().normalize();
        try {
            // 按保存时的前缀选恢复方式，不能拿目录编号当 Git 树去查。
            if (handle.startsWith(TREE_HANDLE_PREFIX)) {
                return restoreTreeCheckpoint(normalized, handle.substring(TREE_HANDLE_PREFIX.length()), beforeWrite,
                    afterWrite);
            }
            if (handle.startsWith(DIR_HANDLE_PREFIX)) {
                return restoreDirectoryCheckpoint(normalized, handle.substring(DIR_HANDLE_PREFIX.length()), recorder,
                    beforeWrite, afterWrite);
            }
            return false;
        } catch (IOException | RuntimeException e) {
            log.warn("恢复全绿检查点 {} 失败: {}", handle, e.getMessage());
            return false;
        }
    }

    private Optional<String> tryCaptureTreeCheckpoint(Path normalized) {
        if (shadowGit == null || !shadowGit.isAvailable()) return Optional.empty();
        return shadowGit.captureTree(normalized).map(tree -> TREE_HANDLE_PREFIX + tree);
    }

    /** 把现在的文件和任务开始前的树比较，找出中断前没来得及登记的文件。 */
    private String recoverFromShadowTree(Path workspace, String beforeTree, Path filesDir, Path completedDir,
        Map<String, SnapshotEntry> entries, Set<String> unavailable) {
        String afterTree = shadowGit.captureTree(workspace).orElse(null);
        if (afterTree == null) return null;
        List<String> diffPaths = shadowGit.diffNames(workspace, beforeTree, afterTree).orElse(List.of());
        Set<String> ignored = RunSnapshotCommandFallback.gitIgnoredUntracked(workspace, diffPaths);
        for (String rel : diffPaths) {
            if (ignored.contains(rel) || entries.containsKey(rel)) continue;
            recoverSingleShadowEntry(workspace, beforeTree, filesDir, completedDir, rel, entries, unavailable);
        }
        return afterTree;
    }

    /** 补回一个文件的原件和任务结束时的副本，供之后预览或撤销。 */
    private void recoverSingleShadowEntry(Path workspace, String beforeTree, Path filesDir, Path completedDir,
        String rel, Map<String, SnapshotEntry> entries, Set<String> unavailable) {
        Path target = workspace.resolve(rel).normalize();
        try {
            if (!RunSnapshotStore.safePath(workspace, target)) return;
            // 原件从任务开始前的树里读，不能直接拿工作区的新文件来备份。
            Optional<byte[]> beforeBytes = shadowGit.readBlob(workspace, beforeTree, rel);
            boolean existed = beforeBytes.isPresent();
            String originalHash = backupShadowBlob(filesDir, rel, beforeBytes.orElse(null));
            if (existed && originalHash == null) return;
            // 结束时的内容才从磁盘取，并单独记录它的指纹。
            String completedHash = RunSnapshotStore.hashIfRegularFile(target);
            SnapshotEntry added = new SnapshotEntry(rel, existed, originalHash, completedHash);
            entries.put(rel, added);
            store.copyCompletedSnapshot(workspace, completedDir, added, completedHash, true);
        } catch (IOException e) {
            unavailable.add(rel);
            log.warn("崩溃恢复补齐 {} 快照失败", rel, e);
        }
    }

    /** 保存从树中找回的原始内容，返回的指纹对应这一份副本。 */
    private static String backupShadowBlob(Path filesDir, String rel, byte[] content) throws IOException {
        if (content == null) return null;
        Path backup = filesDir.resolve(rel).normalize();
        if (!backup.startsWith(filesDir)) return null;
        RunSnapshotStore.writeContent(backup, content);
        return RunSnapshotStore.hash(content);
    }

    /** 中断前已经记下完成状态的文件直接保留，其余逐个补录。 */
    private List<SnapshotEntry> finalizeRecoveredEntries(Path workspace, Path completedDir,
        Map<String, SnapshotEntry> entries, Set<String> unavailable) {
        List<SnapshotEntry> finalized = new ArrayList<>(entries.size());
        for (SnapshotEntry entry : entries.values()) {
            if (entry.completedHash() != null) {
                finalized.add(entry);
                continue;
            }
            try {
                // 文件可能属于另一个登记过的根目录，不能一律相对主工作区取。
                Path rootDir = RunSnapshotStore.entryRoot(workspace, entry);
                Path target = RunSnapshotStore.entryTarget(workspace, entry);
                String completedHash = target.startsWith(rootDir) ? RunSnapshotStore.hashIfRegularFile(target) : null;
                SnapshotEntry done =
                    new SnapshotEntry(entry.path(), entry.existed(), entry.originalHash(), completedHash, entry.root());
                finalized.add(done);
                store.copyCompletedSnapshot(workspace, completedDir, done, completedHash, true);
            } catch (IOException e) {
                // 个别文件读不到时保留原条目，同时标明它的完成状态不可靠。
                unavailable.add(entry.path());
                finalized.add(entry);
                log.warn("崩溃恢复读取 {} 完成态指纹失败", entry.path(), e);
            }
        }
        return finalized;
    }

    /** 按两个时刻的 Git 树找出差异，只还原发生过变化的文件。 */
    private boolean restoreTreeCheckpoint(Path workspace, String targetTree, Consumer<Path> beforeWrite,
        Consumer<Path> afterWrite) throws IOException {
        if (!ShadowGitSnapshotStore.isValidTree(targetTree) || shadowGit == null || !shadowGit.isAvailable()) {
            return false;
        }
        Optional<String> currentTree = shadowGit.captureTree(workspace);
        if (currentTree.isEmpty()) {
            return false;
        }
        // 树编号相同，整个工作区已经是目标状态，不必重写文件。
        if (targetTree.equals(currentTree.get())) {
            return true;
        }
        Optional<List<String>> diffOpt = shadowGit.diffNames(workspace, targetTree, currentTree.get());
        if (diffOpt.isEmpty()) {
            return false;
        }
        for (String rel : diffOpt.get()) {
            Path target = workspace.resolve(rel).normalize();
            if (!RunSnapshotStore.safePath(workspace, target)) {
                log.warn("全绿检查点回滚拒绝不安全路径: {}", rel);
                return false;
            }
            // 目标树里没有的文件是后来加的，还原时要删掉。
            Optional<byte[]> blob = shadowGit.readBlob(workspace, targetTree, rel);
            beforeWrite.accept(target);
            RunSnapshotStore.writeContent(target, blob.orElse(null));
            afterWrite.accept(target);
        }
        return true;
    }

    /** 没有影子仓库时，靠检查点保存的清单和文件副本恢复。 */
    private boolean restoreDirectoryCheckpoint(Path workspace, String rawId, CommandFileRecorder recorder,
        Consumer<Path> beforeWrite, Consumer<Path> afterWrite) throws IOException {
        String id = RunSnapshotStore.sanitize(rawId);
        Path dir = store.getRoot().resolve(RunSnapshotStore.GREEN_CHECKPOINTS_DIR).resolve(id).normalize();
        Path baselineFile = dir.resolve("baseline.json");
        if (!Files.isRegularFile(baselineFile)) {
            return false;
        }
        CommandBaseline saved = store.getMapper().readValue(Files.readString(baselineFile), CommandBaseline.class);
        CommandBaseline currentInv = commandTracker.commandInventory(workspace, null, 0, saved.getFiles(), recorder);
        // 两次中有一次没能检查的路径都不能动，读不到并不等于文件不存在。
        Set<String> skipped = new LinkedHashSet<>(saved.getSkipped());
        skipped.addAll(currentInv.getSkipped());
        // 合并前后两份文件名，才能同时找出新增和删除的文件。
        Set<String> allPaths = new LinkedHashSet<>(saved.getFiles().keySet());
        allPaths.addAll(currentInv.getFiles().keySet());
        allPaths.removeAll(skipped);
        Path filesDir = dir.resolve(RunSnapshotStore.FILES_DIR).normalize();
        for (String rel : allPaths) {
            if (Objects.equals(saved.getFiles().get(rel), currentInv.getFiles().get(rel))) continue;
            if (!restoreSingleDirectoryEntry(workspace, filesDir, rel, saved.getFiles().containsKey(rel), beforeWrite,
                afterWrite)) {
                return false;
            }
        }
        return true;
    }

    /** 需要恢复旧文件却找不到备份时，不能按检查点里没有这个文件处理。 */
    private static boolean restoreSingleDirectoryEntry(Path workspace, Path filesDir, String rel,
        boolean existedInBackup, Consumer<Path> beforeWrite, Consumer<Path> afterWrite) throws IOException {
        Path target = workspace.resolve(rel).normalize();
        if (!RunSnapshotStore.safePath(workspace, target)) return false;
        byte[] content = null;
        if (existedInBackup) {
            content = readDirectoryBackup(filesDir, rel);
            if (content == null) return false;
        }
        beforeWrite.accept(target);
        RunSnapshotStore.writeContent(target, content);
        afterWrite.accept(target);
        return true;
    }

    private static byte[] readDirectoryBackup(Path filesDir, String rel) throws IOException {
        Path backup = filesDir.resolve(rel).normalize();
        if (!backup.startsWith(filesDir) || !Files.isRegularFile(backup)) return null;
        return Files.readAllBytes(backup);
    }

    /** 检查点目录超过保留数量时，从最早的开始清理。 */
    private void pruneGreenCheckpoints() {
        Path base = store.getRoot().resolve(RunSnapshotStore.GREEN_CHECKPOINTS_DIR);
        if (!Files.isDirectory(base)) {
            return;
        }
        try (Stream<Path> entries = Files.list(base)) {
            List<Path> sorted = entries.filter(Files::isDirectory).sorted(Comparator.comparing(path -> {
                try {
                    return Files.getLastModifiedTime(path).toInstant();
                } catch (IOException e) {
                    // 拿不到修改时间的目录先排到最前面。
                    return Instant.EPOCH;
                }
            })).toList();
            int excess = sorted.size() - MAX_GREEN_CHECKPOINT_DIRS;
            for (int i = 0; i < excess; i++) {
                FileTrees.delete(sorted.get(i));
            }
        } catch (IOException e) {
            log.debug("清理旧全绿检查点目录失败: {}", e.getMessage());
        }
    }
}
