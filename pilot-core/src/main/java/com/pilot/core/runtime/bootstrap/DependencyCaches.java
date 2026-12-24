package com.pilot.core.runtime.bootstrap;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * 项目私有构建依赖缓存环境变量装配工具
 * <p>
 * 默认将 npm / electron / maven 缓存保存在项目私有目录内；若用户已显式配置对应环境变量（不区分大小写）则优先保留，
 * 不改动用户全局设置。供 JEP 458 源码直启编译，须保持零外部依赖，仅使用 JDK 内置 API。
 */
public final class DependencyCaches {

    private DependencyCaches() {
    }

    /**
     * 基于继承环境生成补齐默认依赖缓存目录的子进程环境变量映射
     */
    public static Map<String, String> environment(Path project, Map<String, String> inherited) {
        Map<String, String> result = new HashMap<>(inherited);
        Path root = project.toAbsolutePath().normalize();
        String configured = value(inherited, "PILOT_DEPENDENCY_CACHE");
        Path cache = configured.isBlank() ? root.resolve(".pilot/cache") : root.resolve(configured).normalize();

        putDefault(result, "npm_config_cache", cache.resolve("npm"));
        putDefault(result, "electron_config_cache", cache.resolve("electron"));
        putDefault(result, "PILOT_MAVEN_REPOSITORY", cache.resolve("maven"));
        return result;
    }

    // 仅当环境变量未显式配置（不区分大小写）时写入默认缓存路径，尊重用户已有全局设置
    private static void putDefault(Map<String, String> env, String key, Path directory) {
        if (value(env, key).isBlank()) {
            env.keySet().removeIf(existing -> existing.equalsIgnoreCase(key));
            env.put(key, directory.toString());
        }
    }

    private static String value(Map<String, String> env, String key) {
        return env.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(key))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse("");
    }
}
