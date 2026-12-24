package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.pilot.kit.util.Checks;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;

/**
 * 工作区快照归档与还原工具，支持普通目录、Git 仓库和 linked worktree 的跨平台导出与物化。
 */
final class WorkspaceArchive {

    static final String DIRECTORY = "_workspaces"; // 备份内工作区归档根目录名
    static final String HEAD = "refs/heads/pilot-head"; // 归档 bundle 中的当前提交引用
    static final String BASELINE = "refs/heads/pilot-baseline"; // 归档 bundle 中的基线提交引用

    private static final String[] STATUS =
        {"status", "--porcelain=v1", "--no-renames", "--untracked-files=all", "-z"}; // 机器可读 Git 状态命令参数
    private static final String[] INDEX_DIFF =
        {"diff", "--cached", "--binary", "--full-index", "--no-color", "--no-ext-diff", "--no-textconv", "HEAD", "--"}; // 暂存区二进制差异参数

    @Getter
    @Setter
    static class Workspace {

        private String path; // 工作区原始路径
        private String kind; // 工作区类型（directory / git / worktree）
        private String id; // 归档唯一标识
        private String base; // worktree 对应的主仓路径
        private String branch; // 备份时的分支名
        private String baseline; // 基线提交哈希
        private String head; // 当前 HEAD 提交哈希
        private boolean included; // 是否已随本次备份打包

        Workspace() {
        }

        Workspace(String path, String kind, String id, String base, String branch, String baseline, String head,
            boolean included) {
            this.path = path;
            this.kind = kind;
            this.id = id;
            this.base = base;
            this.branch = branch;
            this.baseline = baseline;
            this.head = head;
            this.included = included;
        }

        boolean linked() {
            return "worktree".equals(kind);
        }

        boolean git() {
            return linked() || "git".equals(kind);
        }

        Path archive(Path backup) throws IOException {
            return backup.resolve(DIRECTORY).resolve(BackupManifest.relative(id));
        }
    }

    @Getter
    @Setter
    @EqualsAndHashCode
    private static class FileItem {

        private String path; // 相对工作区根目录的可移植路径
        private boolean directory; // 是否为目录项
        private String link; // 符号链接目标路径（普通文件/目录为空串）
        private boolean executable; // POSIX 属主可执行标记

        FileItem() {
        }

        FileItem(String path, boolean directory, String link, boolean executable) {
            this.path = path;
            this.directory = directory;
            this.link = link;
            this.executable = executable;
        }
    }

    private WorkspaceArchive() {
    }

    static List<Workspace> capture(PilotDataDir data, Path staging, Set<String> paths, List<Path> selections,
        ObjectMapper mapper) throws IOException {
        Map<String, Workspace> entries = new LinkedHashMap<>();
        for (String path : paths) {
            entries.put(path, new Workspace(path, "directory", "", "", "", "", "", false));
        }
        List<GitWorktrees.Meta> registrations = new GitWorktrees(data).registrations();
        for (var meta : registrations) {
            entries.put(meta.path(), new Workspace(meta.path(), "worktree", meta.id(), meta.base(), meta.branch(),
                meta.commit(), "", false));
        }
        Set<Path> seen = new HashSet<>();
        Path dataRoot = DataDirectoryLock.canonical(data.root());
        for (Path selection : selections) {
            Path root = DataDirectoryLock.canonical(selection);
            Path worktrees = dataRoot.resolve("worktrees");
            Checks.isTrue(
                Files.isDirectory(root) && root.getParent() != null
                    && (!root.startsWith(dataRoot) || (root.startsWith(worktrees) && !root.equals(worktrees))),
                () -> new IOException("不能导出此工作区目录：" + selection));
            if (!seen.add(root)) continue;
            Workspace workspace = findKnownWorkspace(entries, root);
            String stored =
                workspace == null ? selection.toAbsolutePath().normalize().toString() : workspace.getPath();
            if (workspace == null || !workspace.linked()) {
                workspace = new Workspace(stored,
                    Files.exists(root.resolve(".git"), LinkOption.NOFOLLOW_LINKS) ? "git" : "directory",
                    UUID.randomUUID().toString(), "", "", "", "", true);
            }
            entries.put(stored, export(root, dataRoot, staging, workspace, mapper));
        }
        return List.copyOf(entries.values());
    }

    private static Workspace findKnownWorkspace(Map<String, Workspace> entries, Path root) throws IOException {
        Workspace workspace = null;
        for (Workspace known : entries.values()) {
            if (!DataDirectoryLock.canonical(Path.of(known.getPath())).equals(root)) continue;
            if (workspace == null || known.linked()) workspace = known;
        }
        return workspace;
    }

    private static Workspace export(Path root, Path dataRoot, Path staging, Workspace entry, ObjectMapper mapper)
        throws IOException {
        Path archive = Files.createDirectories(entry.archive(staging));
        Workspace exported = exportGitMetadata(root, archive, entry);
        Map<Path, FileItem> files = inventory(root, dataRoot, entry.git());
        Path payload = Files.createDirectory(archive.resolve("tree"));
        for (var file : files.entrySet()) {
            FileItem item = file.getValue();
            if (!item.isDirectory() && item.getLink().isEmpty()) {
                Path destination = payload.resolve(BackupManifest.relative(item.getPath()));
                Files.createDirectories(destination.getParent());
                Files.copy(file.getKey(), destination, LinkOption.NOFOLLOW_LINKS);
            }
        }
        Files.writeString(archive.resolve("tree.json"), mapper.writeValueAsString(List.copyOf(files.values())));
        // 复核导出期间工作树文件、字节内容与 Git 状态均未漂移
        Checks.isTrue(files.equals(inventory(root, dataRoot, entry.git())),
            () -> new IOException("导出期间工作区文件列表或类型发生变化：" + root));
        for (var file : files.entrySet()) {
            FileItem item = file.getValue();
            Checks.isTrue(
                item.isDirectory() || !item.getLink().isEmpty()
                    || Files.mismatch(file.getKey(), payload.resolve(BackupManifest.relative(item.getPath()))) == -1,
                () -> new IOException("导出期间工作区文件发生变化：" + file.getKey()));
        }
        Checks.isTrue(
            !entry.git() || (exported.getHead().equals(gitText(root, "rev-parse", "--verify", "HEAD"))
                && Arrays.equals(gitBytes(root, STATUS), Files.readAllBytes(archive.resolve("status")))
                && sameIndex(root, archive.resolve("index.patch"))),
            () -> new IOException("导出期间 Git 状态发生变化：" + root));
        return exported;
    }

    private static Workspace exportGitMetadata(Path root, Path archive, Workspace entry) throws IOException {
        if (!entry.git()) return entry;
        String head = gitText(root, "rev-parse", "--verify", "HEAD");
        String branch = entry.linked() ? entry.getBranch() : gitText(root, "rev-parse", "--abbrev-ref", "HEAD");
        String baseline = entry.linked() ? entry.getBaseline() : head;
        Workspace exported = new Workspace(entry.getPath(), entry.getKind(), entry.getId(), entry.getBase(), branch,
            baseline, head, true);
        Checks.isTrue(
            gitBytes(root, "ls-files", "--unmerged", "-z").length == 0
                && gitText(root, "ls-files", "--stage").lines().noneMatch(line -> line.startsWith("160000 ")),
            () -> new IOException("工作区含有合并冲突或子模块，请先处理再导出：" + root));
        Files.write(archive.resolve("status"), gitBytes(root, STATUS));
        git(root, archive.resolve("index.patch"), INDEX_DIFF);
        bundle(root, archive, exported);
        return exported;
    }

    private static boolean sameIndex(Path root, Path snapshot) throws IOException {
        Path check = Files.createTempFile("pilot-git-index-", ".patch");
        try {
            git(root, check, INDEX_DIFF);
            return Files.mismatch(snapshot, check) == -1;
        } finally {
            Files.deleteIfExists(check);
        }
    }

    private static void bundle(Path root, Path archive, Workspace workspace) throws IOException {
        Path scratch = Files.createTempDirectory(archive.getParent(), ".git-bundle-");
        try {
            gitText(scratch, "init", "--bare", "--template=");
            gitText(scratch, "fetch", "--no-tags", "--", root.toString(), workspace.getHead() + ":" + HEAD);
            Path base = workspace.linked() ? Path.of(workspace.getBase()) : root;
            gitText(scratch, "fetch", "--no-tags", "--", base.toString(), workspace.getBaseline() + ":" + BASELINE);
            gitText(scratch, "bundle", "create", archive.resolve("history.bundle").toString(), HEAD, BASELINE);
        } finally {
            // Git for Windows 给临时仓库中的对象设置只读属性，删除前需要解除
            clearWindowsReadOnlyObjects(scratch);
            BackupManifest.deleteTree(scratch);
        }
    }

    private static void clearWindowsReadOnlyObjects(Path scratch) throws IOException {
        Path objects = scratch.resolve("objects");
        if (!Files.isDirectory(objects, LinkOption.NOFOLLOW_LINKS)
            || !Files.getFileStore(scratch).supportsFileAttributeView(DosFileAttributeView.class)) {
            return;
        }
        List<Path> objectFiles;
        try (var files = Files.find(objects, Integer.MAX_VALUE, (path, attrs) -> attrs.isRegularFile())) {
            objectFiles = files.toList();
        }
        for (Path file : objectFiles) {
            var dos = Files.getFileAttributeView(file, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (dos.readAttributes().isReadOnly()) dos.setReadOnly(false);
        }
    }

    private static Map<Path, FileItem> inventory(Path root, Path data, boolean git) throws IOException {
        if (git) return inventoryGit(root, data);
        Map<Path, FileItem> result = new LinkedHashMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (dir.equals(data) || dir.getFileName().toString().equals(".pilot-maintenance")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (!dir.equals(root)) add(root, result, dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                add(root, result, file);
                return FileVisitResult.CONTINUE;
            }
        });
        return result;
    }

    private static Map<Path, FileItem> inventoryGit(Path root, Path data) throws IOException {
        Map<Path, FileItem> result = new LinkedHashMap<>();
        String listed = new String(gitBytes(root, "ls-files", "-z", "--cached", "--others", "--exclude-standard"),
            StandardCharsets.UTF_8);
        for (String name : listed.split("\0")) {
            if (name.isEmpty()) continue;
            Path path = root.resolve(BackupManifest.relative(name));
            if (!path.startsWith(data) || root.startsWith(data)) add(root, result, path);
        }
        return result;
    }

    private static void add(Path root, Map<Path, FileItem> result, Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return; // Git 记录了仍在索引中、工作树已删除的文件
        }
        Path relative = root.relativize(path);
        validateWorkspacePath(relative);
        for (Path parent = path.getParent(); !parent.equals(root); parent = parent.getParent()) {
            Checks.isTrue(!Files.isSymbolicLink(parent), () -> new IOException("工作区路径的父目录包含符号链接：" + path));
        }
        String link = "";
        boolean directory = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
        boolean executable = false;
        if (Files.isSymbolicLink(path)) {
            Path target = Files.readSymbolicLink(path);
            checkLink(root, path, target);
            link = BackupManifest.portable(target);
        } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            executable = Files.getFileAttributeView(path, PosixFileAttributeView.class) != null
                && Files.getPosixFilePermissions(path).contains(PosixFilePermission.OWNER_EXECUTE);
        } else {
            Checks.isTrue(directory, () -> new IOException("工作区包含非常规文件：" + path));
        }
        result.put(path, new FileItem(BackupManifest.portable(relative), directory, link, executable));
    }

    static void materialize(Path archive, Path target, ObjectMapper mapper) throws IOException {
        JsonNode tree = mapper.readTree(Files.readString(archive.resolve("tree.json")));
        Checks.isTrue(tree.isArray(), () -> new IOException("工作区文件清单无效"));
        Files.createDirectories(target);
        // 先创建常规文件与目录，最后再建立符号链接避免提前穿越
        List<FileItem> links = new ArrayList<>();
        for (JsonNode node : tree) {
            materializeEntry(archive, target, mapper.treeToValue(node, FileItem.class), links);
        }
        for (FileItem item : links) {
            Path file = target.resolve(BackupManifest.relative(item.getPath()));
            Path link = Path.of(item.getLink());
            checkLink(target, file, link);
            for (Path parent = file.getParent(); !parent.equals(target); parent = parent.getParent()) {
                Checks.isTrue(!Files.isSymbolicLink(parent), () -> new IOException("工作区链接的父目录是符号链接：" + file));
            }
            Files.createDirectories(file.getParent());
            try {
                Files.createSymbolicLink(file, link);
            } catch (IOException | UnsupportedOperationException e) {
                throw new IOException("目标文件系统无法建立工作区符号链接：" + file, e);
            }
        }
    }

    private static void materializeEntry(Path archive, Path target, FileItem item, List<FileItem> links)
        throws IOException {
        Path relative = BackupManifest.relative(item.getPath());
        validateWorkspacePath(relative);
        Path file = target.resolve(relative);
        if (!item.getLink().isEmpty()) {
            links.add(item);
            return;
        }
        if (item.isDirectory()) {
            Files.createDirectories(file);
            return;
        }
        Files.createDirectories(file.getParent());
        Checks.isTrue(BackupManifest.regularFile(archive.resolve("tree"), relative),
            () -> new IOException("缺少工作区文件：" + relative));
        Files.copy(archive.resolve("tree").resolve(relative), file);
        restoreExecutableFlag(file, item.isExecutable());
    }

    private static void restoreExecutableFlag(Path file, boolean executable) throws IOException {
        if (!executable || Files.getFileAttributeView(file, PosixFileAttributeView.class) == null) return;
        var permissions = Files.getPosixFilePermissions(file);
        permissions.add(PosixFilePermission.OWNER_EXECUTE);
        Files.setPosixFilePermissions(file, permissions);
    }

    private static void validateWorkspacePath(Path relative) throws IOException {
        BackupManifest.relative(BackupManifest.portable(relative));
        for (Path part : relative) {
            Checks.isTrue(!part.toString().equalsIgnoreCase(".git") && !part.toString().equals(".pilot-maintenance"),
                () -> new IOException("工作区包含嵌套 Git 元数据或维护目录：" + relative));
        }
    }

    private static void checkLink(Path root, Path file, Path target) throws IOException {
        Path resolved = file.getParent().resolve(target).normalize();
        Checks.isTrue(!target.isAbsolute() && resolved.startsWith(root),
            () -> new IOException("工作区符号链接指向选定目录之外：" + file));
        if (!resolved.equals(root)) {
            validateWorkspacePath(root.relativize(resolved));
        }
    }

    static void restoreIndex(Path archive, Path target) throws IOException {
        Path index = archive.resolve("index.patch");
        if (Files.size(index) > 0) {
            gitText(target, "apply", "--cached", "--binary", "--", index.toString());
        }
    }

    static void verifyStatus(Path archive, Path target) throws IOException {
        Checks.isTrue(Arrays.equals(Files.readAllBytes(archive.resolve("status")), gitBytes(target, STATUS)),
            () -> new IOException("恢复后的 Git 状态与备份不一致：" + target));
    }

    static void restoreIntentToAdd(Path archive, Path target) throws IOException {
        for (String entry : Files.readString(archive.resolve("status")).split("\0")) {
            if (entry.startsWith(" A ")) {
                String name = entry.substring(3);
                validateWorkspacePath(BackupManifest.relative(name));
                gitText(target, "add", "--intent-to-add", "--", name);
            }
        }
    }

    static String gitText(Path root, String... args) throws IOException {
        return new String(gitBytes(root, args), StandardCharsets.UTF_8).strip();
    }

    private static byte[] gitBytes(Path root, String... args) throws IOException {
        Path output = Files.createTempFile("pilot-git-", ".out");
        try {
            git(root, output, args);
            return Files.readAllBytes(output);
        } finally {
            Files.deleteIfExists(output);
        }
    }

    private static void git(Path root, Path output, String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of("git", "--no-optional-locks", "-C", root.toString(), "-c",
            "core.autocrlf=false", "-c", "core.quotepath=false", "-c", "core.longpaths=true", "-c", "gc.auto=0"));
        command.addAll(List.of(args));
        Path errors = Files.createTempFile("pilot-git-", ".err");
        try {
            command.addAll(4,
                List.of("-c", "core.hooksPath=" + errors.resolveSibling(errors.getFileName() + "-hooks")));
            ProcessBuilder builder =
                new ProcessBuilder(command).redirectOutput(output.toFile()).redirectError(errors.toFile());
            builder.environment().put("GIT_LFS_SKIP_SMUDGE", "1");
            for (String variable : List.of("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR")) {
                builder.environment().remove(variable);
            }
            Process child = builder.start();
            waitForGitProcess(child, args[0]);
            String errorText = Files.readString(errors).strip();
            Checks.isTrue(child.exitValue() == 0, () -> new IOException("Git " + args[0] + " 失败：" + errorText));
        } finally {
            Files.deleteIfExists(errors);
        }
    }

    private static void waitForGitProcess(Process child, String subcommand) throws IOException {
        try {
            if (child.waitFor(120, TimeUnit.SECONDS)) return;
            child.destroyForcibly();
            throw new IOException("Git 操作超时：" + subcommand);
        } catch (InterruptedException e) {
            child.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Git 操作中断", e);
        }
    }
}
