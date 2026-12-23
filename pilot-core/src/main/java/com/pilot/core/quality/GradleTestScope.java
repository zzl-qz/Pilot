package com.pilot.core.quality;

import lombok.Getter;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Gradle 验证命令范围解析与覆盖判定工具，配合 {@link VerificationScope} 使用
 */
final class GradleTestScope {

    private static final Set<String> GRADLE_NOISE = Set.of(
            "-q", "--quiet", "-i", "--info", "-d", "--debug",
            "--stacktrace", "--full-stacktrace", "--rerun-tasks", "--no-daemon", "--daemon"); // 不影响测试范围的 Gradle 参数
    private static final Set<String> GRADLE_VALUE_FLAGS = Set.of(
            "-x", "--exclude-task", "-p", "--project-dir", "-b", "--build-file", "-c", "--settings-file",
            "-I", "--init-script", "-P", "--project-prop", "-D", "--system-prop", "--console"); // 带值 Gradle 选项

    private GradleTestScope() {
    }

    static boolean supersedes(List<String> passingArgs, List<String> failingArgs) {
        GradleScope passing = parseGradleScope(passingArgs);
        GradleScope failing = parseGradleScope(failingArgs);
        if (passing == null || failing == null || !passing.getExtraOptions().equals(failing.getExtraOptions())
                || !passing.getCustomTasks().containsAll(failing.getCustomTasks())
                || !VerificationScope.selectorCovers(passing.getTestFilter(), failing.getTestFilter(), '.')) {
            return false;
        }
        if (passing.getRootRank() > 0) {
            int maxFail = Math.max(failing.getRootRank(),
                    failing.getModuleRanks().values().stream().mapToInt(Integer::intValue).max().orElse(0));
            return passing.getRootRank() >= maxFail;
        }
        if (failing.getRootRank() > 0 || failing.getModuleRanks().isEmpty()) {
            return false;
        }
        return failing.getModuleRanks().entrySet().stream()
                .allMatch(e -> passing.getModuleRanks().getOrDefault(e.getKey(), 0) >= e.getValue());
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
        return new GradleScope(b.rootRank, Map.copyOf(b.moduleRanks), b.testFilter,
                Set.copyOf(b.extraOptions), Set.copyOf(b.customTasks));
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

    @Getter
    private static class GradleScope {

        private final int rootRank; // 根项目任务等级
        private final Map<String, Integer> moduleRanks; // 子模块任务等级映射
        private final String testFilter; // --tests 过滤条件
        private final Set<String> extraOptions; // 其余影响语义的参数集合
        private final Set<String> customTasks; // 自定义任务集合

        GradleScope(int rootRank, Map<String, Integer> moduleRanks, String testFilter, Set<String> extraOptions,
                Set<String> customTasks) {
            this.rootRank = rootRank;
            this.moduleRanks = moduleRanks;
            this.testFilter = testFilter;
            this.extraOptions = extraOptions;
            this.customTasks = customTasks;
        }
    }

    private static class GradleBuilder {

        int rootRank;
        final Map<String, Integer> moduleRanks = new LinkedHashMap<>();
        final Set<String> extraOptions = new HashSet<>();
        final Set<String> customTasks = new HashSet<>();
        String testFilter = "";
    }
}
