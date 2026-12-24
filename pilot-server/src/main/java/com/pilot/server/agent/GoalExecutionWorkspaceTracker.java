package com.pilot.server.agent;

import static com.pilot.server.agent.GoalExecutionSupport.isCodePath;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.Supplier;

import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.TaskControlService;

/**
 * 工作区净改动路径与源码版本指纹追踪器：区分本轮续跑继承路径与写前快照净零还原路径，
 * 过滤临时/运行态文件后输出稳定的 SHA-256 源码版本指纹。
 */
class GoalExecutionWorkspaceTracker {

    private final Path root; // 规范化工作区根目录
    private final Set<String> changedPaths = new ConcurrentSkipListSet<>(); // 本任务涉及的变更路径（有序线程安全）
    private final Set<String> inheritedChangedPaths; // 续跑开始时继承自上一轮的变更路径
    private Supplier<Set<String>> restoredPaths = Set::of; // 本轮写前快照净零还原路径查询

    GoalExecutionWorkspaceTracker(Path root, TaskControlService.TaskContract initialTask) {
        this.root = Checks.isNotNull(root, "root 不能为空").toAbsolutePath().normalize();
        if (initialTask != null && initialTask.execution() != null) {
            addChangedPaths(initialTask.execution().changedPaths());
            initialTask.execution().evidence().stream().filter(e -> ToolNames.FILE_EDITS.contains(e.tool()))
                .map(TaskControlService.Evidence::target).filter(p -> !p.isBlank()).forEach(changedPaths::add);
        }
        this.inheritedChangedPaths = Set.copyOf(changedPaths);
    }

    Path root() {
        return root;
    }

    void setRestoredPaths(Supplier<Set<String>> restoredPaths) {
        this.restoredPaths = restoredPaths == null ? Set::of : restoredPaths;
    }

    void addChangedPaths(Collection<String> paths) {
        if (paths == null) {
            return;
        }
        for (String path : paths) {
            if (path != null && !path.isBlank()) {
                changedPaths.add(path.strip());
            }
        }
    }

    List<String> snapshotChangedPaths() {
        return List.copyOf(changedPaths);
    }

    String commandWorkdir(String value) {
        try {
            return root.relativize(root.resolve(value).normalize()).toString().replace('\\', '/');
        } catch (RuntimeException invalid) {
            return value;
        }
    }

    Set<String> effectiveChangedPaths(TaskControlService.Execution state) {
        Set<String> restored = restoredInCurrentRun();
        Set<String> effective = new LinkedHashSet<>();
        changedPaths.stream().filter(path -> !isRestoredCurrentRunPath(path, restored)).forEach(effective::add);
        state.changedPaths().stream().filter(path -> !isRestoredCurrentRunPath(path, restored)).forEach(effective::add);
        return effective;
    }

    Set<String> effectiveSubstantiveCodePaths(TaskControlService.Execution state) {
        Set<String> restored = restoredInCurrentRun();
        Set<String> paths = new LinkedHashSet<>();
        effectiveChangedPaths(state).stream().filter(GoalExecutionSupport::isCodePath).forEach(paths::add);
        state.evidence().stream()
            .filter(e -> ToolNames.FILE_EDITS.contains(e.tool()) && isCodePath(e.target())
                && !isRestoredCurrentRunPath(e.target(), restored) && GoalEvidence.successfulEvidence(e))
            .map(TaskControlService.Evidence::target).forEach(paths::add);
        return paths;
    }

    boolean hasVerifiableCodeChanges(TaskControlService.Execution state) {
        Set<String> restored = restoredInCurrentRun();
        if (changedPaths.stream().filter(path -> !isRestoredCurrentRunPath(path, restored))
            .anyMatch(GoalExecutionSupport::isCodePath)) {
            return true;
        }
        return state.changedPaths().stream().filter(path -> !isRestoredCurrentRunPath(path, restored))
            .anyMatch(GoalExecutionSupport::isCodePath)
            || state.evidence().stream().anyMatch(e -> ToolNames.FILE_EDITS.contains(e.tool()) && isCodePath(e.target())
                && !isRestoredCurrentRunPath(e.target(), restored) && GoalEvidence.successfulEvidence(e));
    }

    /** 只哈希本任务实际净改动的文件；本轮新建后又删除或按原字节还原的路径不推进版本，删除原有文件仍标脏。 */
    String sourceVersion() {
        try {
            Set<String> restored = restoredInCurrentRun();
            MessageDigest digest = Sha256.newDigest();
            Path realRoot = root.toRealPath();
            for (String name : changedPaths) {
                hashTrackedFile(digest, realRoot, name, restored);
            }
            return Sha256.finishHex(digest);
        } catch (Exception e) {
            return GoalEvidence.hash("unavailable:" + e.getClass().getSimpleName() + ":" + changedPaths);
        }
    }

    private void hashTrackedFile(MessageDigest digest, Path realRoot, String name, Set<String> restored)
        throws IOException {
        if (isRestoredCurrentRunPath(name, restored) || isEphemeralRuntimePath(name)) return;
        Path file = root.resolve(name).normalize();
        digest.update(name.getBytes(StandardCharsets.UTF_8));
        if (!file.startsWith(root) || !Files.exists(file)) {
            digest.update("[missing]".getBytes(StandardCharsets.UTF_8));
            return;
        }
        Path real = file.toRealPath();
        if (!real.startsWith(realRoot) || !Files.isRegularFile(real)) return;
        Sha256.update(digest, real);
    }

    private Set<String> restoredInCurrentRun() {
        try {
            Set<String> restored = restoredPaths.get();
            return restored == null ? Set.of() : restored;
        } catch (RuntimeException ignored) {
            return Set.of();
        }
    }

    private boolean isEphemeralRuntimePath(String path) {
        return !inheritedChangedPaths.contains(path)
            && (VerificationCheck.isLocalRuntimeConfigPath(path) || VerificationCheck.scratchToken(path) != null);
    }

    private boolean isRestoredCurrentRunPath(String path, Set<String> restored) {
        if (restored.isEmpty() || inheritedChangedPaths.contains(path)) {
            return false;
        }
        String normalized = path.replace('\\', '/');
        if (restored.contains(path) || restored.contains(normalized)) {
            return true;
        }
        return normalized.startsWith("./") && restored.contains(normalized.substring(2));
    }
}
