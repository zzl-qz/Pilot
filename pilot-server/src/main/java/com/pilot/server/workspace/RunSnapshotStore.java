package com.pilot.server.workspace;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.core.message.Message;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.server.workspace.ChangeService.RunChangeReport;
import com.pilot.server.workspace.RunSnapshotService.ConversationCheckpoint;
import com.pilot.server.workspace.RunSnapshotService.RunSelection;
import com.pilot.server.workspace.RunSnapshotService.SnapshotEntry;
import com.pilot.server.workspace.RunSnapshotService.SnapshotMeta;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 运行快照存储与路径安全协作者：封装目录布局、JSON 持久化、完成态副本留存及路径边界校验。
 */
@Slf4j
class RunSnapshotStore {

    static final String META_FILE = "meta.json";
    static final String CHANGES_FILE = "changes.json";
    static final String CONVERSATION_FILE = "conversation.json";
    static final String FILES_DIR = "files";
    static final String COMPLETED_DIR = "completed"; // 轮末完成态副本目录，避免后续磁盘改动冲掉本轮差异
    static final String COMMANDS_DIR = "commands";
    static final String UNDO_DIR = "_undo";
    static final String GREEN_CHECKPOINTS_DIR = "_green-checkpoints";
    static final String INTERNAL_SHADOW_DIR = "_shadow-git";
    static final long MAX_SNAPSHOT_BYTES = 8L * 1024 * 1024; // 单文件备份上限，避免超大产物打满磁盘

    static final Set<String> COMMAND_IGNORED_DIRECTORIES = Set.of(".git", ".pilot", ".gradle", ".idea", ".vscode",
        ".next", ".nuxt", ".turbo", ".cache", "coverage", "node_modules", "target", "build", "dist", "out",
        "__pycache__", ".pytest_cache", ".mypy_cache", ".ruff_cache", ".venv", "venv", ".analysis", ".parcel-cache",
        ".pnpm-store", ".yarn", "profiles", ".pilot-eval", ".pilot-maintenance");

    private static final Pattern UNSAFE_ID_CHAR = Pattern.compile("[^A-Za-z0-9._-]");

    @Getter
    private final ObjectMapper mapper; // JSON 编解码器
    @Getter
    private final Path root; // 快照存储根目录

    RunSnapshotStore(ObjectMapper mapper, Path root) {
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.root = Checks.isNotNull(root, "root 不能为空").toAbsolutePath().normalize();
    }

    Path runDirectory(String runId) {
        return root.resolve(sanitize(runId));
    }

    Path undoFile(String sessionId) {
        return root.resolve(UNDO_DIR).resolve(sanitize(sessionId) + ".json").normalize();
    }

    /** 把消息、计划和这次选用的模式一起保存，续跑时才能接回原来的任务。 */
    void saveConversation(String runId, List<Message> messages, List<PlanItem> plan, String mode, String skill,
        RunSelection selection) {
        Path directory = runDirectory(runId);
        try {
            Files.createDirectories(directory);
            String normalizedMode = mode == null || mode.isBlank() ? null : mode.strip();
            String normalizedSkill = skill == null || skill.isBlank() ? null : skill.strip();
            ConversationCheckpoint checkpoint = new ConversationCheckpoint(List.copyOf(messages), List.copyOf(plan),
                normalizedMode, normalizedSkill, selection);
            Files.writeString(directory.resolve(CONVERSATION_FILE), mapper.writeValueAsString(checkpoint));
        } catch (IOException e) {
            throw new UncheckedIOException("保存消息检查点失败", e);
        }
    }

    /** 没有消息检查点可以从头开始，已有记录读坏了则要让调用方知道。 */
    ConversationCheckpoint conversation(String runId) {
        Path file = runDirectory(runId).resolve(CONVERSATION_FILE);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return mapper.readValue(Files.readString(file), ConversationCheckpoint.class);
        } catch (IOException e) {
            throw new UncheckedIOException("读取消息检查点失败", e);
        }
    }

    /** 区分从未留过快照和快照清单读取失败。 */
    SnapshotMeta meta(String runId) {
        Path metaFile = runDirectory(runId).resolve(META_FILE);
        if (!Files.isRegularFile(metaFile)) {
            return null;
        }
        try {
            return readMeta(metaFile);
        } catch (IOException e) {
            throw new UncheckedIOException("读取快照元数据失败", e);
        }
    }

    /** 兼容旧快照缺失 recovered 字段：按事件回放口径将缺失原始布尔读成 false。 */
    SnapshotMeta readMeta(Path metaFile) throws IOException {
        return mapper.readerFor(SnapshotMeta.class).without(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .readValue(Files.readString(metaFile));
    }

    void writeMeta(Path directory, SnapshotMeta meta) throws IOException {
        writeContent(directory.resolve(META_FILE), mapper.writeValueAsBytes(meta));
    }

    /** 差异报告里的任务编号也得对得上，不能只看文件放在哪个目录。 */
    RunChangeReport changes(String runId) {
        Path file = runDirectory(runId).resolve(CHANGES_FILE);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            RunChangeReport report = mapper.readValue(Files.readString(file), RunChangeReport.class);
            return runId.equals(report.runId()) ? report : null;
        } catch (IOException e) {
            throw new UncheckedIOException("读取本轮差异失败", e);
        }
    }

    void writeChanges(Path directory, RunChangeReport changes) throws IOException {
        writeContent(directory.resolve(CHANGES_FILE), mapper.writeValueAsBytes(changes));
    }

    /**
     * 另存本轮完成时的文件内容副本，避免事后磁盘改动把这一轮的差异统计归零。
     *
     * @param replace 写完立刻留存时覆盖旧副本；轮末补存时保留写入当下已留存的那一份
     */
    void copyCompletedSnapshot(Path workspace, Path completedDir, SnapshotEntry entry, String completedHash,
        boolean replace) {
        Path normalizedCompleted = completedDir.toAbsolutePath().normalize();
        Path target = storagePath(normalizedCompleted, entry);
        if (target.equals(normalizedCompleted) || !target.startsWith(normalizedCompleted)) {
            return;
        }
        try {
            // 文件已经删除时，旧副本也要清掉，免得预览显示上次的内容。
            if (completedHash == null) {
                Files.deleteIfExists(target);
                return;
            }
            // 收尾补副本时不能盖掉工具刚写完就存下的版本。
            if (!replace && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            // 只从这条记录所属的根目录取普通文件，大文件留给后续按指纹核对。
            Path rootDir = entryRoot(workspace, entry);
            Path source = entryTarget(workspace, entry);
            if (!source.startsWith(rootDir) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                || Files.size(source) > MAX_SNAPSHOT_BYTES) {
                return;
            }
            Files.createDirectories(target.getParent());
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.debug("保存 {} 的完成态副本失败", entry.path(), e);
        }
    }

    static Path entryRoot(Path primaryWorkspace, SnapshotEntry entry) {
        return entry.root() == null ? primaryWorkspace : Path.of(entry.root()).toAbsolutePath().normalize();
    }

    /** 主工作区的文件记相对路径，额外目录中的文件记绝对路径。 */
    static Path entryTarget(Path primaryWorkspace, SnapshotEntry entry) {
        return entry.root() == null ? primaryWorkspace.resolve(entry.path()).normalize()
            : Path.of(entry.path()).toAbsolutePath().normalize();
    }

    /** 不同工作区可能都有同名文件，额外目录的备份要按各自的根目录分开存。 */
    static Path storagePath(Path baseDir, SnapshotEntry entry) {
        Path normalizedBase = baseDir.toAbsolutePath().normalize();
        if (entry.root() == null) {
            return normalizedBase.resolve(entry.path()).normalize();
        }
        Path extraRoot = Path.of(entry.root()).toAbsolutePath().normalize();
        Path target = Path.of(entry.path()).toAbsolutePath().normalize();
        if (!target.startsWith(extraRoot) || target.equals(extraRoot)) {
            return normalizedBase;
        }
        String rel = extraRoot.relativize(target).toString().replace('\\', '/');
        String bucket = Sha256.hex(extraRoot.toString().getBytes(StandardCharsets.UTF_8)).substring(0, 16);
        return normalizedBase.resolve("_extra").resolve(bucket).resolve(rel).normalize();
    }

    /** 能找到实际目录时消除路径别名，取不到时先保留规范化的绝对路径。 */
    static Path canonicalizeRoot(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (IOException e) {
            return normalized;
        }
    }

    /** 新文件还没创建时读不到真实路径，可以先查父目录，再接上文件名。 */
    static Path canonicalizeFile(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            Path parent = normalized.getParent();
            Path name = normalized.getFileName();
            if (parent != null && name != null) {
                return canonicalizeRoot(parent).resolve(name).normalize();
            }
            return normalized;
        }
    }

    /** 识别平台路径别名（例如 macOS /var 与 /private/var），不改写快照记录的词法工作区根。 */
    static boolean sameWorkspace(Path left, Path right) {
        if (left.equals(right)) {
            return true;
        }
        try {
            return Files.isSameFile(left, right);
        } catch (IOException e) {
            return false;
        }
    }

    /** 恢复前先排除工作区外的路径和符号链接，系统支持时还会检查硬链接。 */
    static boolean safePath(Path workspace, Path target) throws IOException {
        if (!target.startsWith(workspace) || target.equals(workspace)) {
            return false;
        }
        Path part = workspace;
        if (Files.isSymbolicLink(part)) {
            return false;
        }
        // 中间任意一级目录都可能把路径引到工作区外，不能只看最后的文件。
        for (Path segment : workspace.relativize(target)) {
            part = part.resolve(segment);
            if (Files.isSymbolicLink(part)) {
                return false;
            }
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        // 有多个硬链接时，同一份内容还能从别处访问，这里不自动覆盖。
        try {
            if (((Number)Files.getAttribute(target, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue() > 1) {
                return false;
            }
        } catch (UnsupportedOperationException | IllegalArgumentException ignored) {
            // Windows 文件系统没有 unix:nlink 属性
        }
        return true;
    }

    /** 原子落盘文件或在 content 为空时删除目标；持久化期间临时清除并恢复线程中断标记。 */
    static void writeContent(Path target, byte[] content) throws IOException {
        if (content == null) {
            Files.deleteIfExists(target);
            return;
        }
        boolean interrupted = Thread.interrupted();
        try {
            FileTrees.writeAtomicSync(target, content, true);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static String hashIfRegularFile(Path file) throws IOException {
        return Files.isRegularFile(file) ? Sha256.hex(file) : null;
    }

    static String hash(byte[] content) {
        return content == null ? null : Sha256.hex(content);
    }

    static String sanitize(String runId) {
        return UNSAFE_ID_CHAR.matcher(runId).replaceAll("_").toLowerCase(Locale.ROOT);
    }

    static String describe(Exception error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    /** 统计这份快照占了多少磁盘空间，部分文件读不到时继续计算其他文件。 */
    static long directorySize(Path directory) throws IOException {
        long[] total = {0L};
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                // 只加普通文件的大小，不能把链接指向的外部内容也算进来。
                if (attrs.isRegularFile() && !attrs.isSymbolicLink()) {
                    total[0] += Math.max(0L, attrs.size());
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        return total[0];
    }
}
