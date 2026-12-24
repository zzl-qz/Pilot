package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 将恢复副本中的持久化路径迁移到新位置，原备份始终保持只读。
 */
class RestorePaths {

    private static final Set<String> PATH_FIELDS = Set.of("path", "workspace", "base", "workdir", "sourceWorkspace",
        "workspacePath", "absolutePath", "storedPath", "relativePath", "basePath"); // JSON 中需要重定位的路径字段名
    private static final Pattern ATTACHMENT_NOTE =
        Pattern.compile("(?<=已保存到 )[^\r\n]+?(?=，可用 read_attachment 读取)"); // 消息正文附件落盘提示路径匹配

    private final List<Map.Entry<String, Path>> mappings; // 按源前缀长度倒序排列的路径映射表
    private final ObjectMapper mapper; // JSON 读写编解码器

    RestorePaths(Map<String, Path> mappings, ObjectMapper mapper) {
        Checks.isNotNull(mappings, "mappings 不能为空");
        this.mappings = mappings.entrySet().stream().filter(entry -> !entry.getKey().isBlank())
            .sorted(Comparator.comparingInt((Map.Entry<String, Path> entry) -> entry.getKey().length()).reversed())
            .toList();
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    /** 用目录边界比对路径，避免把同名前缀的兄弟目录也迁走。 */
    static String suffix(String source, String root) {
        if (root.isBlank() || source.isBlank()) {
            return null;
        }
        String normalized = source.replace('\\', '/');
        String prefix = root.replace('\\', '/');
        String child = prefix.endsWith("/") ? prefix : prefix + "/";
        return normalized.equals(prefix) ? ""
            : normalized.startsWith(child) ? normalized.substring(child.length()) : null;
    }

    /** 找到对应的旧目录后只换前缀，里面的子目录结构照旧。 */
    String relocate(String value) throws IOException {
        for (var entry : mappings) {
            String relative = suffix(value, entry.getKey());
            if (relative != null) {
                return (relative.isEmpty() ? entry.getValue()
                    : entry.getValue().resolve(BackupManifest.relative(relative))).toString();
            }
        }
        return value;
    }

    /** 还原时除了工作区字段，事件、消息和计划任务里也可能留着旧路径。 */
    void database(Connection connection, String defaultWorkspace) throws IOException, SQLException {
        backfillDefaultWorkspace(connection, defaultWorkspace);
        for (String table : List.of("sessions", "run_checkpoints")) {
            rewriteColumn(connection, table, "workspace", this::relocate);
        }
        rewriteColumn(connection, "project_folders", "path", this::relocate);
        rewriteColumn(connection, "events", "payload", this::json);
        rewriteColumn(connection, "conversation_messages", "attachments", this::json);
        rewriteColumn(connection, "conversation_messages", "content", this::rewriteNote);
        rewriteColumn(connection, "scheduled_tasks", "payload", this::json);
        rewriteColumn(connection, "automation_documents", "payload", this::json);
    }

    void files(Path root) throws IOException {
        for (String directory : List.of("snapshots", "commands", "tasks", "work-products", "file-versions")) {
            rewriteDirectoryJsonFiles(root.resolve(directory));
        }
    }

    /** 旧会话没填目录表示沿用默认值，默认位置变了就得把新位置写进去。 */
    private void backfillDefaultWorkspace(Connection connection, String defaultWorkspace)
        throws IOException, SQLException {
        String relocated = relocate(defaultWorkspace);
        if (defaultWorkspace.equals(relocated)) return;
        try (var update = connection
            .prepareStatement("UPDATE sessions SET workspace = ? WHERE workspace IS NULL OR workspace = ''")) {
            update.setString(1, relocated);
            update.executeUpdate();
        }
    }

    /** 只重写确实发生变化的 JSON 文件，没用到旧路径的保持原样。 */
    private void rewriteDirectoryJsonFiles(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) return;
        List<Path> jsonFiles;
        try (var walk = Files.walk(folder, 2)) {
            jsonFiles = walk.filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().endsWith(".json")).toList();
        }
        for (Path file : jsonFiles) {
            String text = Files.readString(file);
            String replacement = json(text);
            if (!text.equals(replacement)) Files.writeString(file, replacement);
        }
    }

    /** 只替换附件说明中匹配到的路径，保留消息的其余文字。 */
    private String rewriteNote(String value) throws IOException {
        var match = ATTACHMENT_NOTE.matcher(value);
        StringBuilder updated = new StringBuilder();
        while (match.find()) {
            match.appendReplacement(updated, Matcher.quoteReplacement(relocate(match.group())));
        }
        return match.appendTail(updated).toString();
    }

    /** 数组里每个对象都可能带路径，改到一个也不能提前返回。 */
    private boolean rewriteJson(JsonNode node) throws IOException {
        if (node instanceof ObjectNode object) return rewriteObject(object);
        if (!node.isArray()) return false;
        boolean changed = false;
        for (JsonNode child : node) {
            changed |= rewriteJson(child);
        }
        return changed;
    }

    /** 遍历每个字段和嵌套对象，前面已有改动也不能跳过后面的路径。 */
    private boolean rewriteObject(ObjectNode object) throws IOException {
        boolean changed = false;
        for (String field : object.propertyNames()) {
            JsonNode child = object.get(field);
            if (!child.isTextual()) {
                changed |= rewriteJson(child);
                continue;
            }
            changed |= rewriteTextField(object, field, child.asText());
        }
        return changed;
    }

    /** 只替换约定的路径字段和正文中能识别的引用，其他文字即便相似也保留。 */
    private boolean rewriteTextField(ObjectNode object, String field, String value) throws IOException {
        String replacement = PATH_FIELDS.contains(field) ? relocate(value)
            : field.equals("content") || field.equals("input") ? rewriteNote(value) : value;
        if (value.equals(replacement)) return false;
        object.put(field, replacement);
        return true;
    }

    private String json(String text) throws IOException {
        JsonNode node = mapper.readTree(text);
        return node != null && rewriteJson(node) ? mapper.writeValueAsString(node) : text;
    }

    /** 老备份可能缺少某张表，存在时才按行更新变动过的字段。 */
    private static void rewriteColumn(Connection connection, String table, String column, Rewrite rewrite)
        throws IOException, SQLException {
        if (!tableExists(connection, table)) return;
        try (var select = connection.createStatement();
            var rows = select.executeQuery(
                "SELECT rowid, " + column + " FROM " + table + " WHERE " + column + " IS NOT NULL ORDER BY rowid");
            var update = connection.prepareStatement("UPDATE " + table + " SET " + column + " = ? WHERE rowid = ?")) {
            while (rows.next()) {
                updateRowIfChanged(update, rows.getLong(1), rows.getString(2), rewrite);
            }
        }
    }

    /** 旧备份可能缺少后来新增的表，改写记录前要先查表是否存在。 */
    private static boolean tableExists(Connection connection, String table) throws SQLException {
        try (var statement =
            connection.prepareStatement("SELECT 1 FROM sqlite_schema WHERE name = ? AND type = 'table'")) {
            statement.setString(1, table);
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static void updateRowIfChanged(PreparedStatement update, long rowId, String value, Rewrite rewrite)
        throws IOException, SQLException {
        String replacement = rewrite.apply(value);
        if (value.equals(replacement)) return;
        update.setString(1, replacement);
        update.setLong(2, rowId);
        update.executeUpdate();
    }

    @FunctionalInterface
    private interface Rewrite {
        String apply(String value) throws IOException;
    }
}
