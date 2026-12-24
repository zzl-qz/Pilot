package com.pilot.core.plugin;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.wire.Jsons;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 插件安装状态持久化与 .disabled 标记同步工具
 */
@Slf4j
final class PluginStateStore {

    private PluginStateStore() {
    }

    /**
     * plugins-state.json 中单条插件的持久化状态
     */
    @Getter
    static class StoredState {
        private final Boolean enabled; // 启停覆盖状态（null 表示遵循清单默认值）
        private final Instant installedAt; // 安装时间
        private final String sourcePath; // 安装来源目录

        StoredState(Boolean enabled, Instant installedAt, String sourcePath) {
            this.enabled = enabled;
            this.installedAt = installedAt;
            this.sourcePath = sourcePath;
        }
    }

    /**
     * 读取指定安装根目录下的插件状态映射，文件缺失或损坏时安全降级为空表
     */
    static Map<String, StoredState> loadAll(Path rootDir) {
        Path stateFile = rootDir.resolve(PluginBundleRegistry.STATE_FILE);
        if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return Map.of();
        }

        // 状态文件损坏时只记警告并降级为空表（按插件清单默认态加载），避免单个坏 JSON 导致全盘插件不可用
        try {
            JsonNode root = Jsons.readTree(Files.readString(stateFile, StandardCharsets.UTF_8));
            JsonNode plugins = root == null ? null : root.path("plugins");
            if (plugins == null || !plugins.isObject()) return Map.of();
            return parseStoredStates(plugins);
        } catch (IOException | RuntimeException e) {
            log.warn("读取插件状态文件失败（{}）：{}", stateFile, e.getMessage());
            return Map.of();
        }
    }

    // 逐条解析 plugins 对象下的启停覆盖、安装时间和安装源目录
    private static Map<String, StoredState> parseStoredStates(JsonNode plugins) {
        Map<String, StoredState> states = new LinkedHashMap<>();
        for (String key : plugins.propertyNames()) {
            JsonNode item = plugins.path(key);
            if (!item.isObject()) continue;
            Boolean enabled = item.has("enabled") && item.path("enabled").isBoolean()
                    ? item.path("enabled").asBoolean()
                    : null;
            Instant installedAt = parseInstant(item.path("installedAt").asString(""));
            String sourcePath = item.path("sourcePath").asString("");
            states.put(key, new StoredState(enabled, installedAt, sourcePath));
        }
        return states;
    }

    /**
     * 写入或更新单个插件的状态条目并原子落盘
     */
    static void update(Path rootDir, String id, StoredState state) throws IOException {
        Map<String, StoredState> states = new LinkedHashMap<>(loadAll(rootDir));
        states.put(id, state);
        writeAll(rootDir, states);
    }

    /**
     * 移除已卸载插件的状态记录
     */
    static void remove(Path rootDir, String id) throws IOException {
        Path stateFile = rootDir.resolve(PluginBundleRegistry.STATE_FILE);
        if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Map<String, StoredState> states = new LinkedHashMap<>(loadAll(rootDir));
        if (states.remove(id) != null) {
            writeAll(rootDir, states);
        }
    }

    /**
     * 同步插件目录下的 .disabled 标记文件
     */
    static void syncDisabledMarker(Path bundleDir, boolean enabled) throws IOException {
        Path marker = bundleDir.resolve(PluginBundleRegistry.DISABLED_MARKER);
        if (enabled) {
            Files.deleteIfExists(marker);
        } else {
            FileTrees.writeAtomic(marker, "disabled\n");
        }
    }

    /**
     * 读取插件目录最近修改时间，失败时兜底返回 Instant.EPOCH
     */
    static Instant readLastModified(Path dir) {
        try {
            return Files.getLastModifiedTime(dir, LinkOption.NOFOLLOW_LINKS).toInstant();
        } catch (IOException e) {
            log.debug("读取插件目录修改时间失败（{}）：{}", dir, e.getMessage());
            return Instant.EPOCH;
        }
    }

    // 按插件 id 排序格式化输出 plugins-state.json 并原子落盘，避免写到一半断电损坏状态表
    private static void writeAll(Path rootDir, Map<String, StoredState> states) throws IOException {
        ObjectNode root = Jsons.mapper().createObjectNode();
        ObjectNode plugins = root.putObject("plugins");

        // 按 id 排序后只写非空字段，保持文件内容确定且易人工查看
        states.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    ObjectNode node = plugins.putObject(entry.getKey());
                    StoredState value = entry.getValue();
                    if (value.getEnabled() != null) {
                        node.put("enabled", value.getEnabled());
                    }
                    if (value.getInstalledAt() != null) {
                        node.put("installedAt", value.getInstalledAt().toString());
                    }
                    if (value.getSourcePath() != null && !value.getSourcePath().isEmpty()) {
                        node.put("sourcePath", value.getSourcePath());
                    }
                });
        String json = Jsons.mapper().writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
        FileTrees.writeAtomic(rootDir.resolve(PluginBundleRegistry.STATE_FILE), json);
    }

    // 宽容解析 ISO-8601 时间戳，格式非法时返回 null 由上层回退目录修改时间
    private static Instant parseInstant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text.strip());
        } catch (RuntimeException e) {
            log.debug("忽略非法时间戳（{}）：{}", text, e.getMessage());
            return null;
        }
    }
}
