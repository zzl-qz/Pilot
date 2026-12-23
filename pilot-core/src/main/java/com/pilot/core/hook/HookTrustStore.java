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

    public HookTrustStore(Path file) {
        this.file = file == null ? null : file.toAbsolutePath().normalize();
        load();
    }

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

    public synchronized void trust(Path workspace, String fingerprint) {
        if (workspace == null || fingerprint == null || fingerprint.isBlank()) {
            return;
        }
        trustedByWorkspace.computeIfAbsent(key(workspace), ignored -> ConcurrentHashMap.newKeySet()).add(fingerprint);
        save();
    }

    public synchronized void revoke(Path workspace, String fingerprint) {
        if (workspace == null || fingerprint == null || fingerprint.isBlank()) {
            return;
        }
        Set<String> hashes = trustedByWorkspace.get(key(workspace));
        if (hashes != null && hashes.remove(fingerprint)) {
            if (hashes.isEmpty()) {
                trustedByWorkspace.remove(key(workspace));
            }
            save();
        }
    }

    public synchronized void revokeWorkspace(Path workspace) {
        if (workspace == null) {
            return;
        }
        if (trustedByWorkspace.remove(key(workspace)) != null) {
            save();
        }
    }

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
                Set<String> hashes = ConcurrentHashMap.newKeySet();
                for (JsonNode item : workspaces.path(ws)) {
                    if (item.isString() && !item.asString().isBlank()) {
                        hashes.add(item.asString().strip());
                    }
                }
                if (!hashes.isEmpty()) {
                    String canonicalKey = canonicalWorkspaceKey(ws);
                    trustedByWorkspace.computeIfAbsent(canonicalKey, ignored -> ConcurrentHashMap.newKeySet())
                            .addAll(hashes);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 损坏或无法读取的信任记录按全部未信任处理（fail-closed）
        }
    }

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

    private static String canonicalWorkspaceKey(String rawWorkspace) {
        try {
            return key(Path.of(rawWorkspace));
        } catch (RuntimeException ignored) {
            return rawWorkspace;
        }
    }

    private static String key(Path workspace) {
        Path normalized = workspace.toAbsolutePath().normalize();
        if (Files.exists(normalized)) {
            try {
                return normalized.toRealPath().toString();
            } catch (IOException ignored) {
                return normalized.toString();
            }
        }
        return normalized.toString();
    }
}
