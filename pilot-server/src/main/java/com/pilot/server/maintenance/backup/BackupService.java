package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.store.StorageHealthService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 数据备份、核验与过期清理服务。
 * 通过 SQLite VACUUM INTO 与独占维护窗口采集事务一致快照，并按 v4 清单校验发布。
 */
@Component
@Slf4j
public class BackupService {

    static final String EXTERNAL_ATTACHMENTS = BackupSnapshotCapturer.EXTERNAL_ATTACHMENTS; // 外置附件目录挂载前缀
    private static final Duration QUIESCE_TIMEOUT = Duration.ofSeconds(2); // 备份抢占维护窗口超时
    private static final DateTimeFormatter BACKUP_ID_FORMAT =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC); // 备份目录时间戳格式

    public record WorkspaceStatus(String path, String kind, boolean included) {
    }

    public record BackupReport(boolean ok, String directory, int files, long bytes, String message, Instant createdAt,
        List<WorkspaceStatus> workspaces) {
    }

    public record VerificationReport(boolean valid, String directory, int checkedFiles, List<String> failures,
        String message) {
        public VerificationReport {
            failures = Copies.list(failures);
        }
    }

    public record Status(String dataDir, long databaseBytes, int backups, String lastBackupAt,
        StorageHealthService.Snapshot storage, List<String> includedDirectories, List<WorkspaceStatus> workspaces) {
        public Status {
            includedDirectories = Copies.list(includedDirectories);
        }
    }

    private final ObjectProvider<SqliteStore> store; // SQLite 存储提供器
    private final PilotDataDir dataDir; // 数据目录定位器
    private final ObjectMapper mapper; // 清单 JSON 编解码器
    private final AttachmentService attachments; // 附件存储服务
    private final StorageHealthService storageHealth; // 存储健康状态汇报服务

    private ObjectProvider<CommandTaskManager> commandTasks; // 后台命令管理器提供器
    private String defaultWorkspace = System.getProperty("user.dir"); // 默认工作区路径

    public BackupService(ObjectProvider<SqliteStore> store, PilotDataDir dataDir, ObjectMapper mapper,
        AttachmentService attachments, StorageHealthService storageHealth) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.attachments = Checks.isNotNull(attachments, "attachments 不能为空");
        this.storageHealth = Checks.isNotNull(storageHealth, "storageHealth 不能为空");
    }

    @Value("${pilot.agent.workspace:${user.dir}}")
    void useDefaultWorkspace(String workspace) {
        this.defaultWorkspace = workspace;
    }

    @Autowired
    void useCommandTasks(ObjectProvider<CommandTaskManager> tasks) {
        this.commandTasks = tasks;
    }

    public BackupReport backup() {
        return backup(List.of());
    }

    /** 先在临时目录凑齐数据和清单，完整检查一遍再让用户看到这份备份。 */
    BackupReport backup(List<Path> workspaceSelection) {
        String id = BACKUP_ID_FORMAT.format(Instant.now()) + "-" + UUID.randomUUID();
        Path backups = dataDir.file("backups");
        Path target = backups.resolve(id);
        Path staging = backups.resolve("." + id + ".tmp");
        try {
            BackupManifest.privateDirectories(staging);
            List<Map<String, Object>> manifest = new ArrayList<>();
            SqliteStore sqlite = store.getIfAvailable();
            Path attachmentRoot = attachments.root().toAbsolutePath().normalize();
            String attachmentEntry = BackupSnapshotCapturer.attachmentEntry(dataDir, attachmentRoot);
            List<WorkspaceArchive.Workspace> workspaces = captureInMaintenanceWindow(staging, manifest, sqlite,
                attachmentRoot, attachmentEntry, workspaceSelection);
            if (sqlite != null) {
                BackupDatabase.check(staging.resolve(BackupManifest.DATABASE),
                    staging.resolve(BackupManifest.relative(attachmentEntry)), attachmentRoot.toString(), mapper);
            }
            // 写入 v4 清单并在发布前整包校验完整性
            Map<String, Object> root = BackupSnapshotCapturer.buildManifestRoot(id, dataDir, sqlite, attachmentRoot,
                attachmentEntry, defaultWorkspace, manifest, workspaces);
            Files.writeString(staging.resolve(BackupManifest.FILE), mapper.writeValueAsString(root),
                StandardCharsets.UTF_8);
            BackupManifest.Check check = BackupManifest.verify(staging, BackupManifest.read(staging, mapper));
            Checks.isTrue(check.valid(), () -> new IOException(String.join("；", check.getFailures())));
            publish(staging, target);
            long bytes = manifest.stream().mapToLong(item -> ((Number)item.get("bytes")).longValue()).sum();
            storageHealth.recovered("backup");
            log.info("备份完成: {}（{} 个文件，{} 字节）", target, manifest.size(), bytes);
            String message = buildCompletionMessage(workspaces, attachmentEntry, attachmentRoot);
            List<WorkspaceStatus> workspaceStatus = workspaces.stream()
                .map(workspace -> new WorkspaceStatus(workspace.getPath(), workspace.getKind(), workspace.isIncluded()))
                .toList();
            return new BackupReport(true, target.toString(), manifest.size(), bytes, message, Instant.now(),
                workspaceStatus);
        } catch (IOException | SQLException | RuntimeException e) {
            cleanupIncomplete(staging, target, e);
            if (!(e instanceof DataMaintenance.Busy)) {
                storageHealth.markDegraded("backup", e.getMessage());
                log.warn("备份失败: {}", target, e);
            }
            return new BackupReport(false, target.toString(), 0, 0, "备份失败：" + e.getMessage(), Instant.now(), List.of());
        }
    }

    /** 只把已完成的备份算进去，工作区信息取最近的一份。 */
    public Status status() {
        SqliteStore sqlite = store.getIfAvailable();
        long databaseBytes = databaseBytes(sqlite);
        List<Path> directories = listCompleteBackups();
        String last = directories.isEmpty() ? "" : directories.getLast().getFileName().toString();
        Path attachmentRoot = attachments.root().toAbsolutePath().normalize();
        return new Status(dataDir.root().toString(), databaseBytes, directories.size(), last, storageHealth.snapshot(),
            BackupSnapshotCapturer.includedDirectories(dataDir, attachmentRoot),
            directories.isEmpty() ? List.of() : workspaceStatus(directories.getLast()));
    }

    /** 校验最近一份完整备份的清单、文件大小和原始字节 SHA-256。 */
    public synchronized VerificationReport verifyLatestBackup() {
        Path latest = latestCompleteBackup();
        if (latest == null) {
            return new VerificationReport(false, "", 0, List.of("没有可校验的完整备份"), "没有可校验的完整备份");
        }
        List<String> failures;
        int checked = 0;
        try {
            // 先按清单核对文件，文件齐了再查数据库内部和附件引用。
            JsonNode manifest = BackupManifest.readPublished(latest, mapper);
            BackupManifest.Check check = BackupManifest.verify(latest, manifest);
            failures = check.getFailures();
            checked = check.getFiles();
            if (check.valid() && "sqlite".equals(manifest.path("storage").asText())) {
                BackupDatabase.check(latest.resolve(BackupManifest.DATABASE),
                    latest.resolve(BackupManifest.relative(manifest.path("attachmentEntry").asText())),
                    manifest.path("attachmentSource").asText(), mapper);
            }
        } catch (IOException | RuntimeException e) {
            failures = List.of("读取备份清单失败: " + e.getMessage());
        }
        // 校验结果也要反映到存储状态页，修复后的告警才能消掉。
        boolean valid = failures.isEmpty();
        if (valid) {
            storageHealth.recovered("backup");
        } else {
            storageHealth.markDegraded("backup", String.join("；", failures));
        }
        return new VerificationReport(valid, latest.toString(), checked, failures, valid ? "最近备份文件校验通过" : "最近备份校验失败");
    }

    /** 删除早于 cutoff 的备份目录，避免备份持续占用磁盘。 */
    public synchronized int purgeOlderThan(Instant cutoff) {
        int removed = 0;
        for (Path directory : listCompleteBackups()) {
            if (purgeDirectoryIfExpired(directory, cutoff)) removed++;
        }
        return removed;
    }

    /** 等后台命令停下后一起复制数据库、附件和工作区，尽量让它们对应同一时刻。 */
    private List<WorkspaceArchive.Workspace> captureInMaintenanceWindow(Path staging,
        List<Map<String, Object>> manifest, SqliteStore sqlite, Path attachmentRoot, String attachmentEntry,
        List<Path> workspaceSelection) throws IOException, SQLException {
        // 在独占维护窗口内暂停数据库和手机授权写入，采集一致快照
        try (var maintenance = dataDir.maintenance().exclusive(QUIESCE_TIMEOUT)) {
            CommandTaskManager tasks = commandTasks == null ? null : commandTasks.getIfAvailable();
            Checks.isTrue(tasks == null || !tasks.hasRunningTasks(),
                () -> new DataMaintenance.Busy("后台命令仍在运行，请等命令结束后备份"));
            try (Connection reserved = BackupSnapshotCapturer.reserveDatabase(sqlite);
                FileChannel mobile = BackupSnapshotCapturer.reservePairing(dataDir)) {
                BackupSnapshotCapturer.capture(dataDir, staging, manifest, sqlite, attachmentRoot, attachmentEntry);
                Set<String> known = sqlite == null ? Set.of()
                    : BackupDatabase.workspaces(staging.resolve(BackupManifest.DATABASE), defaultWorkspace);
                List<WorkspaceArchive.Workspace> workspaces =
                    WorkspaceArchive.capture(dataDir, staging, known, workspaceSelection, mapper);
                BackupSnapshotCapturer.appendArchivedWorkspaces(staging, manifest);
                return workspaces;
            }
        }
    }

    /** 统计大小失败时先按零展示，同时报告数据库状态异常，方便区分空库和读不到。 */
    private long databaseBytes(SqliteStore sqlite) {
        if (sqlite == null) return 0;
        try {
            return Files.size(sqlite.path());
        } catch (IOException e) {
            storageHealth.markDegraded("database", e.getMessage());
            return 0;
        }
    }

    /** 过期备份整份删除，单个目录删不动不影响后面的清理。 */
    private boolean purgeDirectoryIfExpired(Path directory, Instant cutoff) {
        try {
            if (!Files.getLastModifiedTime(directory).toInstant().isBefore(cutoff)) return false;
            BackupManifest.deleteTree(directory);
            return true;
        } catch (IOException e) {
            log.warn("清理备份 {} 失败", directory, e);
            return false;
        }
    }

    /** 即使文件系统不支持原子移动，也要等移动结束才写完成标记。 */
    private void publish(Path staging, Path target) throws IOException {
        try {
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(staging, target);
        }
        Files.writeString(target.resolve(BackupManifest.COMPLETE), Instant.now().toString(), StandardCharsets.UTF_8);
    }

    /** 失败时清理两个可能的位置，已经成功发布的那份不能删。 */
    private void cleanupIncomplete(Path staging, Path target, Exception failure) {
        try {
            if (Files.exists(staging)) {
                BackupManifest.deleteTree(staging);
            }
            if (Files.exists(target) && !BackupManifest.published(target, mapper)) {
                BackupManifest.deleteTree(target);
            }
        } catch (IOException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    /** 告诉用户哪些工作区还得自己备份，避免把仅记录路径误当成已经复制。 */
    private static String buildCompletionMessage(List<WorkspaceArchive.Workspace> workspaces, String attachmentEntry,
        Path attachmentRoot) {
        String message = "备份完成。Pilot 受管数据已核验";
        if (workspaces.stream().anyMatch(workspace -> !workspace.isIncluded())) {
            message += "。清单中的外部工作区需单独恢复";
        }
        if (EXTERNAL_ATTACHMENTS.equals(attachmentEntry)) {
            message += "。外置附件已单独收录: " + attachmentRoot;
        }
        return message;
    }

    /** 按备份清单展示当时收录的工作区，清单读不了时不猜测哪些目录已备份。 */
    private List<WorkspaceStatus> workspaceStatus(Path directory) {
        try {
            List<WorkspaceStatus> result = new ArrayList<>();
            for (JsonNode workspace : BackupManifest.readPublished(directory, mapper).path("workspaces")) {
                result.add(new WorkspaceStatus(workspace.path("path").asText(), workspace.path("kind").asText(),
                    workspace.path("included").asBoolean()));
            }
            return List.copyOf(result);
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    private Path latestCompleteBackup() {
        List<Path> directories = listCompleteBackups();
        return directories.isEmpty() ? null : directories.getLast();
    }

    /** 备份名开头是时间，按名字排好后最后一项就是最近的完整备份。 */
    private List<Path> listCompleteBackups() {
        Path backups = dataDir.file("backups");
        if (!Files.isDirectory(backups)) {
            return List.of();
        }
        try (Stream<Path> list = Files.list(backups)) {
            return list.filter(Files::isDirectory).filter(directory -> BackupManifest.published(directory, mapper))
                .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        } catch (IOException e) {
            log.warn("读取备份目录失败", e);
            return List.of();
        }
    }
}
