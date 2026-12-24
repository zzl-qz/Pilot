package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 工作区恢复规划与暂存重建协作器，负责校验目标位置、重建 Git/worktree 并回绑登记元数据。
 */
class WorkspaceRestore {

    private static final Set<String> SUPPORTED_KINDS = Set.of("directory", "git", "worktree"); // 支持的工作区归档类型
    private static final Pattern WORKSPACE_ID_PATTERN = Pattern.compile("(wt_)?[a-f0-9-]{8,36}"); // 归档工作区标识格式

    private final List<WorkspaceArchive.Workspace> workspaces; // 清单声明的工作区条目
    private final Map<String, Path> requested; // 调用方显式指定的工作区目标路径映射
    private final ObjectMapper mapper; // JSON 编解码器

    /** 读入备份里登记的工作区，和这次用户要求恢复的目录分开保存。 */
    WorkspaceRestore(JsonNode manifest, Map<String, Path> requested, ObjectMapper mapper) throws IOException {
        Checks.isNotNull(manifest, "manifest 不能为空");
        Checks.isNotNull(requested, "requested 不能为空");
        this.requested = Map.copyOf(requested);
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        List<WorkspaceArchive.Workspace> entries = new ArrayList<>();
        for (JsonNode node : manifest.path("workspaces")) {
            var workspace = mapper.treeToValue(node, WorkspaceArchive.Workspace.class);
            // 只有实际打包的工作区需要凭编号去找归档，外部目录可以只记路径。
            Checks.isTrue(
                workspace.getPath() != null && !workspace.getPath().isBlank()
                    && SUPPORTED_KINDS.contains(workspace.getKind())
                    && (!workspace.isIncluded() || WORKSPACE_ID_PATTERN.matcher(workspace.getId()).matches()),
                () -> new IOException("备份工作区清单无效"));
            entries.add(workspace);
        }
        this.workspaces = List.copyOf(entries);
    }

    /** 预检时分别说明哪些目录能沿用、哪些还得提供路径、哪些会实际恢复。 */
    List<String> inspect(Path backup, Path data, Path database, Path attachments, RestorePaths paths)
        throws IOException {
        List<String> notices = new ArrayList<>();
        for (var workspace : workspaces) {
            String mapped = paths.relocate(workspace.getPath());
            // 没带文件的工作区只能查看目标位置是否已有目录。
            if (!workspace.isIncluded()) {
                notices.add((directoryExists(mapped) ? "沿用工作区 " : "需另行提供工作区 ") + mapped);
                continue;
            }
            Path archive = workspace.archive(backup);
            requireArchive(archive, workspace);
            // 备份里有文件也得用户选好新位置，不能默认写回原处。
            if (!requested.containsKey(workspace.getPath())) {
                notices.add("已打包工作区，指定新路径后可恢复 " + workspace.getPath());
                continue;
            }
            Path target = requested.get(workspace.getPath());
            checkTarget(target, data, database, attachments, backup);
            validateLinkedTarget(workspace, target, data, database, attachments, backup);
            notices.add("将恢复工作区 " + workspace.getPath() + " → " + target);
        }
        return List.copyOf(notices);
    }

    void retainExistingLocations(Map<String, Path> mappings) throws IOException {
        for (var workspace : workspaces) {
            retainLocation(mappings, workspace.getPath());
            retainLocation(mappings, workspace.getBase());
        }
    }

    /** 先在临时位置还原，等目录换到最终位置后再修复工作树引用并核对状态。 */
    RestoreSwap.Check stage(Path backup, Path data, Path stagedData, RestorePaths paths, String id,
        List<RestoreSwap.Step> steps, List<Path> temporary) throws IOException {
        Map<Path, Path> stages = new LinkedHashMap<>();
        Map<Path, Path> repair = new LinkedHashMap<>();
        Map<Path, Path> verify = new LinkedHashMap<>();
        // 先还原普通仓库/目录，再基于主仓挂载 linked worktree
        for (var workspace : workspaces.stream().filter(WorkspaceArchive.Workspace::isIncluded)
            .filter(item -> requested.containsKey(item.getPath()))
            .sorted(Comparator.comparing(WorkspaceArchive.Workspace::linked)).toList()) {
            stageWorkspace(workspace, backup, data, stagedData, id, stages, steps, temporary, repair, verify);
        }
        rebind(data, stagedData, paths);
        return () -> {
            for (var item : repair.entrySet()) {
                WorkspaceArchive.gitText(item.getValue(), "worktree", "repair", item.getKey().toString());
            }
            for (var item : verify.entrySet()) {
                WorkspaceArchive.verifyStatus(item.getValue(), item.getKey());
            }
        };
    }

    /** 工作树依赖基础仓库，恢复时要给两者分别指定互不包含的目录。 */
    private void validateLinkedTarget(WorkspaceArchive.Workspace workspace, Path target, Path data, Path database,
        Path attachments, Path backup) throws IOException {
        if (!workspace.linked()) return;
        Path base = Checks.isNotNull(requested.get(workspace.getBase()),
            () -> new IOException("恢复 Git worktree 需要同时映射其基础仓库：" + workspace.getBase()));
        checkTarget(base, data, database, attachments, backup);
        Checks.isTrue(!target.startsWith(base) && !base.startsWith(target),
            () -> new IOException("Git worktree 与基础仓库的恢复路径重叠"));
    }

    private void retainLocation(Map<String, Path> mappings, String original) throws IOException {
        if (original.isBlank() || requested.containsKey(original) || !directoryExists(original)) return;
        Path existing = Path.of(original);
        if (existing.isAbsolute()) mappings.putIfAbsent(original, DataDirectoryLock.canonical(existing));
    }

    /** 为每个选中的工作区准备一个副本，全部准备好再统一切换。 */
    private void stageWorkspace(WorkspaceArchive.Workspace workspace, Path backup, Path data, Path stagedData, String id,
        Map<Path, Path> stages, List<RestoreSwap.Step> steps, List<Path> temporary, Map<Path, Path> repair,
        Map<Path, Path> verify) throws IOException {
        Path target = requested.get(workspace.getPath());
        Checks.isTrue(!stages.containsKey(target), () -> new IOException("多个工作区不能恢复到同一目录：" + target));
        Path staged = createStage(target, data, stagedData, id, stages, steps, temporary);
        Path archive = workspace.archive(backup);
        // 独立仓库可以直接初始化，关联工作树得先找到它的基础仓库。
        if (workspace.linked()) {
            stageLinkedWorktree(workspace, target, staged, archive, data, stagedData, id, stages, steps, temporary,
                repair);
        } else if (workspace.git()) {
            stageGitRepository(workspace, staged, archive);
        }
        // 先还原提交和暂存区，再铺工作区文件，保留用户没暂存的改动。
        restoreGitHeadAndIndex(workspace, staged, archive);
        WorkspaceArchive.materialize(archive, staged, mapper);
        finalizeGitWorkspace(workspace, target, staged, archive, verify);
    }

    /** 工作树先挂在临时仓库下，记住最终位置以便切换后修复引用。 */
    private void stageLinkedWorktree(WorkspaceArchive.Workspace workspace, Path target, Path staged, Path archive,
        Path data, Path stagedData, String id, Map<Path, Path> stages, List<RestoreSwap.Step> steps,
        List<Path> temporary, Map<Path, Path> repair) throws IOException {
        Path base = requested.get(workspace.getBase());
        Path stagedBase = ensureStagedBase(base, archive, data, stagedData, id, stages, steps, temporary);
        fetch(stagedBase, archive, WorkspaceArchive.HEAD);
        Files.createDirectories(staged.getParent());
        WorkspaceArchive.gitText(stagedBase, "worktree", "add", "--detach", "--no-checkout", staged.toString(),
            WorkspaceArchive.HEAD);
        repair.put(target, base);
    }

    /** 多个工作树复用同一份基础仓库，缺少时才用备份里的起点提交重建。 */
    private static Path ensureStagedBase(Path base, Path archive, Path data, Path stagedData, String id,
        Map<Path, Path> stages, List<RestoreSwap.Step> steps, List<Path> temporary) throws IOException {
        Path existing = stages.get(base);
        if (existing != null) return existing;
        Path stagedBase = createStage(base, data, stagedData, id, stages, steps, temporary);
        Files.createDirectories(stagedBase);
        WorkspaceArchive.gitText(stagedBase, "init", "--template=");
        fetch(stagedBase, archive, WorkspaceArchive.BASELINE);
        WorkspaceArchive.gitText(stagedBase, "checkout", "--force", "-B", "pilot-restored",
            WorkspaceArchive.BASELINE);
        return stagedBase;
    }

    /** 原来直接停在某个提交的仓库，恢复后也不替它新建分支。 */
    private static void stageGitRepository(WorkspaceArchive.Workspace workspace, Path staged, Path archive)
        throws IOException {
        Files.createDirectories(staged);
        WorkspaceArchive.gitText(staged, "init", "--template=");
        fetch(staged, archive, WorkspaceArchive.HEAD);
        if ("HEAD".equals(workspace.getBranch())) {
            WorkspaceArchive.gitText(staged, "update-ref", "--no-deref", "HEAD", WorkspaceArchive.HEAD);
            return;
        }
        WorkspaceArchive.gitText(staged, "branch", "--", workspace.getBranch(), WorkspaceArchive.HEAD);
        WorkspaceArchive.gitText(staged, "symbolic-ref", "HEAD", "refs/heads/" + workspace.getBranch());
    }

    /** 先确认提交和备份一致，再以这个提交为起点还原当时暂存的改动。 */
    private static void restoreGitHeadAndIndex(WorkspaceArchive.Workspace workspace, Path staged, Path archive)
        throws IOException {
        if (!workspace.git()) return;
        Checks.isTrue(workspace.getHead().equals(WorkspaceArchive.gitText(staged, "rev-parse", "--verify", "HEAD")),
            () -> new IOException("工作区的备份提交与清单不匹配：" + workspace.getPath()));
        WorkspaceArchive.gitText(staged, "read-tree", "HEAD");
        WorkspaceArchive.restoreIndex(archive, staged);
    }

    private static void finalizeGitWorkspace(WorkspaceArchive.Workspace workspace, Path target, Path staged,
        Path archive, Map<Path, Path> verify) throws IOException {
        if (!workspace.git()) return;
        WorkspaceArchive.restoreIntentToAdd(archive, staged);
        WorkspaceArchive.verifyStatus(archive, staged);
        verify.put(target, archive);
    }

    /** 普通目录只需文件清单，Git 仓库还要有历史、暂存区补丁和状态记录。 */
    private static void requireArchive(Path archive, WorkspaceArchive.Workspace workspace) throws IOException {
        List<String> files =
            workspace.git() ? List.of("tree.json", "history.bundle", "index.patch", "status") : List.of("tree.json");
        for (String file : files) {
            Checks.isTrue(Files.isRegularFile(archive.resolve(file), LinkOption.NOFOLLOW_LINKS),
                () -> new IOException("工作区备份文件缺失：" + archive.resolve(file)));
        }
    }

    /** 工作区只能还原到尚未占用的目录，也不能跟备份或数据库相互覆盖。 */
    private static void checkTarget(Path target, Path data, Path database, Path attachments, Path source)
        throws IOException {
        Checks.isTrue(
            !target.equals(data) && !data.startsWith(target) && !target.startsWith(data.resolve("backups"))
                && !target.startsWith(database) && !database.startsWith(target) && !target.startsWith(attachments)
                && !attachments.startsWith(target) && !source.startsWith(target) && !target.startsWith(source)
                && !Files.exists(target, LinkOption.NOFOLLOW_LINKS),
            () -> new IOException("导入工作区需要独立且尚未使用的目标目录：" + target));
    }

    private static void fetch(Path target, Path archive, String ref) throws IOException {
        WorkspaceArchive.gitText(target, "fetch", "--no-tags", "--", archive.resolve("history.bundle").toString(),
            "+" + ref + ":" + ref);
    }

    /** 数据目录里面的工作区跟着整体切换，外面的要单独安排移动和回滚。 */
    private static Path createStage(Path target, Path data, Path stagedData, String id, Map<Path, Path> stages,
        List<RestoreSwap.Step> steps, List<Path> temporary) throws IOException {
        for (Path other : stages.keySet()) {
            Checks.isTrue(!target.startsWith(other) && !other.startsWith(target),
                () -> new IOException("工作区恢复路径相互重叠：" + target));
        }
        Path staged;
        if (target.startsWith(data)) {
            staged = stagedData.resolve(data.relativize(target));
        } else {
            Path control = DataDirectoryLock.control(target);
            Path folder = Files.createDirectories(control.resolve("staging-" + id));
            staged = folder.resolve(target.getFileName());
            temporary.add(folder);
            // 目标目录为新目录，回滚只需移回本次暂存区
            steps.add(new RestoreSwap.Step(target.toString(), staged.toString(),
                control.resolve("unused-" + id).toString(), false));
        }
        stages.put(target, staged);
        return staged;
    }

    /** 按新位置重新登记工作树，连指回基础仓库的路径也要改。 */
    private void rebind(Path data, Path stagedData, RestorePaths paths) throws IOException {
        GitWorktrees registry = new GitWorktrees(new PilotDataDir(stagedData.toString()));
        for (var meta : registry.registrations()) {
            String newPath = paths.relocate(meta.path());
            String newBase = paths.relocate(meta.base());
            copyWorktreeIfManaged(newPath, data, stagedData);
            registry
                .restoreRegistration(new GitWorktrees.Meta(meta.id(), newPath, newBase, meta.branch(), meta.commit()));
        }
    }

    /** 只把 Pilot 数据目录里托管的工作树复制到新目录，外部工作树留在原位。 */
    private static void copyWorktreeIfManaged(String newPath, Path data, Path stagedData) throws IOException {
        if (!directoryExists(newPath)) return;
        Path tree = Path.of(newPath).toAbsolutePath().normalize();
        if (!tree.startsWith(data.resolve("worktrees"))) return;
        Path staged = stagedData.resolve(data.relativize(tree));
        if (!Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) RestoreService.copyTree(tree, staged);
    }

    private static boolean directoryExists(String path) {
        try {
            return Files.isDirectory(Path.of(path));
        } catch (RuntimeException e) {
            return false;
        }
    }
}
