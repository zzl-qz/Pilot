package com.pilot.core.verify;

import com.pilot.core.quality.VerificationCheck;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 实机 UI / API 路由改动识别器：判断改动集合是否触及前端页面、样式或 Web Controller / API 端点
 */
final class E2eLiveUiClassifier {

    private static final Set<String> UI_EXTENSIONS = Set.of(
            ".tsx", ".jsx", ".vue", ".svelte", ".astro",
            ".css", ".scss", ".sass", ".less", ".styl", ".html", ".htm"); // 前端视图与样式后缀
    private static final Set<String> FRONTEND_SCRIPT_EXTENSIONS = Set.of(
            ".ts", ".js", ".mjs", ".cjs"); // 前端脚本后缀
    private static final Set<String> FRONTEND_PATH_SEGMENTS = Set.of(
            "frontend", "web", "ui", "client", "pages", "components",
            "views", "layouts", "styles", "public", "webapp", "www"); // 前端目录特征段
    private static final Set<String> API_ROUTE_PATH_SEGMENTS = Set.of(
            "controller", "controllers", "route", "routes", "router", "routers",
            "api", "endpoint", "endpoints", "rest", "web", "servlet", "handler", "handlers"); // API/路由目录特征段
    private static final Pattern API_ROUTE_FILE_PATTERN = Pattern.compile(
            "(?i)(?:^|.*/)(?:[a-z0-9_$-]+(?:controller|resource|endpoint|router|routes|route|httphandler|apihandler|routehandler|servlet)\\.(?:java|kt|kts|cs|ts|js|mjs|cjs|go|py|rs|rb|php)|(?:views|urls|endpoints|routes|router|api)\\.py|(?:routes|router)\\.(?:ts|js|mjs|cjs))$"); // 典型 Web 控制器/路由文件名模式
    private static final Pattern UNIT_TEST_FILE_PATTERN = Pattern.compile(
            "(?i)(?:^|.*/)(?:__tests__/.*|.*\\.(?:test|spec)\\.[a-z0-9]+|.*(?:test|tests|it|itcase)\\.(?:java|kt|cs)|test_.*\\.py|.*_test\\.(?:py|go))$"); // 单元测试文件名排除模式

    private E2eLiveUiClassifier() {
    }

    static boolean requiresLiveUiE2e(Collection<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return false;
        }
        for (String raw : changedFiles) {
            if (isLiveUiOrApiFile(raw)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLiveUiOrApiFile(String raw) {
        if (!VerificationCheck.isVerifiableFile(raw)) {
            return false;
        }
        String normalized = raw.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (normalized.isEmpty() || UNIT_TEST_FILE_PATTERN.matcher(normalized).matches()) {
            return false;
        }
        if (UI_EXTENSIONS.stream().anyMatch(normalized::endsWith)
                || API_ROUTE_FILE_PATTERN.matcher(normalized).matches()) {
            return true;
        }

        // 检查目录段是否属于前端源码目录或后端 API 路由目录
        String[] segments = normalized.split("/");
        boolean inFrontendDir = false;
        boolean inApiDir = false;
        for (int i = 0; i < segments.length - 1; i++) {
            inFrontendDir |= FRONTEND_PATH_SEGMENTS.contains(segments[i]);
            inApiDir |= API_ROUTE_PATH_SEGMENTS.contains(segments[i]);
        }
        if (inFrontendDir && FRONTEND_SCRIPT_EXTENSIONS.stream().anyMatch(normalized::endsWith)) {
            return true;
        }
        return inApiDir && isBackendOrWebCodeExtension(normalized);
    }

    private static boolean isBackendOrWebCodeExtension(String normalized) {
        return normalized.endsWith(".java") || normalized.endsWith(".kt") || normalized.endsWith(".kts")
                || normalized.endsWith(".cs") || normalized.endsWith(".go") || normalized.endsWith(".py")
                || normalized.endsWith(".rs") || normalized.endsWith(".rb") || normalized.endsWith(".php")
                || FRONTEND_SCRIPT_EXTENSIONS.stream().anyMatch(normalized::endsWith);
    }
}
