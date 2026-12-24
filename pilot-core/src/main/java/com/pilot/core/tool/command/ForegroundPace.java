package com.pilot.core.tool.command;

import java.util.Locale;
import java.util.Set;

/**
 * 前台命令驻留节奏判定工具：区分正常长耗时命令（编译、测试、依赖安装）与无输出疑似卡住的普通命令
 */
final class ForegroundPace {

    static final long SILENCE_LIMIT_MS = 60_000L; // 普通命令允许的最大静默等待毫秒数
    static final long HOLD_LIMIT_MS = 120_000L; // 任意前台命令单轮最长占用毫秒数
    static final long QUICK_FAIL_MS = 8_000L; // 快速失败判定阈值（毫秒）

    private static final Set<String> QUICK_INSPECTION_FLAGS =
        Set.of("-v", "-version", "--version", "-h", "--help", "help", "version"); // 立即返回的帮助/版本参数
    private static final Set<String> LONG_RUNNING_TOOLS =
        Set.of("cargo", "tsc", "vue-tsc", "vite", "next", "turbo", "nx", "biome", "eslint", "mypy", "pyright", "make",
            "cmake", "pip", "pip3", "uv", "poetry", "pytest", "playwright", "vitest", "jest", "cypress"); // 本身可能长时间静默的工具
    private static final Set<String> JS_PACKAGE_MANAGERS = Set.of("npm", "pnpm", "yarn", "bun", "npx");
    private static final Set<String> JS_LONG_SUBCOMMANDS =
        Set.of("test", "run", "build", "install", "ci", "exec", "dlx", "lint", "typecheck", "check", "add", "update");
    private static final Set<String> JVM_BUILD_TOOLS = Set.of("mvn", "mvnw", "gradle", "gradlew");
    private static final Set<String> JVM_BUILD_GOALS =
        Set.of("test", "verify", "package", "install", "build", "compile", "check", "clean");
    private static final Set<String> GO_LONG_SUBCOMMANDS =
        Set.of("test", "build", "run", "vet", "generate", "install", "mod");
    private static final Set<String> DOTNET_LONG_SUBCOMMANDS = Set.of("test", "build", "publish", "restore");

    enum Release {
        NONE, SILENT, STILL_WORKING
    }

    private ForegroundPace() {
    }

    /**
     * 判断命令是否属于测试、编译、类型检查、lint 或依赖安装等预期长耗时操作（纯版本/帮助查询除外）
     */
    static boolean expectsLong(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        // 纯版本/帮助查询（如 cargo --version）会秒返，绝不能当长耗时命令放宽静默超时
        String text = command.strip().toLowerCase(Locale.ROOT);
        String[] rawTokens = text.split("\\s+");
        if (isQuickVersionOrHelp(rawTokens)) {
            return false;
        }

        // 单遍扫描同时收集各生态“工具名 + 长耗时子命令”组合信号，命中独立长耗时工具直接返回 true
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

    /**
     * 根据静默时间与总持有时间决定是否应将前台命令转入后台
     */
    static Release release(boolean longCommand, long quietMs, long heldMs, long silenceLimitMs, long holdLimitMs) {
        if (!longCommand && quietMs >= silenceLimitMs) {
            return Release.SILENT;
        }
        if (heldMs >= holdLimitMs) {
            return Release.STILL_WORKING;
        }
        return Release.NONE;
    }

    private static boolean isQuickVersionOrHelp(String[] rawTokens) {
        return rawTokens.length == 2 && QUICK_INSPECTION_FLAGS.contains(rawTokens[1]);
    }

    // 去掉目录前缀和 Windows 可执行后缀，得到纯工具名用于匹配
    private static String bareToken(String raw) {
        String normalized = raw.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String leaf = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        if (leaf.endsWith(".exe") || leaf.endsWith(".cmd") || leaf.endsWith(".bat")) {
            leaf = leaf.substring(0, leaf.length() - 4);
        }
        return leaf;
    }
}
