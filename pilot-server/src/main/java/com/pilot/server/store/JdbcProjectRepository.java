package com.pilot.server.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.kit.util.Checks;

/**
 * SQLite 版项目仓储：项目头表与绑定文件夹表分离存储，列表查询一次批量回填文件夹以避免 N+1 查询
 */
public class JdbcProjectRepository implements ProjectRepository {

    private static final String SELECT_HEAD =
        "SELECT id, name, created_at, updated_at, base_commit, permission_mode, sandbox_enabled, sandbox_mode FROM projects";
    private static final String INSERT_FOLDER =
        "INSERT INTO project_folders (project_id, position, path) VALUES (?, ?, ?)";

    private final SqliteStore store; // SQLite 持久化底层

    public JdbcProjectRepository(SqliteStore store) {
        this.store = Checks.isNotNull(store, "store 不能为空");
    }

    /** 项目和它绑定的目录一起创建，目录写入失败时不留下空项目。 */
    @Override
    public Project create(String id, String name, List<String> folders, String baseCommit, Instant now) {
        Project project = new Project(id, name, folders, baseCommit, now, now);
        String canonical = SqliteStore.canonicalInstant(now);
        store.inTransaction(connection -> {
            store.exec(connection,
                "INSERT INTO projects (id, name, created_at, updated_at, base_commit) VALUES (?, ?, ?, ?, ?)",
                statement -> {
                    statement.setString(1, id);
                    statement.setString(2, project.name());
                    statement.setString(3, canonical);
                    statement.setString(4, canonical);
                    statement.setString(5, project.baseCommit());
                });
            // 目录按用户给出的次序保存，第一个目录还要用作默认工作区。
            store.batch(connection, INSERT_FOLDER, folderBinders(id, project.folders()));
        }, "创建项目失败: " + id);
        return project;
    }

    /** 先确认项目存在，再补齐它按顺序绑定的目录。 */
    @Override
    public Optional<Project> find(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return store
            .queryOne(SELECT_HEAD + " WHERE id = ?", statement -> statement.setString(1, id),
                JdbcProjectRepository::mapHead, "读取项目失败: " + id)
            .map(project -> new Project(project.id(), project.name(), foldersOf(id), project.baseCommit(),
                project.createdAt(), project.updatedAt(), project.permissionMode(), project.sandboxMode()));
    }

    /** 项目按最近修改时间排列，项目里的文件夹仍按用户指定的顺序排列。 */
    @Override
    public List<Project> list() {
        List<Project> heads =
            store.query(SELECT_HEAD + " ORDER BY updated_at DESC", JdbcProjectRepository::mapHead, "读取项目列表失败");
        if (heads.isEmpty()) {
            return List.of();
        }

        // 一次读完全部文件夹再按项目分组回填，避免 N+1 查询
        Map<String, List<String>> folders = new HashMap<>();
        for (Map.Entry<String, String> row : store.query(
            "SELECT project_id, path FROM project_folders ORDER BY project_id, position",
            rows -> Map.entry(rows.getString("project_id"), rows.getString("path")), "读取项目文件夹失败")) {
            folders.computeIfAbsent(row.getKey(), key -> new ArrayList<>()).add(row.getValue());
        }
        return heads.stream()
            .map(project -> new Project(project.id(), project.name(), folders.getOrDefault(project.id(), List.of()),
                project.baseCommit(), project.createdAt(), project.updatedAt(), project.permissionMode(),
                project.sandboxMode()))
            .toList();
    }

    @Override
    public boolean rename(String id, String name, Instant now) {
        return store.update("UPDATE projects SET name = ?, updated_at = ? WHERE id = ?", statement -> {
            statement.setString(1, name);
            statement.setString(2, SqliteStore.canonicalInstant(now));
            statement.setString(3, id);
        }, "重命名项目失败: " + id) > 0;
    }

    /** 替换项目目录时一起更新修改时间，目录顺序决定下次默认选中哪里。 */
    @Override
    public boolean updateFolders(String id, List<String> folders, Instant now) {
        // 复用 Project 构造规范化（去空、去重并保持目录顺序）后再落盘
        Project normalized = new Project(id, "placeholder", folders, now, now);
        return store.inTransaction(connection -> {
            store.exec(connection, "DELETE FROM project_folders WHERE project_id = ?",
                statement -> statement.setString(1, id));
            store.batch(connection, INSERT_FOLDER, folderBinders(id, normalized.folders()));
            return store.exec(connection, "UPDATE projects SET updated_at = ? WHERE id = ?", statement -> {
                statement.setString(1, SqliteStore.canonicalInstant(now));
                statement.setString(2, id);
            }) > 0;
        }, "更新项目文件夹失败: " + id);
    }

    /** 一次保存权限模式、新版沙箱档位和旧版开关，避免不同版本读到相反的设置。 */
    @Override
    public boolean updateSecurityPreset(String id, String permissionMode, SandboxMode sandboxMode, Instant now) {
        return store.update(
            "UPDATE projects SET permission_mode = ?, sandbox_mode = ?, sandbox_enabled = ?, updated_at = ? WHERE id = ?",
            statement -> {
                statement.setString(1,
                    permissionMode == null || permissionMode.isBlank() ? null : permissionMode.strip());
                // 继承默认沙箱设置时两列都清空，不能留下旧的启用标志。
                if (sandboxMode == null) {
                    statement.setNull(2, Types.VARCHAR);
                    statement.setNull(3, Types.INTEGER);
                } else {
                    statement.setString(2, sandboxMode.name());
                    statement.setInt(3, sandboxMode.sandboxed() ? 1 : 0);
                }
                statement.setString(4, SqliteStore.canonicalInstant(now));
                statement.setString(5, id);
            }, "更新项目安全预设失败: " + id) > 0;
    }

    /** 删除项目和文件夹绑定记录，不碰用户磁盘上的实际目录。 */
    @Override
    public boolean delete(String id) {
        return store.inTransaction(connection -> {
            store.exec(connection, "DELETE FROM project_folders WHERE project_id = ?",
                statement -> statement.setString(1, id));
            return store.exec(connection, "DELETE FROM projects WHERE id = ?",
                statement -> statement.setString(1, id)) > 0;
        }, "删除项目失败: " + id);
    }

    /** 映射不带文件夹列表的项目头，兼顾旧版 sandbox_enabled 布尔列回退 */
    private static Project mapHead(ResultSet rows) throws SQLException {
        Object sandboxRaw = rows.getObject("sandbox_enabled");
        Boolean legacy = sandboxRaw == null ? null : ((Number)sandboxRaw).intValue() != 0;
        String rawMode = rows.getString("sandbox_mode");
        SandboxMode fallback =
            legacy == null ? null : legacy ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
        SandboxMode sandboxMode =
            rawMode == null || rawMode.isBlank() ? fallback : SandboxMode.parse(rawMode, fallback);
        return new Project(rows.getString("id"), rows.getString("name"), List.of(), rows.getString("base_commit"),
            Instant.parse(rows.getString("created_at")), Instant.parse(rows.getString("updated_at")),
            rows.getString("permission_mode"), sandboxMode);
    }

    private List<String> foldersOf(String projectId) {
        return store.query("SELECT path FROM project_folders WHERE project_id = ? ORDER BY position",
            statement -> statement.setString(1, projectId), rows -> rows.getString(1), "读取项目文件夹失败: " + projectId);
    }

    /** 把目录在列表里的位置一起写入，重新打开项目时能恢复原顺序。 */
    private static List<SqliteStore.Binder> folderBinders(String projectId, List<String> folders) {
        List<SqliteStore.Binder> binders = new ArrayList<>(folders.size());
        for (int position = 0; position < folders.size(); position++) {
            String path = folders.get(position);
            int index = position;
            binders.add(statement -> {
                statement.setString(1, projectId);
                statement.setInt(2, index);
                statement.setString(3, path);
            });
        }
        return binders;
    }
}
