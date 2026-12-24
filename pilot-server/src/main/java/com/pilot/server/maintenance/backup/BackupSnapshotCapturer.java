package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import com.pilot.kit.util.Checks;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;

/**
 * 备份快照采集、写入静默锁与 v4 清单组装工具。
 */
final class BackupSnapshotCapturer {

    static final List<String> DIRECTORIES = List.of("validation", "commands", "traces", "snapshots", "shadow-git",
        "work-products", "file-versions", "studio", "history-edits", "agents", "skills", "tasks", "mobile", "artifacts",
        "memory", "coordination", "browser-evidence", "audit"); // 受管备份目录列表
    static final String EXTERNAL_ATTACHMENTS = "_external/attachments"; // 外置附件目录在备份中的固定挂载前缀

    private BackupSnapshotCapturer() {
    }

    /** 附件目录可能单独配置，和已有备份目录重合时只列一次。 */
    static List<String> includedDirectories(PilotDataDir dataDir, Path attachmentRoot) {
        try {
            String entry = attachmentEntry(dataDir, attachmentRoot);
            return Stream.concat(DIRECTORIES.stream(), Stream.of(entry)).distinct().toList();
        } catch (IOException e) {
            return DIRECTORIES;
        }
    }

    /** 附件在数据目录内就保留相对路径，放在外面则在备份里另找位置收纳。 */
    static String attachmentEntry(PilotDataDir dataDir, Path attachmentsPath) throws IOException {
        Path root = DataDirectoryLock.canonical(dataDir.root());
        Path physical = DataDirectoryLock.canonical(attachmentsPath);
        Checks.isTrue(
            !root.startsWith(physical) && !physical.startsWith(root.resolve("backups"))
                && !physical.startsWith(root.resolve("_external")) && !physical.startsWith(root.resolve("worktrees")),
            () -> new IOException("附件目录与数据目录或备份仓库重叠: " + attachmentsPath));
        return physical.startsWith(root) ? BackupManifest.portable(root.relativize(physical)) : EXTERNAL_ATTACHMENTS;
    }

    /** 复制期间占住数据库写锁，返回的连接要一直留到采集结束。 */
    static Connection reserveDatabase(SqliteStore sqlite) throws IOException {
        if (sqlite == null) {
            return null;
        }
        try {
            // 使用独立非池化连接持有 BEGIN IMMEDIATE 写锁，并先排空空闲池句柄，避免污染连接池或触发 Windows 文件锁
            sqlite.drainIdleConnections();
            Connection connection = sqlite.openUnpooled();
            try (Statement statement = connection.createStatement()) {
                statement.execute("BEGIN IMMEDIATE");
                return connection;
            } catch (SQLException e) {
                connection.close();
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("无法暂停数据库写入：" + e.getMessage(), e);
        }
    }

    /** 手机正在配对时先不备份，避免复制到一半新一半旧的授权文件。 */
    static FileChannel reservePairing(PilotDataDir dataDir) throws IOException {
        Path directory = dataDir.file("mobile");
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        // 用配对流程本身的锁文件，拿到锁后由调用方关闭通道释放它。
        FileChannel channel = FileChannel.open(directory.resolve(".pairing.lock"), StandardOpenOption.CREATE,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            Checks.isNotNull(channel.tryLock(), () -> new DataMaintenance.Busy("手机设备授权正在写入，请稍后备份"));
            return channel;
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /** 数据库单独导出，其他文件复制后再和原件对一次。 */
    static void capture(PilotDataDir dataDir, Path staging, List<Map<String, Object>> manifest, SqliteStore sqlite,
        Path attachmentRoot, String attachmentEntry) throws IOException {
        if (sqlite != null) {
            Path database = staging.resolve(BackupManifest.DATABASE);
            vacuumInto(sqlite, database);
            manifest.add(entry(BackupManifest.DATABASE, database));
        }
        Map<String, Path> sources = sources(dataDir, sqlite, attachmentRoot, attachmentEntry);
        for (var source : sources.entrySet()) {
            Path destination = staging.resolve(BackupManifest.relative(source.getKey()));
            Files.createDirectories(destination.getParent());
            Files.copy(source.getValue(), destination, LinkOption.NOFOLLOW_LINKS);
            Checks.isTrue(Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS),
                () -> new IOException("备份源在复制时变为链接或非常规文件：" + source.getValue()));
            manifest.add(entry(source.getKey(), destination));
        }
        // 复制结束后再次扫描源目录并比对 SHA-256，防止备份窗口内发生外部篡改
        Checks.isTrue(sources.equals(sources(dataDir, sqlite, attachmentRoot, attachmentEntry)),
            () -> new IOException("备份期间目录内容发生变化"));
        for (var item : manifest) {
            Path source = sources.get(item.get("path"));
            Checks.isTrue(
                source == null || (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                    && item.get("sha256").equals(BackupManifest.sha256(source))),
                () -> new IOException("备份期间文件发生变化: " + source));
        }
    }

    /** 用户选中的工作区也加入同一份文件清单，校验时不会漏掉。 */
    static void appendArchivedWorkspaces(Path staging, List<Map<String, Object>> manifest) throws IOException {
        Path archived = staging.resolve(WorkspaceArchive.DIRECTORY);
        if (!Files.isDirectory(archived)) {
            return;
        }
        try (var walk = Files.walk(archived)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                manifest.add(entry(BackupManifest.portable(staging.relativize(file)), file));
            }
        }
    }

    /** 记清备份包含什么、原先放在哪，换机器恢复时才能改对路径。 */
    static Map<String, Object> buildManifestRoot(String id, PilotDataDir dataDir, SqliteStore sqlite,
        Path attachmentRoot, String attachmentEntry, String defaultWorkspace, List<Map<String, Object>> manifest,
        List<WorkspaceArchive.Workspace> workspaces) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("createdAt", Instant.now().toString());
        root.put("dataDir", dataDir.root().toString());
        root.put("schemaVersion", BackupManifest.VERSION);
        root.put("id", id);
        root.put("storage", sqlite == null ? "files" : "sqlite");
        root.put("files", manifest);
        root.put("includedDirectories", includedDirectories(dataDir, attachmentRoot));
        // 工作区可能只记录了位置，是否带上文件要看每一项的标记。
        root.put("defaultWorkspace", defaultWorkspace);
        root.put("workspaces", workspaces);
        root.put("excludedData", List.of("未选择的工作区文件、Git 忽略文件", "访问审计、MCP 诊断日志", "缓存与可重建数据"));
        // 附件原路径和备份中的路径要分开记，外置附件两者通常不同。
        root.put("databaseSource", sqlite == null ? "" : sqlite.path().toString());
        root.put("attachmentSource", attachmentRoot.toString());
        root.put("attachmentEntry", attachmentEntry);
        root.put("externalAttachmentPath",
            EXTERNAL_ATTACHMENTS.equals(attachmentEntry) ? attachmentRoot.toString() : "");
        root.put("consistency", "维护窗口内导出 SQLite 和 Pilot 受管文件，已核对消息附件引用。外部编辑器写入应在备份前暂停。");
        root.put("restoreHint", "停止服务后，将本备份内容恢复到数据目录，再启动；外部工作区和清单标注未包含的数据需单独恢复。");
        return root;
    }

    /** 每份文件同时记下大小和内容摘要，便于恢复前找出缺损的文件。 */
    static Map<String, Object> entry(String name, Path file) throws IOException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("path", name);
        item.put("bytes", Files.size(file));
        item.put("sha256", BackupManifest.sha256(file));
        return item;
    }

    /** 列出每个备份相对路径对应的源文件，供复制前后比对。 */
    private static Map<String, Path> sources(PilotDataDir dataDir, SqliteStore sqlite, Path attachmentsPath,
        String attachmentEntry) throws IOException {
        Map<String, Path> result = new LinkedHashMap<>();
        for (String directory : DIRECTORIES) {
            collect(result, dataDir.file(directory), directory, sqlite);
        }
        // 附件如果已经在前面扫过的目录里，就不用再收一遍。
        if (!DIRECTORIES.contains(attachmentEntry.split("/", 2)[0])) {
            collect(result, attachmentsPath, attachmentEntry, sqlite);
        }
        // 这里只收工作树的登记信息，工作区文件由用户另外选择。
        for (var worktree : new GitWorktrees(dataDir).registrations()) {
            String name = "worktrees/" + worktree.id() + ".properties";
            addSource(result, dataDir.file(name), name, sqlite);
        }
        for (String config : List.of("mcp.json", "mcp-trust.json")) {
            Path file = dataDir.file(config);
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                addSource(result, file, config, sqlite);
            }
        }
        return result;
    }

    /** 只收实际存在的目录，路径有问题时不能把它当成空目录。 */
    private static void collect(Map<String, Path> files, Path directory, String prefix, SqliteStore sqlite)
        throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Checks.isTrue(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS),
            () -> new IOException("备份源目录不可读取: " + directory));
        // 手机配对锁只在本机运行时有用，恢复到新机器上不需要带过去。
        Path pairingLock = "mobile".equals(prefix) ? directory.resolve(".pairing.lock") : null;
        List<Path> candidates;
        try (Stream<Path> walk = Files.walk(directory)) {
            candidates = walk.filter(path -> !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)).toList();
        }
        for (Path file : candidates) {
            if (file.equals(pairingLock)) continue;
            addSource(files, file, prefix + "/" + BackupManifest.portable(directory.relativize(file)), sqlite);
        }
    }

    /** SQLite 已单独导出，不能再混入原库文件和它正在用的日志。 */
    private static void addSource(Map<String, Path> files, Path file, String name, SqliteStore sqlite)
        throws IOException {
        if (sqlite != null && (file.equals(sqlite.path()) || file.equals(Path.of(sqlite.path() + "-wal"))
            || file.equals(Path.of(sqlite.path() + "-shm")) || file.equals(Path.of(sqlite.path() + "-journal")))) {
            return;
        }
        Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS),
            () -> new IOException("备份源包含链接或非常规文件: " + file));
        BackupManifest.relative(name);
        Checks.isTrue(files.putIfAbsent(name, file) == null, () -> new IOException("备份路径重复: " + name));
    }

    /** 让 SQLite 自己生成一份能独立打开的副本。 */
    private static void vacuumInto(SqliteStore sqlite, Path target) {
        try (Connection connection = sqlite.open(); var statement = connection.prepareStatement("VACUUM INTO ?")) {
            statement.setString(1, target.toAbsolutePath().toString());
            statement.execute();
        } catch (Exception e) {
            throw new IllegalStateException("导出数据库快照失败：" + e.getMessage(), e);
        }
    }
}
