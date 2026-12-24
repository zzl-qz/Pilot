package com.pilot.server.ext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 工作区外部插件 SHA-256 指纹信任存储：禁止在用户显式确认前零点击启动仓库内 {@code .pilot/plugins/} 外部进程。
 */
@Slf4j
public class PluginTrustStore {

    private static final ObjectMapper MAPPER = Jsons.mapper();
    private static final TypeReference<TrustDocument> DOCUMENT_TYPE = new TypeReference<>() {};

    private final Path file; // 信任清单持久化文件路径（为 null 时仅驻留内存）
    private final Map<String, Set<String>> trustedByWorkspace = new ConcurrentHashMap<>(); // 工作区键到已授信指纹集合的映射

    @Getter
    @Setter
    static class TrustDocument {
        private int version; // 信任文件格式版本号
        private Map<String, List<String>> workspaces; // 工作区路径键与已授信指纹列表

        public TrustDocument() {
        }

        TrustDocument(int version, Map<String, List<String>> workspaces) {
            this.version = version;
            this.workspaces = workspaces;
        }
    }

    public PluginTrustStore(Path file) {
        this.file = file == null ? null : file.toAbsolutePath().normalize();
        load();
    }

    /** 计算工作区插件清单的稳定 SHA-256 指纹，清单内容或路径任一改动都会使旧信任失效。 */
    public static String fingerprint(Path manifestPath) throws IOException {
        Checks.isNotNull(manifestPath, "插件清单路径不能为空");
        Path canonical = canonicalPath(manifestPath);
        byte[] content = Files.readAllBytes(canonical);
        String contentHex = Sha256.hex(content);
        return "sha256:" + Sha256.hex(canonical + "\0" + contentHex);
    }

    /** 授权同时认工作区和插件内容，换个项目或换份清单都不能直接沿用。 */
    public boolean isTrusted(Path workspace, String fingerprint) {
        if (workspace == null || fingerprint == null || fingerprint.isBlank()) {
            return false;
        }
        Set<String> hashes = trustedByWorkspace.get(workspaceKey(workspace));
        return hashes != null && hashes.contains(fingerprint);
    }

    /** 同一份清单放在另一个工作区，需要单独批准。 */
    public synchronized void trust(Path workspace, String fingerprint) {
        if (workspace == null || fingerprint == null || fingerprint.isBlank()) {
            return;
        }
        trustedByWorkspace.computeIfAbsent(workspaceKey(workspace), ignored -> ConcurrentHashMap.newKeySet())
            .add(fingerprint);
        save();
    }

    /** 只撤销指定版本的信任，其余已经批准过的清单继续有效。 */
    public synchronized void revoke(Path workspace, String fingerprint) {
        if (workspace == null || fingerprint == null || fingerprint.isBlank()) return;
        String key = workspaceKey(workspace);
        Set<String> hashes = trustedByWorkspace.get(key);
        if (hashes == null || !hashes.remove(fingerprint)) return;
        if (hashes.isEmpty()) trustedByWorkspace.remove(key);
        save();
    }

    public synchronized void revokeWorkspace(Path workspace) {
        if (workspace == null) {
            return;
        }
        if (trustedByWorkspace.remove(workspaceKey(workspace)) != null) {
            save();
        }
    }

    /** 启动时按工作区读回批准过的清单，文件读坏了也不能默认放行。 */
    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            TrustDocument doc = MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), DOCUMENT_TYPE);
            if (doc == null || doc.getWorkspaces() == null) return;
            doc.getWorkspaces().forEach(this::registerLoadedWorkspace);
        } catch (IOException | RuntimeException e) {
            // 损坏或不可读的信任记录按全部未信任处理（fail-closed）
            log.warn("读取工作区插件信任记录失败（将按未信任处理）：{} — {}", file, e.getMessage());
        }
    }

    /** 丢掉空记录，重复出现的指纹只保留一份。 */
    private void registerLoadedWorkspace(String ws, List<String> entries) {
        if (ws == null || ws.isBlank() || entries == null) return;
        Set<String> set = ConcurrentHashMap.newKeySet();
        for (String entry : entries) {
            if (entry == null || entry.isBlank()) continue;
            set.add(entry.strip());
        }
        if (!set.isEmpty()) trustedByWorkspace.put(ws, set);
    }

    /** 收集各工作区仍有效的信任记录，写完再替换原文件。 */
    private void save() {
        if (file == null) {
            return;
        }
        // 不写空工作区，指纹排好序后再存，方便看出哪条记录变了。
        Map<String, List<String>> snapshot = new LinkedHashMap<>();
        trustedByWorkspace.forEach((ws, hashes) -> {
            if (!hashes.isEmpty()) {
                snapshot.put(ws, hashes.stream().sorted().toList());
            }
        });
        try {
            // 替换后文件可能是新建的，重新限制读写权限。
            FileTrees.writeAtomic(file, MAPPER.writeValueAsString(new TrustDocument(1, snapshot)));
            applyOwnerOnlyPermissions(file);
        } catch (IOException e) {
            log.warn("写入工作区插件信任记录失败：{} — {}", file, e.getMessage());
        }
    }

    /** 支持文件权限的系统只让文件所有者读写授权记录，其他系统按原有权限保存。 */
    private static void applyOwnerOnlyPermissions(Path target) {
        try {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("设置工作区插件信任文件仅属主可读写权限跳过（{}）：{}", target, e.getMessage());
        }
    }

    static String workspaceKey(Path workspace) {
        String key = canonicalPath(workspace).toString();
        return HostOs.isWindows() ? key.toLowerCase(Locale.ROOT) : key;
    }

    /** 能找到真实目录时，让软链接和原路径共用同一份信任记录。 */
    private static Path canonicalPath(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (IOException e) {
            log.debug("解析插件路径真实地址回退至规范路径（{}）：{}", path, e.getMessage());
            return normalized;
        }
    }
}
