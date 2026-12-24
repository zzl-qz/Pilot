package com.pilot.server.store;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.kit.util.Checks;

/**
 * SQLite 文件头预检、完整性校验、锁错误识别、损坏隔离备份与 POSIX 权限收紧工具
 */
final class SqliteRecoveryHelper {

    /** 确认为数据库文件损坏或残留不一致时抛出的专用异常 */
    static class CorruptDatabaseException extends IllegalStateException {

        CorruptDatabaseException(String message) {
            super(message);
        }
    }

    private static final int QUARANTINE_MOVE_ATTEMPTS = 3; // 损坏文件隔离搬迁重试次数
    private static final long QUARANTINE_MOVE_DELAY_MS = 50L; // 隔离搬迁失败后的退避间隔（毫秒）
    private static final int SQLITE_MIN_HEADER_BYTES = 100; // SQLite 页头最小有效字节数
    private static final byte[] SQLITE_MAGIC = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
    private static final List<String> SIDECAR_SUFFIXES = List.of("-wal", "-shm", "-journal");
    private static final List<String> RECOVERY_SIDECARS = List.of("-wal", "-journal");
    private static final List<String> QUARANTINE_SUFFIXES = List.of("", "-wal", "-shm", "-journal");
    private static final DateTimeFormatter CORRUPT_TIMESTAMP =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

    private SqliteRecoveryHelper() {
    }

    /** 根据跨平台路径构造安全的 SQLite JDBC URL（含特殊字符时切换为 URI 形式） */
    static String jdbcUrl(Path normalizedPath) {
        String raw = normalizedPath.toString();
        if (raw.indexOf('?') >= 0 || raw.indexOf('#') >= 0 || raw.startsWith("file:") || raw.startsWith(":")) {
            return "jdbc:sqlite:" + normalizedPath.toUri();
        }
        return "jdbc:sqlite:" + raw;
    }

    /** 准备父目录并在建连前校验残留 sidecar 与 SQLite 文件头，防止驱动清理损坏现场 */
    static void prepareDirectoryAndVerifyFiles(Path dbFile) throws IOException {
        Path parent = dbFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if ((!Files.exists(dbFile) || (Files.isRegularFile(dbFile) && Files.size(dbFile) == 0))
            && hasNonEmptyRecoverySidecar(dbFile)) {
            throw new CorruptDatabaseException("主库文件缺失或为空但存在未提交的 WAL/Journal 残留文件");
        }
        verifySqliteHeaderIfNonEmpty(dbFile);
    }

    /** 判断主库或其 WAL/SHM/Journal 附属文件是否已有非空数据 */
    static boolean hasExistingDatabaseFiles(Path dbFile) {
        try {
            return isNonEmptyRegularFile(dbFile) || hasNonEmptySidecar(dbFile, SIDECAR_SUFFIXES);
        } catch (IOException ignored) {
            return false;
        }
    }

    /** 初始化已有库时执行 PRAGMA quick_check(1)，不通过则抛 CorruptDatabaseException */
    static void verifyQuickCheck(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("PRAGMA quick_check(1)")) {
            String status = rows.next() ? rows.getString(1) : "no result";
            Checks.isTrue("ok".equalsIgnoreCase(status),
                () -> new CorruptDatabaseException("SQLite 数据库未通过完整性检查（PRAGMA quick_check）：" + status));
        }
    }

    /** 在已有连接上执行轻量完整性检查，异常或结果非 ok 时返回 false */
    static boolean quickCheck(Connection connection) {
        try (Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("PRAGMA quick_check(1)")) {
            return rows.next() && "ok".equalsIgnoreCase(rows.getString(1));
        } catch (SQLException e) {
            return false;
        }
    }

    /** 判断异常链中是否包含 SQLite 锁竞争错误（SQLITE_BUSY / SQLITE_LOCKED 及扩展码） */
    static boolean isBusy(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 12; depth++, cursor = cursor.getCause()) {
            if (!(cursor instanceof SQLException sql)) continue;
            if (isBusySqlException(sql)) return true;
        }
        return false;
    }

    /**
     * 严格判定是否为可隔离自愈的数据库文件损坏：
     * 明确排除锁冲突、权限不足、只读文件系统、磁盘满等环境错误，绝不误伤健康数据库
     */
    static boolean isRecoverableCorruption(Path dbFile, Throwable error) {
        // 文件正被占用或路径本身就不对时，不能按库损坏去移动文件。
        if (Files.isDirectory(dbFile) || Files.isSymbolicLink(dbFile) || !hasExistingDatabaseFiles(dbFile)
            || isBusy(error)) {
            return false;
        }

        boolean corrupt = false;
        Throwable cursor = error;
        // 即使外层看起来是损坏，也要继续找有没有权限不足等其他原因。
        for (int depth = 0; cursor != null && depth < 16; depth++, cursor = cursor.getCause()) {
            if (cursor instanceof AccessDeniedException) return false;
            if (cursor instanceof CorruptDatabaseException) {
                corrupt = true;
                continue;
            }
            if (!(cursor instanceof SQLException sql)) continue;
            if (isNonCorruptionSqlError(sql)) return false;
            if (isCorruptionSqlError(sql)) corrupt = true;
        }
        return corrupt;
    }

    /** 提取损坏原因摘要，用于告警日志与存储健康状态上报 */
    static String corruptionSummary(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 16; depth++, cursor = cursor.getCause()) {
            if (!(cursor instanceof CorruptDatabaseException) && !(cursor instanceof SQLException)) continue;
            String message = cursor.getMessage();
            if (message != null && !message.isBlank()) return message;
        }
        return error.getMessage() == null || error.getMessage().isBlank() ? "数据库完整性校验失败" : error.getMessage();
    }

    /** 将损坏主库及其附属文件成组迁移至唯一 .corrupt 备份路径；中途失败时自动回滚已搬迁文件 */
    static Path quarantineCorruptDatabase(Path dbFile, RuntimeException cause) {
        Path backupBase = allocateCorruptBackupPath(dbFile);
        List<Map.Entry<Path, Path>> moved = new ArrayList<>();
        try {
            moveCorruptGroup(dbFile, backupBase, moved);
        } catch (IOException moveFailure) {
            rollbackQuarantineMoves(moved, moveFailure);
            moveFailure.addSuppressed(cause);
            throw new IllegalStateException("检测到 SQLite 数据库损坏，但隔离备份失败，已保留原文件现场: " + dbFile, moveFailure);
        }
        restrictDatabasePermissions(backupBase);
        return backupBase;
    }

    /** 数据库保存了模型 API Key 等敏感配置，在 POSIX 文件系统上将权限收紧为仅当前用户可读写 */
    static void restrictDatabasePermissions(Path dbFile) {
        try {
            var ownerOnly = PosixFilePermissions.fromString("rw-------");
            setOwnerOnlyIfRegularFile(dbFile, ownerOnly);
            for (String suffix : SIDECAR_SUFFIXES) {
                setOwnerOnlyIfRegularFile(sidecarPath(dbFile, suffix), ownerOnly);
            }
        } catch (UnsupportedOperationException | IOException | SecurityException ignored) {
            // Windows 或不支持 POSIX 权限的文件系统跳过
        }
    }

    /** 在打开原生 SQLite 连接前预检 16 字节魔数与最小页头长度 */
    private static void verifySqliteHeaderIfNonEmpty(Path dbFile) throws IOException {
        if (!Files.isRegularFile(dbFile)) return;
        long size = Files.size(dbFile);
        // 空文件可能是刚建的数据库，已经有内容却连文件头都放不下才算截断。
        if (size == 0) return;
        if (size < SQLITE_MIN_HEADER_BYTES) {
            throw new CorruptDatabaseException("SQLite 数据库文件已截断（仅 " + size + " 字节）");
        }

        // 长度够了还要核对开头的固定字节，避免把其他文件当成 SQLite 库。
        byte[] header = new byte[SQLITE_MAGIC.length];
        int read;
        try (InputStream in = Files.newInputStream(dbFile)) {
            read = in.readNBytes(header, 0, header.length);
        }
        if (read < SQLITE_MAGIC.length || !Arrays.equals(header, SQLITE_MAGIC)) {
            throw new CorruptDatabaseException("SQLite 数据库文件头无效（file is not a database）");
        }
    }

    private static boolean hasNonEmptyRecoverySidecar(Path dbFile) throws IOException {
        return hasNonEmptySidecar(dbFile, RECOVERY_SIDECARS);
    }

    private static boolean hasNonEmptySidecar(Path dbFile, List<String> suffixes) throws IOException {
        for (String suffix : suffixes) {
            if (isNonEmptyRegularFile(sidecarPath(dbFile, suffix))) return true;
        }
        return false;
    }

    private static boolean isNonEmptyRegularFile(Path file) throws IOException {
        return Files.isRegularFile(file) && Files.size(file) > 0;
    }

    /** 先用错误码的低八位识别占用和锁冲突，驱动没给出相应编号时再看报错文字。 */
    private static boolean isBusySqlException(SQLException sql) {
        int primary = sql.getErrorCode() & 0xFF;
        if (primary == 5 || primary == 6) return true;
        String message = sql.getMessage();
        return message != null && (message.contains("SQLITE_BUSY") || message.contains("SQLITE_LOCKED")
            || message.contains("database is locked") || message.contains("database table is locked"));
    }

    /** 先排除权限、锁和磁盘空间等问题，这些情况换个空库也解决不了。 */
    private static boolean isNonCorruptionSqlError(SQLException sql) {
        int primary = sql.getErrorCode() & 0xFF;
        // 3=PERM, 5=BUSY, 6=LOCKED, 7=NOMEM, 8=READONLY, 13=FULL, 14=CANTOPEN
        if (primary == 3 || primary == 5 || primary == 6 || primary == 7 || primary == 8 || primary == 13
            || primary == 14) {
            return true;
        }
        String lower = sql.getMessage() == null ? "" : sql.getMessage().toLowerCase(Locale.ROOT);
        return lower.contains("readonly") || lower.contains("permission denied") || lower.contains("disk is full")
            || lower.contains("unable to open database file") || lower.contains("database is locked");
    }

    /** 只认明确表示数据库损坏或读取不完整的错误，普通读写失败要留给用户排查。 */
    private static boolean isCorruptionSqlError(SQLException sql) {
        int code = sql.getErrorCode();
        int primary = code & 0xFF;
        String lower = sql.getMessage() == null ? "" : sql.getMessage().toLowerCase(Locale.ROOT);
        // 11=SQLITE_CORRUPT, 26=SQLITE_NOTADB, 522=SQLITE_IOERR_SHORT_READ
        // 注意：778 为 SQLITE_IOERR_WRITE（磁盘满/写入失败），266 为 SQLITE_IOERR_READ，均不得误判为库损坏
        return primary == 11 || primary == 26 || code == 522 || lower.contains("sqlite_corrupt")
            || lower.contains("sqlite_notadb") || lower.contains("file is not a database")
            || lower.contains("database disk image is malformed") || lower.contains("malformed database schema");
    }

    /** 主库和它的日志文件按同一组转移，每成功一项就记下原位置。 */
    private static void moveCorruptGroup(Path dbFile, Path backupBase, List<Map.Entry<Path, Path>> moved)
        throws IOException {
        for (String suffix : QUARANTINE_SUFFIXES) {
            Path source = sidecarPath(dbFile, suffix);
            if (!Files.exists(source)) continue;
            Path target = sidecarPath(backupBase, suffix);
            moveWithRetry(source, target);
            moved.add(Map.entry(source, target));
        }
    }

    /** 中途移动失败时倒着放回已经移走的文件，恢复过程中的错误也保留下来。 */
    private static void rollbackQuarantineMoves(List<Map.Entry<Path, Path>> moved, IOException moveFailure) {
        for (int i = moved.size() - 1; i >= 0; i--) {
            Map.Entry<Path, Path> pair = moved.get(i);
            try {
                moveWithRetry(pair.getValue(), pair.getKey());
            } catch (IOException rollbackFailure) {
                moveFailure.addSuppressed(rollbackFailure);
            }
        }
    }

    private static void setOwnerOnlyIfRegularFile(Path file, Set<PosixFilePermission> permissions) throws IOException {
        if (!Files.isRegularFile(file)) return;
        Files.setPosixFilePermissions(file, permissions);
    }

    private static Path sidecarPath(Path dbFile, String suffix) {
        return suffix.isEmpty() ? dbFile : Path.of(dbFile.toString() + suffix);
    }

    /** 同一秒可能出过不止一次故障，换个序号也不能覆盖已有的备份。 */
    private static Path allocateCorruptBackupPath(Path dbFile) {
        Path parent = dbFile.getParent();
        String baseName = dbFile.getFileName().toString();
        String stamp = CORRUPT_TIMESTAMP.format(Instant.now());
        for (int index = 0; index < 10_000; index++) {
            String name = index == 0 ? baseName + ".corrupt." + stamp : baseName + ".corrupt." + stamp + "-" + index;
            Path candidate = parent == null ? Path.of(name) : parent.resolve(name);
            if (!anyDatabaseGroupFileExists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("无法为损坏数据库分配唯一备份路径: " + dbFile);
    }

    /** 目标下只剩日志也算已占用，不能把另一份主库和它混在一起。 */
    private static boolean anyDatabaseGroupFileExists(Path base) {
        if (Files.exists(base)) {
            return true;
        }
        for (String suffix : SIDECAR_SUFFIXES) {
            if (Files.exists(sidecarPath(base, suffix))) {
                return true;
            }
        }
        return false;
    }

    /** 操作系统可能暂时还占着数据库文件，短暂等待后重试，最后保留具体的失败原因。 */
    private static void moveWithRetry(Path source, Path target) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= QUARANTINE_MOVE_ATTEMPTS; attempt++) {
            IOException failure = tryMoveOnce(source, target);
            if (failure == null) return;
            last = failure;
            if (attempt >= QUARANTINE_MOVE_ATTEMPTS || !sleepBeforeQuarantineRetry()) break;
        }
        throw last;
    }

    private static IOException tryMoveOnce(Path source, Path target) {
        try {
            moveAtomicOrFallback(source, target);
            return null;
        } catch (IOException failure) {
            return failure;
        }
    }

    private static void moveAtomicOrFallback(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(source, target);
        }
    }

    /** 等待时收到中断就停止重试，不能把服务关闭请求吞掉。 */
    private static boolean sleepBeforeQuarantineRetry() {
        try {
            Thread.sleep(QUARANTINE_MOVE_DELAY_MS);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
