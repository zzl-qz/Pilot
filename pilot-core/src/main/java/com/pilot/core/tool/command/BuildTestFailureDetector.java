package com.pilot.core.tool.command;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 构建与测试命令生态识别器：按命令段线性识别 Maven/Gradle、JS/TS、Pytest、Cargo 与 Go 构建测试生态
 */
final class BuildTestFailureDetector {

    private static final Set<String> MAVEN_GOALS =
        Set.of("test", "verify", "compile", "test-compile", "package", "install", "check", "build", "integration-test");
    private static final Set<String> JS_DIRECT_TOOLS = Set.of("vitest", "jest", "mocha", "tsc", "playwright", "tsx");
    private static final Set<String> CARGO_SUBCOMMANDS = Set.of("test", "check", "build", "clippy");
    private static final Set<String> GO_SUBCOMMANDS = Set.of("test", "build", "vet");
    private static final Set<String> PYTHON_WRAPPER_TOOLS = Set.of("uv", "poetry", "pipenv", "pdm");
    private static final Set<String> PYTHON_WRAPPER_VALUED_FLAGS = Set.of("--with", "--without", "--python", "-p",
        "--directory", "--project", "-c", "--group", "--extra", "--env-file");

    private BuildTestFailureDetector() {
    }

    /**
     * 识别命令所属的构建/测试生态；串联或带环境变量前缀的命令按各命令段线性检测
     */
    static BuildTestFailureDigest.Kind detectKind(String command) {
        if (command == null || command.isBlank()) {
            return BuildTestFailureDigest.Kind.NONE;
        }
        CommandChain.Parsed parsed = CommandChain.parse(command.strip());
        if (parsed.error() != null || parsed.segments().isEmpty()) {
            return detectSegmentKind(List.of(command.strip().split("\\s+")));
        }
        for (CommandChain.Segment segment : parsed.segments()) {
            BuildTestFailureDigest.Kind kind = detectSegmentKind(segment.tokens());
            if (kind != BuildTestFailureDigest.Kind.NONE) return kind;
        }
        return BuildTestFailureDigest.Kind.NONE;
    }

    // 识别单个命令段的构建/测试生态：先剥离环境变量前缀和包装器，再按可执行名及子命令判断
    private static BuildTestFailureDigest.Kind detectSegmentKind(List<String> rawTokens) {
        if (rawTokens == null || rawTokens.isEmpty()) {
            return BuildTestFailureDigest.Kind.NONE;
        }
        List<String> tokens = unwrapEffectiveTokens(rawTokens);
        if (tokens.isEmpty()) {
            return BuildTestFailureDigest.Kind.NONE;
        }

        // Python 解释器和 uv/poetry 等包装器需要进一步看里面跑的是不是 pytest/unittest
        String exec = CommandPolicy.leaf(tokens.getFirst()).toLowerCase(Locale.ROOT);
        if (isPythonExecutable(exec)) {
            return isPythonTestModule(tokens) ? BuildTestFailureDigest.Kind.PYTEST : BuildTestFailureDigest.Kind.NONE;
        }
        if (PYTHON_WRAPPER_TOOLS.contains(exec)) {
            return isWrappedPytestCommand(tokens) ? BuildTestFailureDigest.Kind.PYTEST
                : BuildTestFailureDigest.Kind.NONE;
        }

        // 其余按 Maven/Gradle、JS/TS、pytest、Cargo、Go 直接分派
        return switch (exec) {
            case "mvn", "mvnw", "gradle", "gradlew" -> hasAnyToken(tokens, MAVEN_GOALS)
                ? BuildTestFailureDigest.Kind.MAVEN : BuildTestFailureDigest.Kind.NONE;
            case "vitest", "jest", "mocha", "tsc", "playwright" -> BuildTestFailureDigest.Kind.JS;
            case "npm", "pnpm", "yarn", "bun", "npx", "tsx" -> isJsTestOrBuild(tokens)
                ? BuildTestFailureDigest.Kind.JS : BuildTestFailureDigest.Kind.NONE;
            case "node" -> isNodeTestOrGateScript(tokens) ? BuildTestFailureDigest.Kind.JS
                : BuildTestFailureDigest.Kind.NONE;
            case "pytest" -> BuildTestFailureDigest.Kind.PYTEST;
            case "cargo" -> hasAnyToken(tokens, CARGO_SUBCOMMANDS) ? BuildTestFailureDigest.Kind.CARGO
                : BuildTestFailureDigest.Kind.NONE;
            case "go" -> hasAnyToken(tokens, GO_SUBCOMMANDS) ? BuildTestFailureDigest.Kind.GO
                : BuildTestFailureDigest.Kind.NONE;
            default -> BuildTestFailureDigest.Kind.NONE;
        };
    }

    private static boolean isPythonExecutable(String exec) {
        return "python".equals(exec) || "python3".equals(exec) || "py".equals(exec) || exec.startsWith("python3.");
    }

    // 识别 uv run / poetry run / pdm run 后面包裹的 pytest 或 python -m pytest/unittest 调用
    private static boolean isWrappedPytestCommand(List<String> tokens) {
        // 先定位 run 子命令的位置，没有 run 说明不是执行测试命令
        int runIdx = -1;
        for (int i = 1; i < tokens.size(); i++) {
            if ("run".equalsIgnoreCase(tokens.get(i))) {
                runIdx = i;
                break;
            }
        }
        if (runIdx < 0 || runIdx + 1 >= tokens.size()) {
            return false;
        }

        // 跳过 run 后面的 --with/--python 等包装器选项，检查真正被拉起的可执行命令
        for (int i = runIdx + 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if ("--".equals(token)) {
                continue;
            }
            if (PYTHON_WRAPPER_VALUED_FLAGS.contains(token.toLowerCase(Locale.ROOT))) {
                i++;
                continue;
            }
            if (token.startsWith("-")) {
                continue;
            }
            String leaf = CommandPolicy.leaf(token);
            if ("pytest".equals(leaf)) {
                return true;
            }
            return isPythonExecutable(leaf) && isPythonTestModule(tokens.subList(i, tokens.size()));
        }
        return false;
    }

    // 剥掉 NAME=val 前缀和 env/timeout 等包装器，露出真正干活的命令词列表
    private static List<String> unwrapEffectiveTokens(List<String> rawTokens) {
        CommandPolicy.Prefix prefix = CommandPolicy.prefix(rawTokens);
        List<String> stripped = prefix.error() == null && !prefix.tokens().isEmpty() ? prefix.tokens() : rawTokens;
        return CommandPolicy.unwrapWrappers(stripped).tokens();
    }

    // 检查参数里是否包含目标子命令或 Maven/Gradle 带前缀目标（如 surefire:test / :module:test）
    private static boolean hasAnyToken(List<String> tokens, Set<String> targets) {
        for (int i = 1; i < tokens.size(); i++) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            int colon = lower.lastIndexOf(':');
            if (targets.contains(lower) || (colon >= 0 && targets.contains(lower.substring(colon + 1)))) {
                return true;
            }
        }
        return false;
    }

    // 判断 npm/pnpm/yarn/bun/npx/tsx 是否在跑测试、构建、类型检查或测试脚本
    private static boolean isJsTestOrBuild(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            if (!lower.startsWith("-") && (lower.equals("test") || lower.startsWith("test:")
                || lower.startsWith("test-") || lower.equals("build") || lower.equals("typecheck")
                || lower.equals("check") || JS_DIRECT_TOOLS.contains(lower) || isJsScriptTarget(lower))) {
                return true;
            }
        }
        return false;
    }

    // 判断 node 调用是否为内置 --test 或运行 *.test.* / smoke / verify / e2e 类脚本
    private static boolean isNodeTestOrGateScript(List<String> tokens) {
        return tokens.contains("--test") || tokens.stream().skip(1).map(t -> t.toLowerCase(Locale.ROOT))
            .anyMatch(lower -> !lower.startsWith("-") && isJsScriptTarget(lower));
    }

    private static boolean isJsScriptTarget(String lower) {
        boolean isScript = lower.endsWith(".mjs") || lower.endsWith(".cjs") || lower.endsWith(".js")
            || lower.endsWith(".ts") || lower.endsWith(".tsx");
        return isScript && (lower.contains(".test.") || lower.contains(".spec.") || lower.contains("smoke")
            || lower.contains("verify") || lower.contains("quality-gate") || lower.contains("e2e"));
    }

    // 检查 python -m 后跟的是否为 pytest 或标准库 unittest
    private static boolean isPythonTestModule(List<String> tokens) {
        for (int i = 1; i < tokens.size() - 1; i++) {
            if ("-m".equals(tokens.get(i))) {
                String mod = tokens.get(i + 1).toLowerCase(Locale.ROOT);
                return "pytest".equals(mod) || "unittest".equals(mod);
            }
        }
        return false;
    }
}
