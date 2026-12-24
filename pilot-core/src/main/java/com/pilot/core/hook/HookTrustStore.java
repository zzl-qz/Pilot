package com.pilot.core.hook;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工作区钩子 SHA-256 指纹信任存储：用户显式信任某条工作区钩子命令后，在命令文本、事件与 matcher
 * 均未变化时免去重复审批；一旦配置文件改动，指纹随之改变并立即退回逐次审批
 */
public class HookTrustStore {

    private static final ObjectMapper MAPPER = Jsons.mapper();

    private final Path file; // 信任记录持久化文件路径（null 表示纯内存模式）
    private final Map<String, Set<String>> trustedByWorkspace = new ConcurrentHashMap<>(); // 工作区规范路径 -> 已信任指纹集合

    /**
     * 创建指纹信任库；传入文件路径时会立即从磁盘加载已有信任记录
     */
    public HookTrustStore(Path file) {
        this.file = file == null ? null : file.toAbsolutePath().normalize();
        load();
    }

    /**
     * 检查某工作区下的钩子指纹是否已被用户信任（优先查真实路径，未命中再回退查规范化路径以兼容软链）
     */
    public boolean isTrusted(Path workspace, String fingerprint) {
        if (workspace == null || fingerprint == null || fingerprint.isBlank()) {
            return false;
        }
        Set<String> hashes = trustedByWorkspace.get(key(workspace));
        if (hashes != null && hashes.contains(fingerprint)) {
            return true;
        }
        String fallbackKey = workspace.toAbsolutePath().normalize().toString();
        Set<String> fallbackHashes = trustedByWorkspace.get(fallbackKey);
        return fallbackHashes != null && fallbackHashes.contains(fingerprint);
    }

    /**
     * 记住某条工作区钩子的指纹并原子落盘，后续未改动时免重复审批
     */
    public synchronized void trust(Path workspace, String fingerprint) {
        if (workspace == null || fingerprint == null || fingerprint.isBlank()) {
            return;
        }
        trustedByWorkspace.computeIfAbsent(key(workspace), ignored -> ConcurrentHashMap.newKeySet()).add(fingerprint);
        save();
    }

    /**
     * 撤销单条钩子指纹的信任；若该工作区已无剩余记录则顺手移除空桶
     */
    public synchronized void revoke(Path workspace, String fingerprint) {
        if (workspace == null || fingerprint == null || fingerprint.isBlank()) {
            return;
        }
        String workspaceKey = key(workspace);
        Set<String> hashes = trustedByWorkspace.get(workspaceKey);
        if (hashes == null || !hashes.remove(fingerprint)) return;
        if (hashes.isEmpty()) trustedByWorkspace.remove(workspaceKey);
        save();
    }

    /**
     * 清空整个工作区的所有钩子信任记录并落盘
     */
    public synchronized void revokeWorkspace(Path workspace) {
        if (workspace == null) {
            return;
        }
        if (trustedByWorkspace.remove(key(workspace)) != null) {
            save();
        }
    }

    /**
     * 启动时从磁盘恢复信任列表；文件损坏直接忽略，按全未信任兜底
     */
    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
            JsonNode workspaces = root.path("workspaces");
            if (!workspaces.isObject()) {
                return;
            }
            for (String ws : workspaces.propertyNames()) {
                loadWorkspaceHashes(ws, workspaces.path(ws));
            }
        } catch (IOException | RuntimeException ignored) {
            // 损坏或无法读取的信任记录按全部未信任处理（fail-closed）
        }
    }

    /**
     * 读取单个工作区节点下的指纹数组，并归并到规范化后的工作区键名下
     */
    private void loadWorkspaceHashes(String ws, JsonNode items) {
        Set<String> hashes = ConcurrentHashMap.newKeySet();
        for (JsonNode item : items) {
            if (item.isString() && !item.asString().isBlank()) {
                hashes.add(item.asString().strip());
            }
        }
        if (hashes.isEmpty()) return;
        String canonicalKey = canonicalWorkspaceKey(ws);
        trustedByWorkspace.computeIfAbsent(canonicalKey, ignored -> ConcurrentHashMap.newKeySet()).addAll(hashes);
    }

    /**
     * 将当前内存中的全部信任指纹原子写入磁盘
     */
    private void save() {
        if (file == null) {
            return;
        }
        Map<String, List<String>> snapshot = new LinkedHashMap<>();
        trustedByWorkspace.forEach((ws, hashes) -> {
            if (!hashes.isEmpty()) {
                snapshot.put(ws, List.copyOf(new LinkedHashSet<>(hashes)));
            }
        });
        try {
            FileTrees.writeAtomic(file, MAPPER.writeValueAsString(Map.of("version", 1, "workspaces", snapshot)));
        } catch (IOException ignored) {
            // 持久化失败不影响当前内存态，不阻断运行
        }
    }

    /**
     * 把持久化文件里存的原始路径字符串转回规范键名，路径格式非法时原样保留
     */
    private static String canonicalWorkspaceKey(String rawWorkspace) {
        try {
            return key(Path.of(rawWorkspace));
        } catch (RuntimeException ignored) {
            return rawWorkspace;
        }
    }

    /**
     * 生成工作区存储键：目录存在时尽量取 realPath，消除软链或相对路径差异
     */
    private static String key(Path workspace) {
        Path normalized = workspace.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) return normalized.toString();
        try {
            return normalized.toRealPath().toString();
        } catch (IOException ignored) {
            return normalized.toString();
        }
    }
}
