package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;
import com.pilot.kit.wire.Jsons;

import lombok.extern.slf4j.Slf4j;

/**
 * Pilot 本机运行期服务配方存储：自动学习的启动配方保存在本机数据目录，不修改被操作的项目工作区
 */
@Slf4j
final class RuntimeServiceRecipeStore {

    static final String SOURCE = "Pilot 本机服务记录"; // 探测结果展示来源名称

    private static final long MAX_BYTES = 64L * 1024L; // 单个项目配方缓存最大允许字节数

    private RuntimeServiceRecipeStore() {
    }

    // 按工作区真实路径的 SHA-256 哈希分目录定位本机配方文件，避免污染目标项目仓库
    static Path file(Path workspace) throws IOException {
        String key = Sha256.hex(workspace.toRealPath().toString().getBytes(StandardCharsets.UTF_8));
        return PilotTemp.dataDir().resolve("projects").resolve(key).resolve("runtime-services.json");
    }

    // 读取该工作区已保存的本机服务配方 JSON，越界或超过 64 KiB 时返回空串
    static String read(Path workspace) {
        try {
            Path file = file(workspace);
            Path dataRoot = PilotTemp.dataDir().toRealPath();
            if (!Files.isRegularFile(file) || !file.toRealPath().startsWith(dataRoot) || Files.size(file) > MAX_BYTES) {
                return "";
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            log.debug("读取本机服务配方失败 ({}): {}", workspace, e.getMessage());
            return "";
        }
    }

    // 合并并原子落盘某服务的成功启动配方，供下次 manage_service(action="detect") 自动复用
    static void persist(Path workspace, String name, Map<String, Object> recipe) {
        try {
            Path file = file(workspace);
            Map<String, Object> services = loadExistingServices(read(workspace));
            services.put(name, recipe);
            String json =
                Jsons.mapper().writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("services", services)) + "\n";
            Files.createDirectories(file.getParent());
            FileTrees.writeAtomic(file, json);
        } catch (IOException | RuntimeException e) {
            log.debug("持久化本机服务配方失败 ({}): {}", workspace, e.getMessage());
        }
    }

    // 反序列化已有配方里的 services 映射，跳过非法的空键或非 Map 脏项
    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadExistingServices(String raw) {
        Map<String, Object> services = new LinkedHashMap<>();
        if (raw.isBlank()) return services;
        Map<String, Object> existing = Jsons.mapper().readValue(raw, Map.class);
        if (existing == null || !(existing.get("services") instanceof Map<?, ?> entries)) return services;
        for (Map.Entry<?, ?> entry : entries.entrySet()) {
            if (entry.getKey() != null && entry.getValue() instanceof Map<?, ?>) {
                services.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return services;
    }
}
