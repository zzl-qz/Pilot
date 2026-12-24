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
 * 跟踪哪些文件的内容会影响验收。继承来的修改要保留，本轮改完又还原的文件则要区别处理。
 * 用这些文件算出版本号，检查时才能知道代码后来有没有变。
 */
class GoalExecutionWorkspaceTracker {

    private final Path root; // 规范化工作区根目录
    private final Set<String> changedPaths = new ConcurrentSkipListSet<>(); // 本任务涉及的变更路径（有序线程安全）
    private final Set<String> inheritedChangedPaths; // 续跑开始时继承自上一轮的变更路径
    private Supplier<Set<String>> restoredPaths = Set::of; // 本轮写前快照净零还原路径查询

    /** 续跑时从任务记录和之前的文件编辑里找回已经动过哪些文件。 */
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

    /** 同一目录可能有不同写法，统一换成相对项目根目录的路径再记录命令。 */
    String commandWorkdir(String value) {
        try {
            return root.relativize(root.resolve(value).normalize()).toString().replace('\\', '/');
        } catch (RuntimeException invalid) {
            return value;
        }
    }

    /** 合并历史和本轮修改，滤掉本轮已经还原的文件。 */
    Set<String> effectiveChangedPaths(TaskControlService.Execution state) {
        Set<String> restored = restoredInCurrentRun();
        Set<String> effective = new LinkedHashSet<>();
        changedPaths.stream().filter(path -> !isRestoredCurrentRunPath(path, restored)).forEach(effective::add);
        state.changedPaths().stream().filter(path -> !isRestoredCurrentRunPath(path, restored)).forEach(effective::add);
        return effective;
    }

    /** 从已知改动和编辑记录两处查，避免独立复核时漏看之前动过的代码。 */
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

    /** 既检查刚刚改动的文件，也要检查之前几轮留下的代码改动。 */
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

    /** 用文件名和内容一起判断版本，删除文件也要留下区别于空文件的标记。 */
    private void hashTrackedFile(MessageDigest digest, Path realRoot, String name, Set<String> restored)
        throws IOException {
        if (isRestoredCurrentRunPath(name, restored) || isEphemeralRuntimePath(name)) return;
        Path file = root.resolve(name).normalize();
        digest.update(name.getBytes(StandardCharsets.UTF_8));
        if (!file.startsWith(root) || !Files.exists(file)) {
            digest.update("[missing]".getBytes(StandardCharsets.UTF_8));
            return;
        }
        // 再看一次真实路径，不能顺着项目里的链接去读外面的文件。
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

    /** 本轮还原只撤销这轮的修改，之前几轮留下的改动仍在验收范围内。 */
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
