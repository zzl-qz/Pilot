package com.pilot.server.store;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;

import lombok.RequiredArgsConstructor;

/** SQLite 版项目存储：项目头一张表，绑定文件夹一张表。 */
@RequiredArgsConstructor
public final class JdbcProjectRepository implements ProjectRepository {
    private static final String INSERT_FOLDER =
        "INSERT INTO project_folders (project_id, position, path) VALUES (?, ?, ?)";

    private final SqliteStore store;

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
            store.batch(connection, INSERT_FOLDER, folderBinders(id, project.folders()));
        }, "创建项目失败: " + id);
        return project;
    }

    @Override
    public Optional<Project> find(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return store.queryOne(
            "SELECT id, name, created_at, updated_at, base_commit, permission_mode, sandbox_enabled, sandbox_mode FROM projects WHERE id = ?",
            statement -> statement.setString(1, id), JdbcProjectRepository::mapHead, "读取项目失败: " + id)
            .map(project -> new Project(project.id(), project.name(), foldersOf(id), project.baseCommit(),
                project.createdAt(), project.updatedAt(), project.permissionMode(), project.sandboxMode()));
    }

    @Override
    public List<Project> list() {
        List<Project> heads = store.query(
            "SELECT id, name, created_at, updated_at, base_commit, permission_mode, sandbox_enabled, sandbox_mode FROM projects ORDER BY updated_at DESC",
            JdbcProjectRepository::mapHead, "读取项目列表失败");
        if (heads.isEmpty()) {
            return List.of();
        }
        // 一次读完全部文件夹再分组，避免每个项目各查一次（N+1）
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

    @Override
    public boolean updateFolders(String id, List<String> folders, Instant now) {
        Project project = new Project(id, "placeholder", folders, now, now);
        return store.inTransaction(connection -> {
            store.exec(connection, "DELETE FROM project_folders WHERE project_id = ?",
                statement -> statement.setString(1, id));
            store.batch(connection, INSERT_FOLDER, folderBinders(id, project.folders()));
            return store.exec(connection, "UPDATE projects SET updated_at = ? WHERE id = ?", statement -> {
                statement.setString(1, SqliteStore.canonicalInstant(now));
                statement.setString(2, id);
            }) > 0;
        }, "更新项目文件夹失败: " + id);
    }

    @Override
    public boolean updateSecurityPreset(String id, String permissionMode, SandboxMode sandboxMode, Instant now) {
        return store.update(
            "UPDATE projects SET permission_mode = ?, sandbox_mode = ?, sandbox_enabled = ?, updated_at = ? WHERE id = ?",
            statement -> {
                statement.setString(1,
                    permissionMode == null || permissionMode.isBlank() ? null : permissionMode.strip());
                if (sandboxMode == null) {
                    statement.setNull(2, java.sql.Types.VARCHAR);
                    statement.setNull(3, java.sql.Types.INTEGER);
                } else {
                    statement.setString(2, sandboxMode.name());
                    statement.setInt(3, sandboxMode.sandboxed() ? 1 : 0);
                }
                statement.setString(4, SqliteStore.canonicalInstant(now));
                statement.setString(5, id);
            }, "更新项目安全预设失败: " + id) > 0;
    }

    @Override
    public boolean delete(String id) {
        return store.inTransaction(connection -> {
            store.exec(connection, "DELETE FROM project_folders WHERE project_id = ?",
                statement -> statement.setString(1, id));
            return store.exec(connection, "DELETE FROM projects WHERE id = ?",
                statement -> statement.setString(1, id)) > 0;
        }, "删除项目失败: " + id);
    }

    /** 先建一个不带文件夹的项目头，再把文件夹一次填进去，避免每行查一次。 */
    private static Project mapHead(java.sql.ResultSet rows) throws java.sql.SQLException {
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

    private static List<SqliteStore.Binder> folderBinders(String projectId, List<String> folders) {
        List<SqliteStore.Binder> binders = new ArrayList<>();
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
