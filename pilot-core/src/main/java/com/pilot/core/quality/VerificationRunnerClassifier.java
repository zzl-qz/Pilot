package com.pilot.core.quality;

import com.pilot.core.quality.VerificationCheck.Kind;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * JS/TS 包管理器脚本、Node 脚本以及常见测试运行器与静态分析器命令分类器
 */
final class VerificationRunnerClassifier {

    private static final int MAX_SCRIPT_RESOLVE_DEPTH = 2; // package.json 脚本体最大递归解析深度
    private static final Set<String> TEST_RUNNERS = Set.of(
            "jest", "vitest", "mocha", "ava", "jasmine", "playwright",
            "cypress", "pytest", "unittest", "rspec", "phpunit"); // 独立测试运行器
    private static final Set<String> ANALYZERS = Set.of(
            "tsc", "eslint", "mypy", "pyright", "ruff", "checkstyle",
            "detekt", "shellcheck", "flake8", "pylint", "rubocop", "phpstan", "psalm"); // 独立静态分析工具
    private static final Set<String> JS_PACKAGE_MANAGERS = Set.of("npm", "pnpm", "yarn", "bun"); // JS 包管理器
    private static final Set<String> JS_EXEC_RUNNERS = Set.of("npx", "pnpx", "bunx"); // 临时执行运行器
    private static final Set<String> PM_VALUE_FLAGS = Set.of(
            "--prefix", "--workspace", "-w", "--dir", "-c", "--cwd", "--filter", "-f"); // 带值包管理器前缀选项
    private static final Set<String> PM_EQUALS_FLAGS = Set.of(
            "--prefix", "--workspace", "--dir", "--cwd", "--filter"); // 等号形式包管理器选项
    private static final Set<String> PM_BOOL_FLAGS = Set.of(
            "-r", "--recursive", "--silent", "-s", "--if-present"); // 布尔包管理器选项
    private static final Set<String> BIOME_CHECK_SUBCOMMANDS = Set.of("check", "lint", "ci"); // biome 校验子命令
    private static final Set<String> SCRIPT_TESTS = Set.of(
            "test", "e2e", "integration", "smoke", "behavior", "behaviour"); // 测试脚本前缀
    private static final Set<String> SCRIPT_BUILDS = Set.of("build", "compile", "package", "assemble"); // 构建脚本前缀
    private static final Set<String> SCRIPT_CHECKS = Set.of("lint", "typecheck", "check", "verify"); // 检查脚本前缀
    private static final Set<String> STATIC_SCRIPT_WORDS = Set.of(
            "type", "types", "typecheck", "lint", "format", "fmt", "style", "tsc", "eslint", "biome",
            "prettier", "syntax", "schema", "doc", "docs", "link", "links", "contract", "contracts",
            "spelling", "audit", "deps", "imports", "cycles", "size", "bundle", "a11y", "css", "html",
            "json", "yaml", "xml", "md", "markdown"); // 静态检查域后缀词
    private static final Set<String> STATIC_TOOL_PREFIXES = Set.of(
            "biome", "eslint", "tsc", "prettier", "stylelint",
            "lint", "type", "types", "typecheck", "format", "fmt", "style", "syntax"); // 静态检查工具前缀

    private VerificationRunnerClassifier() {
    }

    static boolean isPackageManager(String executable) {
        return JS_PACKAGE_MANAGERS.contains(executable);
    }

    static Kind classifyMakeTarget(String target) {
        if (SCRIPT_TESTS.contains(target)) {
            return Kind.TEST;
        }
        if (SCRIPT_BUILDS.contains(target)) {
            return Kind.BUILD;
        }
        if (SCRIPT_CHECKS.contains(target)) {
            return Kind.STATIC_ANALYSIS;
        }
        return Kind.OTHER;
    }

    /**
     * 分类 `npx/pnpx/bunx`、`node`、`tsc`、`biome`、`prettier` 以及独立测试运行器与静态分析器
     */
    static Kind classifyDirectRunnerOrAnalyzer(String executable, List<String> tokens, List<String> args) {
        if (JS_EXEC_RUNNERS.contains(executable)) {
            return classifyRunner(args);
        }
        if ("node".equals(executable)) {
            return classifyNode(args);
        }
        if ("tsc".equals(executable)) {
            return Kind.BUILD;
        }
        if ("biome".equals(executable)) {
            return !args.isEmpty() && BIOME_CHECK_SUBCOMMANDS.contains(args.getFirst())
                    ? Kind.STATIC_ANALYSIS : Kind.OTHER;
        }
        if (TEST_RUNNERS.contains(executable) || ANALYZERS.contains(executable) || "prettier".equals(executable)) {
            return classifyRunner(tokens);
        }
        return null;
    }

    /**
     * 分类 `npm` / `pnpm` / `yarn` / `bun` 命令，并在提供工作目录时结合 `package.json` 脚本体递归判定
     */
    static Kind classifyPackageManager(List<String> args, List<String> origTokens, Path workingDir, int depth) {
        int index = skipPackageManagerFlags(args);
        if (index < 0 || index >= args.size() || args.get(index).startsWith("-")) {
            return Kind.OTHER;
        }
        List<String> command = unwrapWorkspaceSubcommand(args.subList(index, args.size()));
        if ("exec".equals(command.getFirst()) || "dlx".equals(command.getFirst())) {
            return classifyRunner(command.subList(1, command.size()));
        }
        Kind directRunner = classifyRunner(command);
        if (directRunner != Kind.OTHER) {
            return directRunner;
        }
        int scriptIndex = "run".equals(command.getFirst()) ? 1 : 0;
        if (scriptIndex >= command.size()) {
            return Kind.OTHER;
        }
        String rawScript = command.get(scriptIndex);
        Kind fromManifest = resolveScriptFromManifest(rawScript, origTokens, workingDir, depth);
        return fromManifest != Kind.OTHER ? fromManifest : classifyPackageScript(rawScript);
    }

    private static int skipPackageManagerFlags(List<String> args) {
        if (args.isEmpty()) {
            return -1;
        }
        int index = 0;
        while (index < args.size()) {
            String option = args.get(index);
            if (PM_VALUE_FLAGS.contains(option)) {
                if (index + 1 >= args.size() || args.get(index + 1).startsWith("-")) {
                    return -1;
                }
                index += 2;
            } else if (hasEqualsPrefixFlag(option) || PM_BOOL_FLAGS.contains(option)) {
                index++;
            } else {
                break;
            }
        }
        return index;
    }

    private static boolean hasEqualsPrefixFlag(String option) {
        return PM_EQUALS_FLAGS.stream()
                .anyMatch(flag -> option.startsWith(flag + "=") && option.length() > flag.length() + 1);
    }

    private static List<String> unwrapWorkspaceSubcommand(List<String> command) {
        if ("workspace".equals(command.getFirst()) && command.size() >= 3) {
            return command.subList(2, command.size());
        }
        if ("workspaces".equals(command.getFirst()) && command.size() >= 3 && "run".equals(command.get(1))) {
            return command.subList(2, command.size());
        }
        return command;
    }

    private static Kind resolveScriptFromManifest(String rawScript, List<String> origTokens, Path workingDir,
            int depth) {
        if (workingDir == null || depth >= MAX_SCRIPT_RESOLVE_DEPTH) {
            return Kind.OTHER;
        }
        Path targetDir = VerificationProjectScope.selectedProject(workingDir, origTokens);
        String body = VerificationProjectScope.readPackageJsonScript(targetDir, rawScript);
        return body.isBlank() ? Kind.OTHER : classifyScriptBody(rawScript, body, targetDir, depth + 1);
    }

    private static Kind classifyScriptBody(String rawScript, String body, Path targetDir, int depth) {
        if (isStaticNamedScript(rawScript)) {
            return Kind.STATIC_ANALYSIS;
        }
        String lowerBody = body.strip().toLowerCase(Locale.ROOT);
        if (lowerBody.startsWith("tsc ") || lowerBody.equals("tsc") || lowerBody.startsWith("eslint")
                || lowerBody.startsWith("biome ") || lowerBody.startsWith("prettier ")
                || lowerBody.contains(" --check")) {
            return Kind.STATIC_ANALYSIS;
        }
        return VerificationCommandClassifier.classifyCommandInternal(body, targetDir, depth);
    }

    private static Kind classifyPackageScript(String rawScript) {
        String[] parts = rawScript.split(":", 2);
        String prefix = parts[0];
        String suffix = parts.length > 1 ? parts[1] : "";
        if (SCRIPT_TESTS.contains(prefix) || prefix.startsWith("test-") || prefix.startsWith("test_")
                || prefix.endsWith("-test") || prefix.endsWith("_test")
                || prefix.endsWith("-tests") || prefix.endsWith("_tests")) {
            return Kind.TEST;
        }
        if (SCRIPT_BUILDS.contains(prefix) || prefix.startsWith("build-") || prefix.startsWith("build_")
                || prefix.endsWith("-build") || prefix.endsWith("_build")) {
            return Kind.BUILD;
        }
        if (("check".equals(prefix) || "verify".equals(prefix)) && !suffix.isEmpty()) {
            return isStaticDomainSuffix(suffix) ? Kind.STATIC_ANALYSIS : Kind.TEST;
        }
        if ((prefix.startsWith("check-") || prefix.startsWith("verify-")) && prefix.length() > 6) {
            String domain = prefix.substring(prefix.indexOf('-') + 1);
            return isStaticDomainSuffix(domain) ? Kind.STATIC_ANALYSIS : Kind.TEST;
        }
        if (STATIC_TOOL_PREFIXES.contains(prefix)
                && ("check".equals(suffix) || "ci".equals(suffix) || "lint".equals(suffix)
                        || "verify".equals(suffix))) {
            return Kind.STATIC_ANALYSIS;
        }
        if (SCRIPT_CHECKS.contains(prefix) || "type-check".equals(prefix) || "check-types".equals(prefix)
                || prefix.startsWith("lint-") || prefix.startsWith("lint_") || prefix.startsWith("typecheck-")) {
            return Kind.STATIC_ANALYSIS;
        }
        return Kind.OTHER;
    }

    private static boolean isStaticNamedScript(String rawScript) {
        String[] parts = rawScript.split(":", 2);
        String prefix = parts[0];
        String suffix = parts.length > 1 ? parts[1] : "";
        if (("check".equals(prefix) || "verify".equals(prefix)) && !suffix.isEmpty()) {
            return isStaticDomainSuffix(suffix);
        }
        return STATIC_TOOL_PREFIXES.contains(prefix) && !suffix.isEmpty();
    }

    private static boolean isStaticDomainSuffix(String suffix) {
        if (suffix == null || suffix.isBlank()) {
            return true;
        }
        String[] tokens = suffix.split("[:_-]+");
        boolean hasToken = false;
        for (String tok : tokens) {
            if (tok.isEmpty()) {
                continue;
            }
            hasToken = true;
            if (STATIC_SCRIPT_WORDS.contains(tok)) {
                return true;
            }
        }
        return !hasToken;
    }

    private static Kind classifyRunner(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        String runner = ShellCommandSupport.bare(args.getFirst());
        List<String> runnerArgs = args.subList(1, args.size());
        if ("playwright".equals(runner)) {
            return !runnerArgs.isEmpty() && "test".equals(runnerArgs.getFirst()) ? Kind.TEST : Kind.OTHER;
        }
        if ("cypress".equals(runner)) {
            return !runnerArgs.isEmpty() && "run".equals(runnerArgs.getFirst()) ? Kind.TEST : Kind.OTHER;
        }
        if ("biome".equals(runner)) {
            return !runnerArgs.isEmpty() && BIOME_CHECK_SUBCOMMANDS.contains(runnerArgs.getFirst())
                    ? Kind.STATIC_ANALYSIS : Kind.OTHER;
        }
        if ("tsc".equals(runner)) {
            return Kind.BUILD;
        }
        if (TEST_RUNNERS.contains(runner)) {
            if (runnerArgs.contains("--list")
                    || ShellCommandSupport.hasAnyFlag(runnerArgs, ShellCommandSupport.PYTEST_DRY_RUN_FLAGS)) {
                return Kind.OTHER;
            }
            return Kind.TEST;
        }
        if ("prettier".equals(runner) && args.contains("--check")) {
            return Kind.FORMAT_CHECK;
        }
        return ANALYZERS.contains(runner) ? Kind.STATIC_ANALYSIS : Kind.OTHER;
    }

    private static Kind classifyNode(List<String> args) {
        if (args.contains("--test") || args.stream().anyMatch(token -> token.startsWith("--test="))) {
            return Kind.TEST;
        }
        if (args.contains("--check")) {
            return Kind.STATIC_ANALYSIS;
        }
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        Kind runnerKind = classifyRunner(args);
        if (runnerKind != Kind.OTHER) {
            return runnerKind;
        }
        String script = ShellCommandSupport.scriptName(ShellCommandSupport.bare(args.getFirst()));
        if (SCRIPT_TESTS.contains(script) || script.endsWith("-smoke") || script.endsWith(".test")
                || script.startsWith("test-")) {
            return Kind.TEST;
        }
        if (script.startsWith("check-") || script.startsWith("verify-")) {
            String domain = script.substring(script.indexOf('-') + 1);
            return isStaticDomainSuffix(domain) ? Kind.STATIC_ANALYSIS : Kind.TEST;
        }
        if (SCRIPT_CHECKS.contains(script) || script.startsWith("lint-")) {
            return Kind.STATIC_ANALYSIS;
        }
        if (SCRIPT_BUILDS.contains(script) || script.startsWith("build-") || script.startsWith("compile-")) {
            return Kind.BUILD;
        }
        return Kind.OTHER;
    }
}
