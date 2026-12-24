package com.pilot.server.workspace;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.pilot.server.workspace.RunSnapshotService.SnapshotEntry;

import lombok.Getter;
import lombok.Setter;

/**
 * 单次活跃运行的快照上下文：维护工作区与附加目录映射、路径解析、已写哈希与冲突集合。
 */
@Getter
@Setter
class RunSnapshotRunContext {

    private final String runId; // 运行标识
    private final Path workspace; // 主工作区词法路径
    private final Path canonicalWorkspace; // 主工作区真实路径
    private final Path directory; // 本轮快照目录
    private final List<ExtraRoot> extraRoots; // 附加允许写入目录列表
    private final Set<String> recorded = new LinkedHashSet<>(); // 已登记写前快照的文件键集合
    private final List<SnapshotEntry> entries = new ArrayList<>(); // 本轮快照条目列表
    private final Map<String, String> writtenHashes = new LinkedHashMap<>(); // 工具写入后已确认的哈希表
    private final Set<String> conflicts = new LinkedHashSet<>(); // 轮内检出的外部修改冲突集合
    private boolean completed; // 本轮是否完整落盘
    private boolean finished; // finish() 是否已执行
    private boolean trackedCommand; // 本轮是否追踪过命令执行
    private String beforeTree; // 运行前 Shadow Git 树 SHA
    private volatile CompletableFuture<Optional<String>> baseline; // 后台捕获中的运行前基线
    private String afterTree; // 运行后 Shadow Git 树 SHA

    RunSnapshotRunContext(String runId, Path workspace, Path canonicalWorkspace, Path directory,
        List<ExtraRoot> extraRoots) {
        this.runId = runId;
        this.workspace = workspace;
        this.canonicalWorkspace = canonicalWorkspace;
        this.directory = directory;
        this.extraRoots = List.copyOf(extraRoots);
    }

    static RunSnapshotRunContext create(String runId, Path workspace, Path directory, List<Path> extraRoots) {
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        Path canonicalWorkspace = RunSnapshotStore.canonicalizeRoot(workspace);
        return new RunSnapshotRunContext(runId, normalizedWorkspace, canonicalWorkspace, directory,
            normalizeExtraRoots(canonicalWorkspace, extraRoots));
    }

    private static List<ExtraRoot> normalizeExtraRoots(Path canonicalWorkspace, List<Path> extraRoots) {
        if (extraRoots == null || extraRoots.isEmpty()) return List.of();
        List<ExtraRoot> normalizedExtra = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        seen.add(canonicalWorkspace);
        for (Path raw : extraRoots) {
            if (raw == null) continue;
            Path normalized = raw.toAbsolutePath().normalize();
            Path canonical = RunSnapshotStore.canonicalizeRoot(raw);
            if (seen.add(canonical)) normalizedExtra.add(new ExtraRoot(normalized, canonical));
        }
        return normalizedExtra;
    }

    SnapshotEntry findEntry(String key) {
        for (SnapshotEntry candidate : entries) {
            if (candidate.path().equals(key)) {
                return candidate;
            }
        }
        return null;
    }

    ResolvedTarget resolveTarget(Path absolute) {
        Path relative = relativeWithinWorkspace(absolute);
        if (relative != null && !relative.toString().isEmpty()) {
            return new ResolvedTarget(relative.toString().replace('\\', '/'), null);
        }
        if (extraRoots.isEmpty()) {
            return null;
        }
        Path canonical = RunSnapshotStore.canonicalizeFile(absolute);
        for (ExtraRoot extra : extraRoots) {
            Path extraRel = null;
            if (absolute.startsWith(extra.getRoot())) {
                extraRel = extra.getRoot().relativize(absolute);
            } else if (canonical.startsWith(extra.getCanonical())) {
                extraRel = extra.getCanonical().relativize(canonical);
            }
            if (extraRel != null && !extraRel.toString().isEmpty()) {
                Path target = extra.getRoot().resolve(extraRel).normalize();
                return new ResolvedTarget(target.toString().replace('\\', '/'), extra.getRoot().toString());
            }
        }
        return null;
    }

    private Path relativeWithinWorkspace(Path absolute) {
        if (absolute.startsWith(workspace)) {
            return workspace.relativize(absolute);
        }
        Path canonical = RunSnapshotStore.canonicalizeFile(absolute);
        if (canonical.startsWith(canonicalWorkspace)) {
            return canonicalWorkspace.relativize(canonical);
        }
        return null;
    }

    @Getter
    static class ExtraRoot {

        private final Path root; // 规范化附加根目录
        private final Path canonical; // 解析符号链接后的真实根目录

        ExtraRoot(Path root, Path canonical) {
            this.root = root;
            this.canonical = canonical;
        }
    }

    @Getter
    static class ResolvedTarget {

        private final String key; // 快照条目键（主工作区为相对路径，附加目录为规范化绝对路径）
        private final String root; // 所属附加目录根（主工作区为 null）

        ResolvedTarget(String key, String root) {
            this.key = key;
            this.root = root;
        }
    }
}
