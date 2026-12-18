package com.pilot.core.tool.command;

import java.util.Locale;
import java.util.Set;

/**
 * 前台命令要不要继续占着这一轮。
 * 几秒内失败由调用方单独处理。这里只区分「还在正常变慢」和「没输出，像卡住了」。
 */
final class ForegroundPace {
    static final long SILENCE_LIMIT_MS = 60_000L;
    static final long HOLD_LIMIT_MS = 120_000L;
    static final long QUICK_FAIL_MS = 8_000L;

    private static final Set<String> QUICK_INSPECTION_FLAGS =
        Set.of("-v", "-version", "--version", "-h", "--help", "help", "version");
    private static final Set<String> LONG_RUNNING_TOOLS =
        Set.of("cargo", "tsc", "vue-tsc", "vite", "next", "turbo", "nx", "biome", "eslint", "mypy", "pyright", "make",
            "cmake", "pip", "pip3", "uv", "poetry", "pytest", "playwright", "vitest", "jest", "cypress");
    private static final Set<String> JS_PACKAGE_MANAGERS = Set.of("npm", "pnpm", "yarn", "bun", "npx");
    private static final Set<String> JS_LONG_SUBCOMMANDS =
        Set.of("test", "run", "build", "install", "ci", "exec", "dlx", "lint", "typecheck", "check", "add", "update");
    private static final Set<String> JVM_BUILD_TOOLS = Set.of("mvn", "mvnw", "gradle", "gradlew");
    private static final Set<String> JVM_BUILD_GOALS =
        Set.of("test", "verify", "package", "install", "build", "compile", "check", "clean");
    private static final Set<String> GO_LONG_SUBCOMMANDS =
        Set.of("test", "build", "run", "vet", "generate", "install", "mod");
    private static final Set<String> DOTNET_LONG_SUBCOMMANDS = Set.of("test", "build", "publish", "restore");

    private ForegroundPace() {
    }

    enum Release {
        NONE, SILENT, STILL_WORKING
    }

    /** 测试、编译、类型检查、lint 与依赖安装这类命令本来就会静默跑很久；仅版本/帮助查询除外。 */
    static boolean expectsLong(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String text = command.strip().toLowerCase(Locale.ROOT);
        String[] rawTokens = text.split("\\s+");
        if (isQuickVersionOrHelp(rawTokens)) {
            return false;
        }
        boolean hasJvmBuild = false;
        boolean hasJvmGoal = false;
        boolean hasJsPm = false;
        boolean hasJsSub = false;
        boolean hasGo = false;
        boolean hasGoSub = false;
        boolean hasDotnet = false;
        boolean hasDotnetSub = false;
        boolean hasNode = false;
        boolean hasNodeTest = false;
        for (String raw : rawTokens) {
            String token = bareToken(raw);
            if (LONG_RUNNING_TOOLS.contains(token)) {
                return true;
            }
            if (JVM_BUILD_TOOLS.contains(token)) {
                hasJvmBuild = true;
            }
            if (JVM_BUILD_GOALS.contains(token) || token.contains("spring-boot")) {
                hasJvmGoal = true;
            }
            if (JS_PACKAGE_MANAGERS.contains(token)) {
                hasJsPm = true;
            }
            if (JS_LONG_SUBCOMMANDS.contains(token) || token.startsWith("test:") || token.startsWith("build:")) {
                hasJsSub = true;
            }
            if ("go".equals(token)) {
                hasGo = true;
            }
            if (GO_LONG_SUBCOMMANDS.contains(token)) {
                hasGoSub = true;
            }
            if ("dotnet".equals(token)) {
                hasDotnet = true;
            }
            if (DOTNET_LONG_SUBCOMMANDS.contains(token)) {
                hasDotnetSub = true;
            }
            if ("node".equals(token)) {
                hasNode = true;
            }
            if ("--test".equals(raw)) {
                hasNodeTest = true;
            }
        }
        return (hasJvmBuild && hasJvmGoal) || (hasJsPm && hasJsSub) || (hasGo && hasGoSub)
            || (hasDotnet && hasDotnetSub) || (hasNode && hasNodeTest);
    }

    private static boolean isQuickVersionOrHelp(String[] rawTokens) {
        return rawTokens.length == 2 && QUICK_INSPECTION_FLAGS.contains(rawTokens[1]);
    }

    private static String bareToken(String raw) {
        String normalized = raw.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String leaf = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        if (leaf.endsWith(".exe") || leaf.endsWith(".cmd") || leaf.endsWith(".bat")) {
            leaf = leaf.substring(0, leaf.length() - 4);
        }
        return leaf;
    }

    static Release release(boolean longCommand, long quietMs, long heldMs, long silenceLimitMs, long holdLimitMs) {
        if (!longCommand && quietMs >= silenceLimitMs) {
            return Release.SILENT;
        }
        if (heldMs >= holdLimitMs) {
            return Release.STILL_WORKING;
        }
        return Release.NONE;
    }
}
