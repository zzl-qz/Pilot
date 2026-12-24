package com.pilot.server.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.server.workspace.RunSnapshotService.QuotaPurgeResult;
import com.pilot.server.workspace.RunSnapshotService.SnapshotUsage;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 运行快照目录的按龄清理、容量配额回收、定向删除与占用统计协作者。
 */
@Slf4j
class RunSnapshotRetention {

    private final RunSnapshotStore store; // 快照存储与路径辅助

    RunSnapshotRetention(RunSnapshotStore store) {
        this.store = Checks.isNotNull(store, "store 不能为空");
    }

    /** 删除指定已结束运行的快照目录（跳过当前仍在运行中的上下文），返回实际删除数。 */
    int deleteRuns(Collection<String> runIds, Predicate<String> isActiveRun) {
        Path root = store.getRoot();
        if (runIds == null || runIds.isEmpty() || !Files.isDirectory(root)) {
            return 0;
        }
        int removed = 0;
        for (String runId : runIds) {
            if (runId == null || runId.isBlank() || isActiveRun.test(runId)) {
                continue;
            }
            String safeName = RunSnapshotStore.sanitize(runId);
            if (isReservedDir(safeName)) {
                continue;
            }
            Path directory = root.resolve(safeName).normalize();
            if (!directory.startsWith(root) || directory.equals(root) || !Files.isDirectory(directory)) {
                continue;
            }
            try {
                FileTrees.delete(directory);
                removed++;
            } catch (IOException | RuntimeException e) {
                log.warn("删除运行快照失败 {}", directory, e);
            }
        }
        return removed;
    }

    /** 删除最后修改时间早于 {@code cutoff} 且未受保护的运行快照，返回删掉的运行数。 */
    int purgeOlderThan(Instant cutoff, Set<String> protectedRunIds) {
        Path root = store.getRoot();
        if (!Files.isDirectory(root)) return 0;
        List<Path> dirs;
        try (Stream<Path> entries = Files.list(root)) {
            dirs = entries.filter(Files::isDirectory).toList();
        } catch (IOException e) {
            log.warn("遍历快照目录失败: {}", root, e);
            return 0;
        }
        int removed = 0;
        for (Path directory : dirs) {
            if (purgeDirectoryIfOlder(directory, cutoff, protectedRunIds)) removed++;
        }
        return removed;
    }

    /** 按最旧优先压减目录总占用至 {@code maxBytes} 以内；始终跳过受保护运行与最新一条快照。 */
    QuotaPurgeResult purgeToMaxBytes(long maxBytes, Predicate<String> isProtectedRun,
        Supplier<AutoCloseable> deleteScope) {
        Path root = store.getRoot();
        if (maxBytes <= 0 || !Files.isDirectory(root)) return new QuotaPurgeResult(0, 0L, 0L);
        Predicate<String> protectedCheck = isProtectedRun == null ? runId -> false : isProtectedRun;
        Supplier<AutoCloseable> scopeSupplier = deleteScope == null ? () -> () -> {
        } : deleteScope;
        List<Path> dirs;
        try (Stream<Path> entries = Files.list(root)) {
            dirs = entries.filter(Files::isDirectory).toList();
        } catch (IOException e) {
            log.warn("遍历快照目录失败: {}", root, e);
            return new QuotaPurgeResult(0, 0L, 0L);
        }
        List<SnapshotDirEntry> candidates = new ArrayList<>();
        long totalBytes = 0L;
        for (Path directory : dirs) {
            SnapshotDirEntry inspected = inspectSnapshotDir(directory);
            if (inspected == null) continue;
            totalBytes += inspected.getBytes();
            candidates.add(inspected);
        }
        if (totalBytes <= maxBytes || candidates.size() <= 1) return new QuotaPurgeResult(0, 0L, totalBytes);
        candidates.sort(Comparator.comparing(SnapshotDirEntry::getModified)
            .thenComparing(entry -> entry.getDirectory().getFileName().toString()));
        // 至少保留最新一条已完成快照，确保用户刚跑完的一轮仍可撤销
        Path newestDirectory = candidates.get(candidates.size() - 1).getDirectory();
        int removed = 0;
        long reclaimed = 0L;
        for (SnapshotDirEntry entry : candidates) {
            if (totalBytes <= maxBytes) break;
            if (entry.getDirectory().equals(newestDirectory)) continue;
            AutoCloseable guard = scopeSupplier.get();
            if (guard == null) break;
            if (!deleteCandidateIfUnprotected(entry, guard, protectedCheck)) continue;
            totalBytes = Math.max(0L, totalBytes - entry.getBytes());
            reclaimed += entry.getBytes();
            removed++;
        }
        return new QuotaPurgeResult(removed, reclaimed, totalBytes);
    }

    /** 统计当前快照目录的总占用字节数与运行目录数。 */
    SnapshotUsage snapshotUsage() {
        Path root = store.getRoot();
        if (!Files.isDirectory(root)) return new SnapshotUsage(0L, 0);
        long totalBytes = 0L;
        int runs = 0;
        try (Stream<Path> entries = Files.list(root)) {
            for (Path dir : entries.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                runs++;
                totalBytes += RunSnapshotStore.directorySize(dir);
            }
        } catch (IOException e) {
            log.debug("统计快照占用失败: {}", root, e);
        }
        return new SnapshotUsage(totalBytes, runs);
    }

    private boolean purgeDirectoryIfOlder(Path directory, Instant cutoff, Set<String> protectedRunIds) {
        String dirName = directory.getFileName().toString();
        if (isReservedDir(dirName)) return false;
        try {
            Path metaFile = directory.resolve(RunSnapshotStore.META_FILE);
            String runId = Files.isRegularFile(metaFile) ? store.readMeta(metaFile).runId() : dirName;
            if (protectedRunIds.contains(runId)
                || !Files.getLastModifiedTime(directory).toInstant().isBefore(cutoff)) {
                return false;
            }
            FileTrees.delete(directory);
            return true;
        } catch (IOException | RuntimeException e) {
            log.warn("清理快照 {} 失败", directory, e);
            return false;
        }
    }

    private SnapshotDirEntry inspectSnapshotDir(Path directory) {
        String dirName = directory.getFileName().toString();
        if (isReservedDir(dirName)) return null;
        try {
            Path metaFile = directory.resolve(RunSnapshotStore.META_FILE);
            String runId = Files.isRegularFile(metaFile) ? store.readMeta(metaFile).runId() : dirName;
            Instant modified = Files.getLastModifiedTime(directory).toInstant();
            return new SnapshotDirEntry(directory, runId, modified, RunSnapshotStore.directorySize(directory));
        } catch (IOException | RuntimeException e) {
            log.warn("统计快照 {} 占用失败", directory, e);
            return null;
        }
    }

    private static boolean deleteCandidateIfUnprotected(SnapshotDirEntry entry, AutoCloseable guard,
        Predicate<String> protectedCheck) {
        try (guard) {
            if (protectedCheck.test(entry.getRunId())) return false;
            FileTrees.delete(entry.getDirectory());
            return true;
        } catch (Exception e) {
            log.warn("按容量配额清理快照 {} 失败", entry.getDirectory(), e);
            return false;
        }
    }

    private static boolean isReservedDir(String dirName) {
        return RunSnapshotStore.UNDO_DIR.equals(dirName) || RunSnapshotStore.INTERNAL_SHADOW_DIR.equals(dirName);
    }

    @Getter
    private static class SnapshotDirEntry {

        private final Path directory; // 快照目录路径
        private final String runId; // 运行标识
        private final Instant modified; // 目录最后修改时间
        private final long bytes; // 目录占用字节数

        SnapshotDirEntry(Path directory, String runId, Instant modified, long bytes) {
            this.directory = directory;
            this.runId = runId;
            this.modified = modified;
            this.bytes = bytes;
        }
    }
}
