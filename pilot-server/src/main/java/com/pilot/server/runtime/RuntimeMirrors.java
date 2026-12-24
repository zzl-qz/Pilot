package com.pilot.server.runtime;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;

/**
 * 浏览器与运行时的备用下载源配置；首次安装优先沿用父进程已有源配置，失败后回退镜像源。
 */
@Component
public class RuntimeMirrors {

    private static final String DEFAULT_NPM = "https://registry.npmmirror.com"; // 默认 npm 备用镜像源
    private static final String DEFAULT_CHROMIUM = "https://npmmirror.com/mirrors/playwright"; // 默认 Chromium 备用下载镜像
    private static final String NPM_REGISTRY_KEY = "npm_config_registry"; // npm 源环境变量名

    private final Map<String, String> npm; // npm 备用源环境变量表
    private final Map<String, String> chromium; // Playwright Chromium 备用源环境变量表

    public RuntimeMirrors(@Value("${pilot.runtime.npm-fallback-registry:" + DEFAULT_NPM + "}") String npmRegistry,
        @Value("${pilot.runtime.chromium-fallback-mirror:" + DEFAULT_CHROMIUM + "}") String chromiumMirror) {
        String registry = endpoint("pilot.runtime.npm-fallback-registry", npmRegistry);
        this.npm = Map.of(NPM_REGISTRY_KEY, registry);
        String chromiumUrl = stripTrailingSlashes(endpoint("pilot.runtime.chromium-fallback-mirror", chromiumMirror));
        this.chromium =
            Map.of("PLAYWRIGHT_DOWNLOAD_HOST", chromiumUrl, "PLAYWRIGHT_CHROMIUM_DOWNLOAD_HOST", chromiumUrl);
    }

    /** 返回使用默认镜像地址的实例 */
    public static RuntimeMirrors defaults() {
        return new RuntimeMirrors(DEFAULT_NPM, DEFAULT_CHROMIUM);
    }

    /** 返回 Chromium 下载阶段使用的备用镜像环境变量 */
    public Map<String, String> chromiumEnvironment() {
        return chromium;
    }

    /** 生成两轮 npm 安装环境：先沿用进程原环境，再叠加备用源与二进制镜像 */
    public List<Map<String, String>> npmAttempts(Map<String, String> binaryMirror) {
        Map<String, String> fallback = new LinkedHashMap<>(npm);
        if (binaryMirror != null && !binaryMirror.isEmpty()) {
            fallback.putAll(binaryMirror);
        }
        return List.of(Map.of(), Map.copyOf(fallback));
    }

    /**
     * 将覆盖项合并到子进程环境变量中；npm 同时识别大小写别名，覆盖前先移除已有大小写变体。
     */
    public static void applyEnvironment(Map<String, String> inherited, Map<String, String> overrides) {
        Checks.isNotNull(inherited, "inherited 不能为空");
        if (overrides == null || overrides.isEmpty()) {
            return;
        }
        if (overrides.containsKey(NPM_REGISTRY_KEY)) {
            inherited.keySet().removeIf(NPM_REGISTRY_KEY::equalsIgnoreCase);
        }
        inherited.putAll(overrides);
    }

    private static String endpoint(String property, String configured) {
        String valid = parseHttpEndpoint(configured);
        if (valid != null) return valid;
        throw new IllegalArgumentException(property + " 必须是无凭据、查询参数和片段的 HTTP(S) 地址");
    }

    /** 镜像地址只能填服务入口，不接收带用户凭据、查询参数或片段的地址。 */
    private static String parseHttpEndpoint(String configured) {
        if (configured == null) return null;
        try {
            URI uri = URI.create(configured.strip());
            boolean httpScheme = "https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme());
            if (!httpScheme || uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) {
                return null;
            }
            return uri.toASCIIString();
        } catch (IllegalArgumentException ignored) {
            // 仅在异常中暴露配置名，避免把误填的凭据或令牌写入日志
            return null;
        }
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return end == value.length() ? value : value.substring(0, end);
    }
}
