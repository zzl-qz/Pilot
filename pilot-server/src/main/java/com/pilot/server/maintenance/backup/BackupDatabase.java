package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;

import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentReferences;

import tools.jackson.databind.ObjectMapper;

/**
 * 备份数据库只读查询与完整性校验工具。
 */
final class BackupDatabase {

    private BackupDatabase() {
    }

    static Connection readOnly(Path database) throws SQLException {
        Checks.isNotNull(database, "database 不能为空");
        return DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath().toUri() + "?mode=ro&immutable=1");
    }

    /** 只查会话会漏掉已加到项目里、还没开过会话的目录。 */
    static Set<String> workspaces(Path database, String defaultWorkspace) throws IOException {
        Set<String> paths = new LinkedHashSet<>();
        try (var connection = readOnly(database); var statement = connection.createStatement();
            var rows = statement.executeQuery("""
                SELECT DISTINCT workspace FROM sessions
                UNION SELECT path FROM project_folders WHERE path <> ''
                """)) {
            // 旧会话可能没填目录，按当时的默认工作区记入备份。
            while (rows.next()) {
                String path = rows.getString(1);
                paths.add(path == null || path.isBlank() ? defaultWorkspace : path);
            }
        } catch (SQLException e) {
            throw new IOException("无法读取备份中的工作区：" + e.getMessage(), e);
        }
        return paths;
    }

    /** 数据库能打开还不够，每条消息指向的附件也得能在备份里找到。 */
    static void check(Path database, Path attachments, String attachmentSource, ObjectMapper mapper)
        throws IOException {
        Checks.isNotNull(attachments, "attachments 不能为空");
        Checks.isNotNull(mapper, "mapper 不能为空");
        try (var connection = readOnly(database); var statement = connection.createStatement()) {
            // 先校验 SQLite 文件自身完整性，再逐一核对消息引用的附件是否齐全
            try (var rows = statement.executeQuery("PRAGMA quick_check")) {
                boolean ok = rows.next() && "ok".equals(rows.getString(1));
                Checks.isTrue(ok, () -> new IOException("备份数据库未通过 SQLite 完整性检查"));
            }
            for (var reference : AttachmentReferences.read(connection, attachmentSource, mapper, null)) {
                Path relative = BackupManifest.relative(reference.owner() + "/" + reference.filename());
                Checks.isTrue(Files.isDirectory(attachments) && BackupManifest.regularFile(attachments, relative),
                    () -> new IOException("备份缺少消息引用的附件: " + relative));
            }
        } catch (SQLException e) {
            throw new IOException("备份数据库不可读取：" + e.getMessage(), e);
        }
    }
}
