package com.pilot.core.quality;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 命令行词法拆分、环境前缀剥离与摘要解析基础工具，供质量校验与范围比较协作复用
 */
final class ShellCommandSupport {

    static final Pattern SUMMARY = Pattern.compile("^(.*) → exit (-?\\d+)\\z", Pattern.DOTALL); // 命令摘要与退出码模式
    static final Set<String> PYTEST_DRY_RUN_FLAGS = Set.of("--collect-only", "--co"); // pytest 仅收集不执行标志

    private static final Pattern ENV_ASSIGNMENT = Pattern.compile("^[a-z_][a-z0-9_]*=.*$"); // 前置环境变量赋值模式
    private static final Pattern SKIP_TESTS = Pattern.compile("-d(?:skiptests|maven\\.test\\.skip)(?:=(?!false$).*)?"); // Maven 跳测参数模式
    private static final Set<String> ENV_WRAPPERS = Set.of("env", "cross-env"); // 环境变量包装命令
    private static final Set<String> SHELL_WRAPPERS = Set.of("bash", "sh", "zsh"); // Shell 包装命令
    private static final Set<String> BUILD_WRAPPER_SCRIPTS = Set.of("mvnw", "gradlew"); // 受信任的仓库构建包装脚本
    private static final Set<String> MAVEN_SKIP_TEST_FLAGS = Set.of(
            "-dskiptests", "-dskiptests=true", "-dmaven.test.skip", "-dmaven.test.skip=true",
            "-dmaven.test.skip.exec", "-dmaven.test.skip.exec=true"); // 明确跳过测试的 Maven 标志
    private static final Set<String> MAVEN_OUTPUT_OPTIONS = Set.of(
            "-q", "--quiet", "-B", "--batch-mode", "-e", "--errors", "-X", "--debug",
            "-DfailIfNoTests=false", "-Dsurefire.failIfNoSpecifiedTests=false",
            "-Dsurefire.useFile=false", "-Dsurefire.useFile=true",
            "-DredirectTestOutputToFile=false", "-DredirectTestOutputToFile=true"); // 不影响测试范围的 Maven 输出选项
    private static final List<String> WINDOWS_EXEC_SUFFIXES = List.of(".cmd", ".bat", ".exe"); // Windows 可执行后缀

    private ShellCommandSupport() {
    }

    /**
     * 匹配 `命令 → exit N` 形式的验证摘要
     */
    static Matcher matchSummary(String summary) {
        return SUMMARY.matcher(summary.strip());
    }

    /**
     * 按未加引号的 `&&` 拆分子命令；若出现未加引号的 `|`、`||`、`;` 或单个 `&` 则返回空
     */
    static Optional<List<String>> splitAndChain(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (escaped) {
                current.append(ch);
                escaped = false;
                continue;
            }
            if (ch == '\\' && quote != '\'') {
                current.append(ch);
                escaped = true;
                continue;
            }
            if (quote != 0 && ch == quote) {
                quote = 0;
                current.append(ch);
                continue;
            }
            if (quote != 0) {
                current.append(ch);
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                current.append(ch);
                continue;
            }
            if (ch == '|' || ch == ';') return Optional.empty();
            if (ch == '&' && (i + 1 >= command.length() || command.charAt(i + 1) != '&')) return Optional.empty();
            if (ch == '&' && !flushAndSegment(segments, current)) return Optional.empty();
            if (ch == '&') {
                i++;
                continue;
            }
            current.append(ch);
        }
        String tail = current.toString().strip();
        if (tail.isEmpty()) {
            return Optional.empty();
        }
        segments.add(tail);
        return Optional.of(segments);
    }

    private static boolean flushAndSegment(List<String> segments, StringBuilder current) {
        String part = current.toString().strip();
        if (part.isEmpty()) return false;
        segments.add(part);
        current.setLength(0);
        return true;
    }

    /**
     * 识别单双引号与转义字符，将单段命令切分为参数列表
     */
    static List<String> tokenizeQuoted(String segment) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inToken = false;
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (escaped) {
                current.append(ch);
                escaped = false;
                inToken = true;
                continue;
            }
            if (ch == '\\' && quote != '\'') {
                escaped = true;
                inToken = true;
                continue;
            }
            if (quote != 0 && ch == quote) {
                quote = 0;
                inToken = true;
                continue;
            }
            if (quote != 0) {
                current.append(ch);
                inToken = true;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                inToken = true;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                inToken = flushToken(tokens, current, inToken);
                continue;
            }
            current.append(ch);
            inToken = true;
        }
        if (escaped) {
            current.append('\\');
        }
        flushToken(tokens, current, inToken);
        return tokens;
    }

    private static boolean flushToken(List<String> tokens, StringBuilder current, boolean inToken) {
        if (!inToken) return false;
        tokens.add(current.toString());
        current.setLength(0);
        return false;
    }

    /**
     * 剥离前导 `env` / `cross-env` 与 `KEY=VALUE` 环境变量赋值（拒绝 `env -S` 等带选项形式），保留后续参数原始大小写
     */
    static List<String> stripEnvPrefix(List<String> tokens) {
        int index = skipEnvWrapper(tokens);
        if (index < 0) return List.of();
        while (index < tokens.size() && isEnvAssignment(tokens.get(index))) {
            index++;
        }
        return tokens.subList(index, tokens.size());
    }

    private static int skipEnvWrapper(List<String> tokens) {
        if (tokens.isEmpty() || !ENV_WRAPPERS.contains(bare(tokens.getFirst().toLowerCase(Locale.ROOT)))) {
            return 0;
        }
        return tokens.size() < 2 || tokens.get(1).startsWith("-") ? -1 : 1;
    }

    /**
     * 提取跨平台裸可执行文件名（去除路径段与 Windows `.cmd/.bat/.exe` 后缀）
     */
    static String bare(String executable) {
        String value = executable.replace('\\', '/');
        int slash = value.lastIndexOf('/');
        value = slash >= 0 ? value.substring(slash + 1) : value;
        for (String ext : WINDOWS_EXEC_SUFFIXES) {
            if (value.endsWith(ext) && value.length() > ext.length()) {
                return value.substring(0, value.length() - ext.length());
            }
        }
        return value;
    }

    static String scriptName(String path) {
        int dot = path.lastIndexOf('.');
        return dot > 0 ? path.substring(0, dot) : path;
    }

    static String lastSegment(String task) {
        int colon = task.lastIndexOf(':');
        return colon >= 0 ? task.substring(colon + 1) : task;
    }

    static boolean hasAnyFlag(List<String> args, Set<String> flags) {
        for (String arg : args) {
            if (flags.contains(arg)) {
                return true;
            }
        }
        return false;
    }

    static boolean isMavenSkipTestFlag(String lower) {
        return MAVEN_SKIP_TEST_FLAGS.contains(lower) || SKIP_TESTS.matcher(lower).matches();
    }

    static boolean matchesSkipTestsPattern(String lower) {
        return SKIP_TESTS.matcher(lower).matches();
    }

    static boolean hasMavenSkipTestFlag(List<String> args) {
        return hasAnyFlag(args, MAVEN_SKIP_TEST_FLAGS);
    }

    static boolean isMavenOutputOption(String tok) {
        return MAVEN_OUTPUT_OPTIONS.contains(tok);
    }

    static boolean isEnvWrapper(String bareLower) {
        return ENV_WRAPPERS.contains(bareLower);
    }

    static boolean isEnvAssignment(String token) {
        return token != null && ENV_ASSIGNMENT.matcher(token.toLowerCase(Locale.ROOT)).matches();
    }

    static boolean isShellWrapper(String bareLower) {
        return SHELL_WRAPPERS.contains(bareLower);
    }

    static boolean isBuildWrapperScript(String bareLower) {
        return BUILD_WRAPPER_SCRIPTS.contains(bareLower);
    }
}
