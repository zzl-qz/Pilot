package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;
import com.pilot.kit.wire.Jsons;

/** 自动学习的配方属于 Pilot 本机数据，不应修改被操作的项目。 */
final class RuntimeServiceRecipeStore {
    private static final Logger LOG = LoggerFactory.getLogger(RuntimeServiceRecipeStore.class);
    private static final long MAX_BYTES = 64L * 1024L;
    static final String SOURCE = "Pilot 本机服务记录";

    private RuntimeServiceRecipeStore() {
    }

    static Path file(Path workspace) throws IOException {
        String key = Sha256.hex(workspace.toRealPath().toString().getBytes(StandardCharsets.UTF_8));
        return PilotTemp.dataDir().resolve("projects").resolve(key).resolve("runtime-services.json");
    }

    static String read(Path workspace) {
        try {
            Path file = file(workspace);
            Path dataRoot = PilotTemp.dataDir().toRealPath();
            if (!Files.isRegularFile(file) || !file.toRealPath().startsWith(dataRoot)
                || Files.size(file) > MAX_BYTES) {
                return "";
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            LOG.debug("读取本机服务配方失败 ({}): {}", workspace, e.getMessage());
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    static void persist(Path workspace, String name, Map<String, Object> recipe) {
        try {
            Path file = file(workspace);
            Map<String, Object> services = new LinkedHashMap<>();
            String raw = read(workspace);
            if (!raw.isBlank()) {
                Map<String, Object> existing = Jsons.mapper().readValue(raw, Map.class);
                if (existing != null && existing.get("services") instanceof Map<?, ?> entries) {
                    entries.forEach((key, value) -> {
                        if (key != null && value instanceof Map<?, ?>) {
                            services.put(String.valueOf(key), value);
                        }
                    });
                }
            }
            services.put(name, recipe);
            String json = Jsons.mapper().writerWithDefaultPrettyPrinter()
                .writeValueAsString(Map.of("services", services)) + "\n";
            Files.createDirectories(file.getParent());
            FileTrees.writeAtomic(file, json);
        } catch (IOException | RuntimeException e) {
            LOG.debug("持久化本机服务配方失败 ({}): {}", workspace, e.getMessage());
        }
    }
}
