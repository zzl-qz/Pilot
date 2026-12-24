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
        if (runId == null || runId.isBlank() || isActiveRun.test(runId)) {
            return false;
        }
        SnapshotMeta meta = store.meta(runId);
        if (meta == null || meta.completed()) {
            return false;
        }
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
        for (SnapshotEntry existing : meta.files()) {
            entries.put(existing.path(), existing);
        }
        String afterTree = null;
        Set<String> unavailable = new LinkedHashSet<>();
        if (hasBeforeTree && shadowGit.isAvailable()) {
            afterTree = recoverFromShadowTree(workspace, meta.beforeTree(), filesDir, completedDir, entries,
                unavailable);
        }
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
            Optional<String> treeHandle = tryCaptureTreeCheckpoint(normalized);
            if (treeHandle.isPresent()) return treeHandle;
            String id = "cp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            Path dir = store.getRoot().resolve(RunSnapshotStore.GREEN_CHECKPOINTS_DIR).resolve(id).normalize();
            Files.createDirectories(dir);
            CommandBaseline baseline = commandTracker.commandInventory(normalized,
                dir.resolve(RunSnapshotStore.FILES_DIR),
                System.nanoTime() + RunSnapshotCommandTracker.COMMAND_BASELINE_BUDGET_NANOS, Map.of(), recorder);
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

    private void recoverSingleShadowEntry(Path workspace, String beforeTree, Path filesDir, Path completedDir,
        String rel, Map<String, SnapshotEntry> entries, Set<String> unavailable) {
        Path target = workspace.resolve(rel).normalize();
        try {
            if (!RunSnapshotStore.safePath(workspace, target)) return;
            Optional<byte[]> beforeBytes = shadowGit.readBlob(workspace, beforeTree, rel);
            boolean existed = beforeBytes.isPresent();
            String originalHash = backupShadowBlob(filesDir, rel, beforeBytes.orElse(null));
            if (existed && originalHash == null) return;
            String completedHash = RunSnapshotStore.hashIfRegularFile(target);
            SnapshotEntry added = new SnapshotEntry(rel, existed, originalHash, completedHash);
            entries.put(rel, added);
            store.copyCompletedSnapshot(workspace, completedDir, added, completedHash, true);
        } catch (IOException e) {
            unavailable.add(rel);
            log.warn("崩溃恢复补齐 {} 快照失败", rel, e);
        }
    }

    private static String backupShadowBlob(Path filesDir, String rel, byte[] content) throws IOException {
        if (content == null) return null;
        Path backup = filesDir.resolve(rel).normalize();
        if (!backup.startsWith(filesDir)) return null;
        RunSnapshotStore.writeContent(backup, content);
        return RunSnapshotStore.hash(content);
    }

    private List<SnapshotEntry> finalizeRecoveredEntries(Path workspace, Path completedDir,
        Map<String, SnapshotEntry> entries, Set<String> unavailable) {
        List<SnapshotEntry> finalized = new ArrayList<>(entries.size());
        for (SnapshotEntry entry : entries.values()) {
            if (entry.completedHash() != null) {
                finalized.add(entry);
                continue;
            }
            try {
                Path rootDir = RunSnapshotStore.entryRoot(workspace, entry);
                Path target = RunSnapshotStore.entryTarget(workspace, entry);
                String completedHash = target.startsWith(rootDir) ? RunSnapshotStore.hashIfRegularFile(target) : null;
                SnapshotEntry done =
                    new SnapshotEntry(entry.path(), entry.existed(), entry.originalHash(), completedHash, entry.root());
                finalized.add(done);
                store.copyCompletedSnapshot(workspace, completedDir, done, completedHash, true);
            } catch (IOException e) {
                unavailable.add(entry.path());
                finalized.add(entry);
                log.warn("崩溃恢复读取 {} 完成态指纹失败", entry.path(), e);
            }
        }
        return finalized;
    }

    private boolean restoreTreeCheckpoint(Path workspace, String targetTree, Consumer<Path> beforeWrite,
        Consumer<Path> afterWrite) throws IOException {
        if (!ShadowGitSnapshotStore.isValidTree(targetTree) || shadowGit == null || !shadowGit.isAvailable()) {
            return false;
        }
        Optional<String> currentTree = shadowGit.captureTree(workspace);
        if (currentTree.isEmpty()) {
            return false;
        }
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
            Optional<byte[]> blob = shadowGit.readBlob(workspace, targetTree, rel);
            beforeWrite.accept(target);
            RunSnapshotStore.writeContent(target, blob.orElse(null));
            afterWrite.accept(target);
        }
        return true;
    }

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
        Set<String> skipped = new LinkedHashSet<>(saved.getSkipped());
        skipped.addAll(currentInv.getSkipped());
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
