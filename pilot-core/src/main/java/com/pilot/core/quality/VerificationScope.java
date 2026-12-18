package com.pilot.core.quality;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 严格判定一次已通过的验证命令是否覆盖（等同或更宽范围）先前失败的验证命令。
 *
 * <p>工作目录（leading {@code cd}）、环境变量前缀与关键选项不一致时一律保守返回 {@code false}；
 * 仅在同工具链下生命周期更宽或等同、模块/路径为超集且测试过滤器更宽或等同时才判为覆盖。
 */
final class VerificationScope {
    private static final Set<String> MAVEN_BROADENING = Set.of("-am", "--also-make", "-amd", "--also-make-dependents");
    private static final Set<String> MAVEN_VALUE_FLAGS =
        Set.of("-f", "--file", "-P", "--activate-profiles", "-s", "--settings", "-gs", "--global-settings", "-T",
            "--threads", "-rf", "--resume-from", "-l", "--log-file", "-t", "--toolchains", "-D");
    private static final Set<String> GRADLE_NOISE = Set.of("-q", "--quiet", "-i", "--info", "-d", "--debug",
        "--stacktrace", "--full-stacktrace", "--rerun-tasks", "--no-daemon", "--daemon");
    private static final Set<String> GRADLE_VALUE_FLAGS =
        Set.of("-x", "--exclude-task", "-p", "--project-dir", "-b", "--build-file", "-c", "--settings-file", "-I",
            "--init-script", "-P", "--project-prop", "-D", "--system-prop", "--console");

    private VerificationScope() {
    }

    record ParsedCommand(String workDir, Map<String, String> env, String executable, List<String> args) {
    }

    record ParsedMaven(String workDir, int effectiveRank, int rawRank, boolean alsoMake, Set<String> modules,
        String pomFile) {
    }

    static ParsedMaven parseMavenCommand(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        ParsedCommand parsed = parseCommand(command);
        if (parsed == null || !isMaven(parsed.executable)) {
            return null;
        }
        MavenScope scope = parseMavenScope(parsed.args);
        if (scope == null) {
            return null;
        }
        return new ParsedMaven(parsed.workDir, scope.rank, scope.rawRank, scope.alsoMake, scope.modules, scope.pomFile);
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
        if (passing == null || failing == null || !passing.workDir.equals(failing.workDir)
            || !passing.env.equals(failing.env)) {
            return false;
        }
        if (isMaven(passing.executable) && isMaven(failing.executable)) {
            return mavenSupersedes(passing.args, failing.args);
        }
        if (isGradle(passing.executable) && isGradle(failing.executable)) {
            return gradleSupersedes(passing.args, failing.args);
        }
        return NativeTestScope.supersedes(passing, failing);
    }

    private static ParsedCommand parseCommand(String command) {
        String trimmed = command.strip();
        if (trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
            return null;
        }
        Optional<List<String>> segments = VerificationCheck.splitAndChain(trimmed);
        if (segments.isEmpty()) {
            return null;
        }
        List<String> parts = segments.get();
        String workDir = "";
        int cmdIndex = 0;
        if (parts.size() == 2) {
            List<String> cdTokens = VerificationCheck.tokenizeQuoted(parts.getFirst());
            if (cdTokens.size() != 2 || !"cd".equals(cdTokens.getFirst())) {
                return null;
            }
            workDir = normalizeRelPath(cdTokens.get(1));
            cmdIndex = 1;
        } else if (parts.size() != 1) {
            return null;
        }
        return parseSegment(workDir, VerificationCheck.tokenizeQuoted(parts.get(cmdIndex)));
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
        String executable = VerificationCheck.bare(tokens.get(idx).toLowerCase(Locale.ROOT));
        List<String> args = tokens.subList(idx + 1, tokens.size());
        if (!VerificationCheck.isShellWrapper(executable)) {
            return new ParsedCommand(workDir, Map.copyOf(env), executable, List.copyOf(args));
        }
        if (args.isEmpty() || args.getFirst().startsWith("-")) {
            return null;
        }
        String wrapped = VerificationCheck.bare(args.getFirst().toLowerCase(Locale.ROOT));
        if (!VerificationCheck.isBuildWrapperScript(wrapped)) {
            return null;
        }
        return new ParsedCommand(workDir, Map.copyOf(env), wrapped, List.copyOf(args.subList(1, args.size())));
    }

    private static int consumeEnv(List<String> tokens, Map<String, String> env) {
        int idx = 0;
        String firstLower = VerificationCheck.bare(tokens.getFirst().toLowerCase(Locale.ROOT));
        if (VerificationCheck.isEnvWrapper(firstLower)) {
            if (tokens.size() < 2 || tokens.get(1).startsWith("-")) {
                return -1;
            }
            idx = 1;
        }
        while (idx < tokens.size() && VerificationCheck.isEnvAssignment(tokens.get(idx))) {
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

    /* ---------- Maven ---------- */

    private record MavenScope(int rank, int rawRank, boolean alsoMake, String pomFile, Set<String> modules,
        String testSelector, String itSelector, Set<String> extraOptions, Set<String> customGoals) {
    }

    private static final class MavenBuilder {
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

    private static boolean mavenSupersedes(List<String> passingArgs, List<String> failingArgs) {
        MavenScope passing = parseMavenScope(passingArgs);
        MavenScope failing = parseMavenScope(failingArgs);
        if (passing == null || failing == null || passing.rank < failing.rank) {
            return false;
        }
        boolean modulesCovered =
            passing.modules.isEmpty() || (!failing.modules.isEmpty() && passing.modules.containsAll(failing.modules));
        return modulesCovered && passing.extraOptions.equals(failing.extraOptions)
            && passing.customGoals.containsAll(failing.customGoals)
            && selectorCovers(passing.testSelector, failing.testSelector, '#')
            && selectorCovers(passing.itSelector, failing.itSelector, '#');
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
        return new MavenScope(effectiveRank, b.rank, b.alsoMake, b.pomFile, Set.copyOf(b.modules), b.testSelector,
            b.itSelector, Set.copyOf(b.extraOptions), Set.copyOf(b.customGoals));
    }

    private static int consumeMavenToken(List<String> args, int i, MavenBuilder b) {
        String tok = args.get(i);
        String lower = tok.toLowerCase(Locale.ROOT);
        if (VerificationCheck.isMavenSkipTestFlag(lower)) {
            b.skipTests = true;
            return i;
        }
        if (MAVEN_BROADENING.contains(tok) || VerificationCheck.isMavenOutputOption(tok)) {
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

    /* ---------- Gradle ---------- */

    private record GradleScope(int rootRank, Map<String, Integer> moduleRanks, String testFilter,
        Set<String> extraOptions, Set<String> customTasks) {
    }

    private static final class GradleBuilder {
        int rootRank;
        final Map<String, Integer> moduleRanks = new LinkedHashMap<>();
        final Set<String> extraOptions = new HashSet<>();
        final Set<String> customTasks = new HashSet<>();
        String testFilter = "";
    }

    private static boolean gradleSupersedes(List<String> passingArgs, List<String> failingArgs) {
        GradleScope passing = parseGradleScope(passingArgs);
        GradleScope failing = parseGradleScope(failingArgs);
        if (passing == null || failing == null || !passing.extraOptions.equals(failing.extraOptions)
            || !passing.customTasks.containsAll(failing.customTasks)
            || !selectorCovers(passing.testFilter, failing.testFilter, '.')) {
            return false;
        }
        if (passing.rootRank > 0) {
            int maxFail = Math.max(failing.rootRank,
                failing.moduleRanks.values().stream().mapToInt(Integer::intValue).max().orElse(0));
            return passing.rootRank >= maxFail;
        }
        if (failing.rootRank > 0 || failing.moduleRanks.isEmpty()) {
            return false;
        }
        return failing.moduleRanks.entrySet().stream()
            .allMatch(e -> passing.moduleRanks.getOrDefault(e.getKey(), 0) >= e.getValue());
    }

    private static GradleScope parseGradleScope(List<String> args) {
        GradleBuilder b = new GradleBuilder();
        for (int i = 0; i < args.size(); i++) {
            int next = consumeGradleToken(args, i, b);
            if (next < 0) {
                return null;
            }
            i = next;
        }
        if (b.rootRank == 0 && b.moduleRanks.isEmpty() && b.customTasks.isEmpty()) {
            return null;
        }
        return new GradleScope(b.rootRank, Map.copyOf(b.moduleRanks), b.testFilter, Set.copyOf(b.extraOptions),
            Set.copyOf(b.customTasks));
    }

    private static int consumeGradleToken(List<String> args, int i, GradleBuilder b) {
        String tok = args.get(i);
        if ("--dry-run".equals(tok) || "-m".equals(tok)) {
            return -1;
        }
        if (GRADLE_NOISE.contains(tok) || tok.startsWith("--console=")) {
            return i;
        }
        if ("--tests".equals(tok) || tok.startsWith("--tests=")) {
            return consumeGradleTestsFilter(args, i, tok, b);
        }
        if (GRADLE_VALUE_FLAGS.contains(tok)) {
            if (i + 1 >= args.size()) {
                return -1;
            }
            b.extraOptions.add(tok + "=" + args.get(i + 1));
            return i + 1;
        }
        if (tok.startsWith("-")) {
            b.extraOptions.add(tok);
            return i;
        }
        recordGradleTask(tok.strip(), b);
        return i;
    }

    private static int consumeGradleTestsFilter(List<String> args, int i, String tok, GradleBuilder b) {
        if (!b.testFilter.isEmpty()) {
            return -1;
        }
        if ("--tests".equals(tok)) {
            if (i + 1 >= args.size()) {
                return -1;
            }
            b.testFilter = args.get(i + 1).strip();
            return i + 1;
        }
        b.testFilter = tok.substring("--tests=".length()).strip();
        return i;
    }

    private static void recordGradleTask(String clean, GradleBuilder b) {
        if ("clean".equalsIgnoreCase(clean)) {
            return;
        }
        int colon = clean.lastIndexOf(':');
        String module = colon >= 0 ? clean.substring(0, colon) : "";
        String task = (colon >= 0 ? clean.substring(colon + 1) : clean).toLowerCase(Locale.ROOT);
        int rank = switch (task) {
            case "build", "check" -> 3;
            case "test" -> 2;
            case "compilejava", "compilekotlin", "compiletestjava", "compiletestkotlin", "assemble" -> 1;
            default -> 0;
        };
        if (rank == 0) {
            b.customTasks.add(clean);
        } else if (module.isEmpty()) {
            b.rootRank = Math.max(b.rootRank, rank);
        } else {
            b.moduleRanks.merge(module, rank, Math::max);
        }
    }

    /* ---------- Shared Helpers ---------- */

    static boolean selectorCovers(String passingSel, String failingSel, char memberSeparator) {
        if (passingSel.isEmpty() || passingSel.equals(failingSel)) {
            return true;
        }
        return !passingSel.contains(",") && !failingSel.contains(",")
            && failingSel.startsWith(passingSel + memberSeparator);
    }

    private static void addNormalizedCsv(Set<String> target, String csv) {
        for (String item : csv.split(",")) {
            String normalized = normalizeRelPath(item);
            if (!normalized.isEmpty()) {
                target.add(normalized);
            }
        }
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
}
