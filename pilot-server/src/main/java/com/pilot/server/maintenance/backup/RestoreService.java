package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 离线恢复服务：先预检备份，在目标同卷建立暂存副本，再通过可回滚切换发布。
 */
@Slf4j
class RestoreService {

    @Getter
    static class Options {

        private final Path data; // 目标数据目录
        private final Path database; // 目标 SQLite 数据库路径（可选）
        private final Path attachments; // 目标附件目录（可选）
        private final Map<String, Path> workspaces; // 工作区源路径到新路径映射

        Options(Path data, Path database, Path attachments, Map<String, Path> workspaces) {
            this.data = data;
            this.database = database;
            this.attachments = attachments;
            this.workspaces = Copies.map(workspaces);
        }
    }

    @Getter
    static class Plan {

        private final Path backup; // 源备份目录
        private final Path data; // 规范化目标数据目录
        private final Path database; // 规范化目标数据库路径
        private final Path attachments; // 规范化目标附件目录
        private final Path attachmentEntry; // 清单中附件相对路径
        private final JsonNode manifest; // 备份清单根节点
        private final RestorePaths paths; // 持久化路径重定位器
        private final WorkspaceRestore workspaces; // 工作区恢复协作器
        private final List<String> notices; // 预检提示列表

        Plan(Path backup, Path data, Path database, Path attachments, Path attachmentEntry, JsonNode manifest,
            RestorePaths paths, WorkspaceRestore workspaces, List<String> notices) {
            this.backup = backup;
            this.data = data;
            this.database = database;
            this.attachments = attachments;
            this.attachmentEntry = attachmentEntry;
            this.manifest = manifest;
            this.paths = paths;
            this.workspaces = workspaces;
            this.notices = Copies.list(notices);
        }
    }

    @Getter
    static class Result {

        private final Plan plan; // 本次执行的恢复计划
        private final Path previous; // 原数据保留目录

        Result(Plan plan, Path previous) {
            this.plan = plan;
            this.previous = previous;
        }
    }

    private final ObjectMapper mapper; // 清单与恢复事务 JSON 编解码器

    RestoreService(ObjectMapper mapper) {
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    /** 恢复前先核对备份、目标路径和剩余空间，列出还需要用户单独提供的工作区。 */
    Plan preflight(Path backup, Options options) throws IOException {
        Checks.isNotNull(backup, "backup 不能为空");
        Checks.isNotNull(options, "options 不能为空");
        Path source = backup.toAbsolutePath().normalize();
        JsonNode manifest = BackupManifest.readPublished(source, mapper);
        BackupManifest.Check check = BackupManifest.verify(source, manifest);
        Checks.isTrue(check.valid(), () -> new IOException(String.join("；", check.getFailures())));
        // 只有文件的备份可以单独校验，但不足以恢复整个实例。
        Checks.isTrue(Files.isRegularFile(source.resolve(BackupManifest.DATABASE), LinkOption.NOFOLLOW_LINKS),
            () -> new IOException("此备份只含文件，恢复实例需要 SQLite 数据库"));
        // 分别找出数据、数据库和附件要落到的位置，它们不一定在同一块盘。
        Path data = DataDirectoryLock.canonical(options.getData());
        String originalRoot = manifest.path("dataDir").asText("");
        String oldDatabase = manifest.path("databaseSource").asText("");
        Path database =
            target(options.getDatabase(), data, originalRoot, oldDatabase, BackupManifest.DATABASE, "--database");
        String oldAttachments = manifest.path("attachmentSource").asText(originalRoot + "/attachments");
        Path attachmentEntry = BackupManifest.relative(manifest.path("attachmentEntry").asText("attachments"));
        Path attachments =
            target(options.getAttachments(), data, originalRoot, oldAttachments, "attachments", "--attachments");
        checkTargets(data, database, attachments, source);
        new RestoreSwap(data, mapper).requireReady();
        BackupDatabase.check(source.resolve(BackupManifest.DATABASE), source.resolve(attachmentEntry), oldAttachments,
            mapper);

        List<String> notices = new ArrayList<>();
        manifest.path("excludedData").forEach(node -> notices.add("清单排除项：" + node.asText()));
        // 把旧地址和新地址配成对，后面还要用它们重写历史消息里的路径。
        Map<String, Path> mappings = new LinkedHashMap<>();
        mappings.put(originalRoot, data);
        mappings.put(oldAttachments, attachments);
        Map<String, Path> requested = new LinkedHashMap<>();
        for (var entry : options.getWorkspaces().entrySet()) {
            requested.put(entry.getKey(), DataDirectoryLock.canonical(entry.getValue()));
        }
        mappings.putAll(requested);
        WorkspaceRestore workspaces = new WorkspaceRestore(manifest, requested, mapper);
        workspaces.retainExistingLocations(mappings);
        RestorePaths paths = new RestorePaths(mappings, mapper);
        notices.addAll(workspaces.inspect(source, data, database, attachments, paths));
        Plan plan = new Plan(source, data, database, attachments, attachmentEntry, manifest, paths, workspaces, notices);
        checkSpace(plan, data, database, attachments);
        return plan;
    }

    /** 预检后再加锁复查，所有文件准备好才把旧数据换下来。 */
    Result restore(Path backup, Options options) throws IOException {
        Plan initial = preflight(backup, options);
        try (var lock = DataDirectoryLock.acquire(initial.getData(), initial.getDatabase(), initial.getAttachments())) {
            Plan plan = preflight(backup, options);
            String id = UUID.randomUUID().toString();
            Path control = DataDirectoryLock.control(plan.getData());
            Path stage = control.resolve("staging-" + id);
            Path previous = control.resolve("previous-" + id);
            Path stagedData = stage.resolve(plan.getData().getFileName());
            boolean databaseOutside = !plan.getDatabase().startsWith(plan.getData());
            boolean attachmentsOutside = !plan.getAttachments().startsWith(plan.getData());
            Path stagedDatabase = databaseOutside ? stageOutside(plan.getDatabase(), id)
                : stagedData.resolve(plan.getData().relativize(plan.getDatabase()));
            Path stagedAttachments = attachmentsOutside ? stageOutside(plan.getAttachments(), id)
                : stagedData.resolve(plan.getData().relativize(plan.getAttachments()));
            List<Path> staging = new ArrayList<>(List.of(stage));
            if (databaseOutside) {
                staging.add(stagedDatabase.getParent());
            }
            if (attachmentsOutside) {
                staging.add(stagedAttachments.getParent());
            }
            RestoreSwap swap = new RestoreSwap(plan.getData(), mapper);
            try {
                // 复制备份负载、迁移持久化路径并按事务日志执行切换
                checkSpace(plan, stagedData, stagedDatabase, stagedAttachments);
                BackupManifest.privateDirectories(stagedData);
                BackupManifest.privateDirectories(stagedAttachments);
                Path stagedBundles = stage.resolve("bundles");
                copyPayload(plan, stagedData, stagedDatabase, stagedAttachments, stagedBundles);
                copyTree(plan.getData().resolve("backups"), stagedData.resolve("backups"));
                migrate(plan, stagedData, stagedDatabase, stagedAttachments);
                List<RestoreSwap.Step> steps = new ArrayList<>();
                Files.createDirectories(previous);
                steps.add(
                    new RestoreSwap.Step(plan.getData(), stagedData, previous.resolve(plan.getData().getFileName())));
                appendOutsideDatabaseSteps(plan, databaseOutside, stagedDatabase, id, steps);
                appendOutsideAttachmentStep(plan, attachmentsOutside, stagedAttachments, id, steps);
                RestoreSwap.Check workspaceCheck = plan.getWorkspaces().stage(stagedBundles, plan.getData(), stagedData,
                    plan.getPaths(), id, steps, staging);
                swap.apply(steps, () -> {
                    BackupDatabase.check(plan.getDatabase(), plan.getAttachments(), plan.getAttachments().toString(),
                        mapper);
                    workspaceCheck.run();
                });
                return new Result(plan, previous);
            } finally {
                // 切换日志尚在时保留所有暂存文件，供下次回滚定位
                cleanupStagingIfReady(swap, staging);
            }
        }
    }

    /** 原来的备份目录也要带到新数据目录，不能恢复一次就把其他备份弄丢。 */
    static void copyTree(Path from, Path to) throws IOException {
        if (!Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> entries;
        try (var files = Files.walk(from)) {
            entries = files.toList();
        }
        // 按原来的相对位置复制，遇到链接只复制链接本身。
        for (Path file : entries) {
            Path target = to.resolve(from.relativize(file));
            if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(target);
            } else {
                Files.copy(file, target, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }

    /** 外置库的旧日志也要一同移走，不能让新库读到上一个库的记录。 */
    private static void appendOutsideDatabaseSteps(Plan plan, boolean databaseOutside, Path stagedDatabase, String id,
        List<RestoreSwap.Step> steps) throws IOException {
        if (!databaseOutside) return;
        Path oldDatabase = previousOutside(plan.getDatabase(), id);
        Files.createDirectories(oldDatabase.getParent());
        for (String extension : List.of("-wal", "-shm", "-journal")) {
            steps.add(new RestoreSwap.Step(Path.of(plan.getDatabase() + extension), null,
                Path.of(oldDatabase + extension)));
        }
        steps.add(new RestoreSwap.Step(plan.getDatabase(), stagedDatabase, oldDatabase));
    }

    /** 放在数据目录外的附件无法跟着主目录一起移动，要单独安排替换和回滚位置。 */
    private static void appendOutsideAttachmentStep(Plan plan, boolean attachmentsOutside, Path stagedAttachments,
        String id, List<RestoreSwap.Step> steps) throws IOException {
        if (!attachmentsOutside) return;
        Path oldAttachments = previousOutside(plan.getAttachments(), id);
        Files.createDirectories(oldAttachments.getParent());
        steps.add(new RestoreSwap.Step(plan.getAttachments(), stagedAttachments, oldAttachments));
    }

    /** 只有切换日志已清除，才能放心删掉回滚可能用到的文件。 */
    private static void cleanupStagingIfReady(RestoreSwap swap, List<Path> staging) {
        try {
            swap.requireReady();
            for (Path path : staging) {
                deleteTreeIfExists(path);
            }
        } catch (IOException cleanup) {
            log.warn("保留恢复暂存文件", cleanup);
        }
    }

    private static void deleteTreeIfExists(Path path) throws IOException {
        if (!Files.exists(path)) return;
        BackupManifest.deleteTree(path);
    }

    /** 在副本里改路径，改完再确认消息能从新位置找到附件。 */
    private void migrate(Plan plan, Path data, Path database, Path attachments) throws IOException {
        SqliteStore sqlite = new SqliteStore(database);
        try (var connection = sqlite.open()) {
            connection.setAutoCommit(false);
            plan.getPaths().database(connection, plan.getManifest().path("defaultWorkspace").asText(""));
            connection.commit();
        } catch (SQLException e) {
            throw new IOException("无法迁移恢复副本：" + e.getMessage(), e);
        }
        sqlite.checkpoint();
        plan.getPaths().files(data);
        BackupDatabase.check(database, attachments, plan.getAttachments().toString(), mapper);
    }

    /** 原来就在数据目录下的内容可以跟着搬，外置路径要让用户明确指定。 */
    private static Path target(Path explicit, Path data, String originalRoot, String original, String fallback,
        String option) throws IOException {
        if (explicit != null) {
            return DataDirectoryLock.canonical(explicit);
        }
        if (original.isEmpty() || originalRoot.isEmpty()) {
            return data.resolve(fallback);
        }
        String relative = RestorePaths.suffix(original, originalRoot);
        Checks.isTrue(relative != null && !relative.isEmpty(),
            () -> new IOException("此备份使用外置路径，请显式指定 " + option + "：" + original));
        return data.resolve(BackupManifest.relative(relative));
    }

    /** 逐个排除目录重叠，避免移走旧数据时顺带移走恢复来源或其他目标。 */
    private static void checkTargets(Path data, Path database, Path attachments, Path source) throws IOException {
        Path backups = data.resolve("backups");
        Checks.isTrue(
            !(data.getParent() == null || database.equals(data) || attachments.equals(data)
                || database.startsWith(attachments) || attachments.startsWith(database) || data.startsWith(attachments)
                || data.startsWith(database) || database.startsWith(backups) || attachments.startsWith(backups)
                || source.startsWith(database) || source.startsWith(attachments) || data.startsWith(source)
                || database.startsWith(source) || attachments.startsWith(source)
                || Files.exists(data) && !Files.isDirectory(data)
                || Files.exists(database) && !Files.isRegularFile(database)
                || Files.exists(attachments) && !Files.isDirectory(attachments)),
            () -> new IOException("恢复目标路径重叠或文件类型不符"));
    }

    private static Path stageOutside(Path path, String id) throws IOException {
        return DataDirectoryLock.control(path).resolve("staging-" + id).resolve(path.getFileName());
    }

    private static Path previousOutside(Path path, String id) throws IOException {
        return DataDirectoryLock.control(path).resolve("previous-" + id).resolve(path.getFileName());
    }

    /** 单独安置数据库和附件，其他文件不能占用备份和维护专用的目录。 */
    private static Path payloadTarget(Plan plan, Path data, Path database, Path attachments, Path relative)
        throws IOException {
        if (relative.equals(Path.of(BackupManifest.DATABASE))) {
            return database;
        }
        if (relative.startsWith(plan.getAttachmentEntry())) {
            return attachments.resolve(plan.getAttachmentEntry().relativize(relative));
        }
        Checks.isTrue(!relative.startsWith("backups") && !relative.startsWith(".pilot-maintenance")
            && !relative.startsWith("_external"), () -> new IOException("备份含有未声明的保留路径：" + relative));
        return data.resolve(relative);
    }

    /** 预检到复制之间文件还可能变化，复制后再按清单检查实际写出的内容。 */
    private static void copyPayload(Plan plan, Path data, Path database, Path attachments, Path bundles)
        throws IOException {
        for (JsonNode item : plan.getManifest().path("files")) {
            Path relative = BackupManifest.relative(item.path("path").asText());
            Path target = relative.startsWith(WorkspaceArchive.DIRECTORY) ? bundles.resolve(relative)
                : payloadTarget(plan, data, database, attachments, relative);
            Files.createDirectories(target.getParent());
            Checks.isTrue(BackupManifest.regularFile(plan.getBackup(), relative),
                () -> new IOException("备份文件已变化：" + relative));
            Files.copy(plan.getBackup().resolve(relative), target, LinkOption.NOFOLLOW_LINKS);
            Checks.isTrue(
                Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && BackupManifest.matches(target, item),
                () -> new IOException("恢复暂存文件校验失败：" + relative));
        }
    }

    /** 各个目标可能分属不同磁盘，空间够不够要按盘算。 */
    private static void checkSpace(Plan plan, Path data, Path database, Path attachments) throws IOException {
        Map<FileStore, Long> required = new LinkedHashMap<>();
        for (JsonNode item : plan.getManifest().path("files")) {
            Path relative = BackupManifest.relative(item.path("path").asText());
            Path target = payloadTarget(plan, data, database, attachments, relative);
            required.merge(fileStore(target), item.path("bytes").asLong(), Math::addExact);
        }
        addBackupDirectorySpace(required, plan.getData().resolve("backups"), data);
        for (var volume : required.entrySet()) {
            Checks.isTrue(volume.getKey().getUsableSpace() >= volume.getValue(),
                () -> new IOException("恢复目标卷空间不足：" + volume.getKey()));
        }
    }

    /** 旧备份也要复制到新目录，这部分占用不能漏算。 */
    private static void addBackupDirectorySpace(Map<FileStore, Long> required, Path backups, Path data)
        throws IOException {
        if (!Files.isDirectory(backups, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> regularFiles;
        try (var files = Files.walk(backups)) {
            regularFiles = files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).toList();
        }
        for (Path file : regularFiles) {
            required.merge(fileStore(data), Files.size(file), Math::addExact);
        }
    }

    /** 恢复目标可能尚未创建，向上找到已有的父目录来查可用磁盘空间。 */
    private static FileStore fileStore(Path path) throws IOException {
        Path ancestor = path;
        while (!Files.exists(ancestor)) {
            ancestor = ancestor.getParent();
        }
        return Files.getFileStore(ancestor);
    }
}
