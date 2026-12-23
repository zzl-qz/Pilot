package com.pilot.core.quality;

import lombok.Getter;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 严格判定一次已通过的验证命令是否覆盖先前失败的验证命令：
 * 工作目录、环境变量前缀与关键选项不一致时一律保守返回 false；
 * 仅在同工具链下生命周期更宽或等同、模块/路径为超集且测试过滤器更宽或等同时才判为覆盖
 */
final class VerificationScope {

    private static final Set<String> MAVEN_BROADENING = Set.of(
            "-am", "--also-make", "-amd", "--also-make-dependents"); // 放宽构建范围的 Maven 标志
    private static final Set<String> MAVEN_VALUE_FLAGS = Set.of(
            "-f", "--file", "-P", "--activate-profiles", "-s", "--settings", "-gs", "--global-settings",
            "-T", "--threads", "-rf", "--resume-from", "-l", "--log-file", "-t", "--toolchains", "-D"); // 带值 Maven 选项

    private VerificationScope() {
    }

    static ParsedMaven parseMavenCommand(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        ParsedCommand parsed = parseCommand(command);
        if (parsed == null || !isMaven(parsed.getExecutable())) {
            return null;
        }
        MavenScope scope = parseMavenScope(parsed.getArgs());
        if (scope == null) {
            return null;
        }
        return new ParsedMaven(parsed.getWorkDir(), scope.getRank(), scope.getRawRank(),
                scope.isAlsoMake(), scope.getModules(), scope.getPomFile());
    }

    static boolean supersedes(String passingKey, String failingKey) {
        if (passingKey == null || failingKey == null || passingKey.isBlank() || failingKey.isBlank()) {
            return false;
        }
        if (passingKey.equals(failingKey)) {
            return true;
        }
        ParsedCommand passing = parseCommand(passingKey);
        ParsedCommand failing = parseCommand(failingKey);
        if (passing == null || failing == null || !passing.getWorkDir().equals(failing.getWorkDir())
                || !passing.getEnv().equals(failing.getEnv())) {
            return false;
        }
        if (isMaven(passing.getExecutable()) && isMaven(failing.getExecutable())) {
            return mavenSupersedes(passing.getArgs(), failing.getArgs());
        }
        if (isGradle(passing.getExecutable()) && isGradle(failing.getExecutable())) {
            return GradleTestScope.supersedes(passing.getArgs(), failing.getArgs());
        }
        return NativeTestScope.supersedes(passing, failing);
    }

    static boolean selectorCovers(String passingSel, String failingSel, char memberSeparator) {
        if (passingSel.isEmpty() || passingSel.equals(failingSel)) {
            return true;
        }
        return !passingSel.contains(",") && !failingSel.contains(",")
                && failingSel.startsWith(passingSel + memberSeparator);
    }

    static String normalizeRelPath(String raw) {
        String normalized = raw == null ? "" : raw.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.isEmpty() ? "." : normalized;
    }

    private static ParsedCommand parseCommand(String command) {
        String trimmed = command.strip();
        if (trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
            return null;
        }
        Optional<List<String>> segments = ShellCommandSupport.splitAndChain(trimmed);
        if (segments.isEmpty()) {
            return null;
        }
        List<String> parts = segments.get();
        String workDir = "";
        int cmdIndex = 0;
        if (parts.size() == 2) {
            List<String> cdTokens = ShellCommandSupport.tokenizeQuoted(parts.getFirst());
            if (cdTokens.size() != 2 || !"cd".equals(cdTokens.getFirst())) {
                return null;
            }
            workDir = normalizeRelPath(cdTokens.get(1));
            cmdIndex = 1;
        } else if (parts.size() != 1) {
            return null;
        }
        return parseSegment(workDir, ShellCommandSupport.tokenizeQuoted(parts.get(cmdIndex)));
    }

    private static ParsedCommand parseSegment(String workDir, List<String> tokens) {
        if (tokens.isEmpty()) {
            return null;
        }
        Map<String, String> env = new LinkedHashMap<>();
        int idx = consumeEnv(tokens, env);
        if (idx < 0 || idx >= tokens.size()) {
            return null;
        }
        String executable = ShellCommandSupport.bare(tokens.get(idx).toLowerCase(Locale.ROOT));
        List<String> args = tokens.subList(idx + 1, tokens.size());
        if (!ShellCommandSupport.isShellWrapper(executable)) {
            return new ParsedCommand(workDir, Map.copyOf(env), executable, List.copyOf(args));
        }
        if (args.isEmpty() || args.getFirst().startsWith("-")) {
            return null;
        }
        String wrapped = ShellCommandSupport.bare(args.getFirst().toLowerCase(Locale.ROOT));
        if (!ShellCommandSupport.isBuildWrapperScript(wrapped)) {
            return null;
        }
        return new ParsedCommand(workDir, Map.copyOf(env), wrapped, List.copyOf(args.subList(1, args.size())));
    }

    private static int consumeEnv(List<String> tokens, Map<String, String> env) {
        int idx = 0;
        String firstLower = ShellCommandSupport.bare(tokens.getFirst().toLowerCase(Locale.ROOT));
        if (ShellCommandSupport.isEnvWrapper(firstLower)) {
            if (tokens.size() < 2 || tokens.get(1).startsWith("-")) {
                return -1;
            }
            idx = 1;
        }
        while (idx < tokens.size() && ShellCommandSupport.isEnvAssignment(tokens.get(idx))) {
            String item = tokens.get(idx++);
            int eq = item.indexOf('=');
            env.put(item.substring(0, eq), item.substring(eq + 1));
        }
        return idx;
    }

    private static boolean isMaven(String exec) {
        return "mvn".equals(exec) || "mvnw".equals(exec);
    }

    private static boolean isGradle(String exec) {
        return "gradle".equals(exec) || "gradlew".equals(exec);
    }

    private static boolean mavenSupersedes(List<String> passingArgs, List<String> failingArgs) {
        MavenScope passing = parseMavenScope(passingArgs);
        MavenScope failing = parseMavenScope(failingArgs);
        if (passing == null || failing == null || passing.getRank() < failing.getRank()) {
            return false;
        }
        boolean modulesCovered = passing.getModules().isEmpty()
                || (!failing.getModules().isEmpty() && passing.getModules().containsAll(failing.getModules()));
        return modulesCovered && passing.getExtraOptions().equals(failing.getExtraOptions())
                && passing.getCustomGoals().containsAll(failing.getCustomGoals())
                && selectorCovers(passing.getTestSelector(), failing.getTestSelector(), '#')
                && selectorCovers(passing.getItSelector(), failing.getItSelector(), '#');
    }

    private static MavenScope parseMavenScope(List<String> args) {
        MavenBuilder b = new MavenBuilder();
        for (int i = 0; i < args.size(); i++) {
            int next = consumeMavenToken(args, i, b);
            if (next < 0) {
                return null;
            }
            i = next;
        }
        int effectiveRank = b.skipTests && b.rank >= 4 ? 2 : b.rank;
        if (effectiveRank == 0 && b.customGoals.isEmpty()) {
            return null;
        }
        return new MavenScope(effectiveRank, b.rank, b.alsoMake, b.pomFile, Set.copyOf(b.modules),
                b.testSelector, b.itSelector, Set.copyOf(b.extraOptions), Set.copyOf(b.customGoals));
    }

    private static int consumeMavenToken(List<String> args, int i, MavenBuilder b) {
        String tok = args.get(i);
        String lower = tok.toLowerCase(Locale.ROOT);
        if (ShellCommandSupport.isMavenSkipTestFlag(lower)) {
            b.skipTests = true;
            return i;
        }
        if (MAVEN_BROADENING.contains(tok) || ShellCommandSupport.isMavenOutputOption(tok)) {
            if ("-am".equals(tok) || "--also-make".equals(tok)) {
                b.alsoMake = true;
            }
            return i;
        }
        if ("-pl".equals(tok) || "--projects".equals(tok)) {
            if (i + 1 >= args.size()) {
                return -1;
            }
            addNormalizedCsv(b.modules, args.get(i + 1));
            return i + 1;
        }
        if (tok.startsWith("-pl=") || tok.startsWith("--projects=")) {
            addNormalizedCsv(b.modules, tok.substring(tok.indexOf('=') + 1));
            return i;
        }
        if (tok.startsWith("-Dtest=")) {
            b.testSelector = tok.substring("-Dtest=".length()).strip();
            return i;
        }
        if (tok.startsWith("-Dit.test=")) {
            b.itSelector = tok.substring("-Dit.test=".length()).strip();
            return i;
        }
        return consumeMavenOptionOrGoal(args, i, tok, lower, b);
    }

    private static int consumeMavenOptionOrGoal(List<String> args, int i, String tok, String lower, MavenBuilder b) {
        if (MAVEN_VALUE_FLAGS.contains(tok)) {
            if (i + 1 >= args.size()) {
                return -1;
            }
            if ("-f".equals(tok) || "--file".equals(tok)) {
                b.pomFile = normalizeRelPath(args.get(i + 1));
            }
            b.extraOptions.add(normalizeMavenOption(tok, args.get(i + 1)));
            return i + 1;
        }
        if (tok.startsWith("-")) {
            String normalized = normalizeSingleMavenOption(tok);
            if (normalized.startsWith("-f=")) {
                b.pomFile = normalized.substring(3);
            }
            b.extraOptions.add(normalized);
            return i;
        }
        if (!"clean".equals(lower)) {
            int rank = mavenGoalRank(lower);
            if (rank > 0) {
                b.rank = Math.max(b.rank, rank);
            } else {
                b.customGoals.add(lower);
            }
        }
        return i;
    }

    private static String normalizeMavenOption(String flag, String value) {
        if ("-P".equals(flag) || "--activate-profiles".equals(flag)) {
            return "-P" + value;
        }
        if ("-f".equals(flag) || "--file".equals(flag)) {
            return "-f=" + normalizeRelPath(value);
        }
        return flag + "=" + value;
    }

    private static String normalizeSingleMavenOption(String tok) {
        if (tok.startsWith("--activate-profiles=")) {
            return "-P" + tok.substring("--activate-profiles=".length());
        }
        if (tok.startsWith("--file=")) {
            return "-f=" + normalizeRelPath(tok.substring("--file=".length()));
        }
        if (tok.startsWith("-f") && tok.length() > 2 && !tok.startsWith("-f=")) {
            return "-f=" + normalizeRelPath(tok.substring(2));
        }
        return tok;
    }

    private static int mavenGoalRank(String goal) {
        return switch (goal) {
            case "install" -> 7;
            case "verify" -> 6;
            case "package" -> 5;
            case "test" -> 4;
            case "surefire:test" -> 3;
            case "test-compile" -> 2;
            case "compile" -> 1;
            default -> 0;
        };
    }

    private static void addNormalizedCsv(Set<String> target, String csv) {
        for (String item : csv.split(",")) {
            String normalized = normalizeRelPath(item);
            if (!normalized.isEmpty()) {
                target.add(normalized);
            }
        }
    }

    @Getter
    static class ParsedCommand {

        private final String workDir; // 前导 cd 切换的相对工作目录
        private final Map<String, String> env; // 前导环境变量映射
        private final String executable; // 归一化裸可执行文件名
        private final List<String> args; // 可执行文件后续参数

        ParsedCommand(String workDir, Map<String, String> env, String executable, List<String> args) {
            this.workDir = workDir;
            this.env = env;
            this.executable = executable;
            this.args = args;
        }
    }

    @Getter
    static class ParsedMaven {

        private final String workDir; // 前导 cd 工作目录
        private final int effectiveRank; // 计入跳测降级后的有效生命周期等级
        private final int rawRank; // 原始生命周期最高等级
        private final boolean alsoMake; // 是否显式携带 -am/--also-make
        private final Set<String> modules; // -pl 选中的模块集合
        private final String pomFile; // -f 指定的 POM 路径

        ParsedMaven(String workDir, int effectiveRank, int rawRank, boolean alsoMake, Set<String> modules,
                String pomFile) {
            this.workDir = workDir;
            this.effectiveRank = effectiveRank;
            this.rawRank = rawRank;
            this.alsoMake = alsoMake;
            this.modules = modules;
            this.pomFile = pomFile;
        }
    }

    @Getter
    private static class MavenScope {

        private final int rank; // 有效生命周期等级
        private final int rawRank; // 原始生命周期等级
        private final boolean alsoMake; // 是否携带 -am/--also-make
        private final String pomFile; // -f 指定的 POM 文件
        private final Set<String> modules; // 选中的模块集合
        private final String testSelector; // -Dtest 选择器
        private final String itSelector; // -Dit.test 选择器
        private final Set<String> extraOptions; // 其余影响语义的参数集合
        private final Set<String> customGoals; // 非标准生命周期插件目标

        MavenScope(int rank, int rawRank, boolean alsoMake, String pomFile, Set<String> modules, String testSelector,
                String itSelector, Set<String> extraOptions, Set<String> customGoals) {
            this.rank = rank;
            this.rawRank = rawRank;
            this.alsoMake = alsoMake;
            this.pomFile = pomFile;
            this.modules = modules;
            this.testSelector = testSelector;
            this.itSelector = itSelector;
            this.extraOptions = extraOptions;
            this.customGoals = customGoals;
        }
    }

    private static class MavenBuilder {

        int rank;
        boolean skipTests;
        boolean alsoMake;
        String pomFile = "";
        final Set<String> modules = new HashSet<>();
        final Set<String> extraOptions = new HashSet<>();
        final Set<String> customGoals = new HashSet<>();
        String testSelector = "";
        String itSelector = "";
    }
}
