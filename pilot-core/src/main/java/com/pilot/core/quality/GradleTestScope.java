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

    /** 判断后来通过的 Gradle 命令是否完整覆盖了先前失败命令的范围与测试过滤条件 */
    static boolean supersedes(List<String> passingArgs, List<String> failingArgs) {
        // 先解析两侧范围，额外选项、自定义任务和 --tests 过滤条件都必须兼容
        GradleScope passing = parseGradleScope(passingArgs);
        GradleScope failing = parseGradleScope(failingArgs);
        if (passing == null || failing == null || !passing.getExtraOptions().equals(failing.getExtraOptions())
                || !passing.getCustomTasks().containsAll(failing.getCustomTasks())
                || !VerificationScope.selectorCovers(passing.getTestFilter(), failing.getTestFilter(), '.')) {
            return false;
        }

        // 通过命令跑的是根级任务（如 build/check/test），只需根级等级不低于失败命令里的最高等级
        if (passing.getRootRank() > 0) {
            int maxFail = Math.max(failing.getRootRank(),
                    failing.getModuleRanks().values().stream().mapToInt(Integer::intValue).max().orElse(0));
            return passing.getRootRank() >= maxFail;
        }

        // 否则按子模块逐个核对：失败过的每个模块都必须以不低于原等级的任务重跑通过
        if (failing.getRootRank() > 0 || failing.getModuleRanks().isEmpty()) {
            return false;
        }
        return failing.getModuleRanks().entrySet().stream()
                .allMatch(e -> passing.getModuleRanks().getOrDefault(e.getKey(), 0) >= e.getValue());
    }

    /** 把 Gradle 参数序列拆解成根任务等级、子模块等级、测试过滤器和语义选项 */
    private static GradleScope parseGradleScope(List<String> args) {
        // 逐个消费参数 token，碰到 --dry-run 或残缺选项直接返回 null 放弃覆盖认定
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

    /** 消费单个 Gradle 参数并返回新的游标位置；遇到非法或只做 dry-run 的参数返回 -1 */
    private static int consumeGradleToken(List<String> args, int i, GradleBuilder b) {
        String tok = args.get(i);

        // dry-run 不会真正跑测试，纯日志/守护进程噪音选项则直接忽略
        if ("--dry-run".equals(tok) || "-m".equals(tok)) {
            return -1;
        }
        if (GRADLE_NOISE.contains(tok) || tok.startsWith("--console=")) {
            return i;
        }

        // 单独处理 --tests 过滤条件和带值选项（如 -x / -P / -D），避免把选项值误当成任务名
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

        // 剩余非选项参数按 Gradle 任务登记
        recordGradleTask(tok.strip(), b);
        return i;
    }

    /** 提取单个 --tests 过滤条件；出现多个过滤器时保守放弃，避免组合语意算错 */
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

    /** 把单个 Gradle 任务按 build/check(3) > test(2) > compile(1) 分级记入根项目或对应子模块 */
    private static void recordGradleTask(String clean, GradleBuilder b) {
        // clean 只是清产物，不影响后续验证等级
        if ("clean".equalsIgnoreCase(clean)) {
            return;
        }

        // 切出冒号前的子模块路径与末尾任务名，按生命周期包含关系映射等级
        int colon = clean.lastIndexOf(':');
        String module = colon >= 0 ? clean.substring(0, colon) : "";
        String task = (colon >= 0 ? clean.substring(colon + 1) : clean).toLowerCase(Locale.ROOT);
        int rank = switch (task) {
            case "build", "check" -> 3;
            case "test" -> 2;
            case "compilejava", "compilekotlin", "compiletestjava", "compiletestkotlin", "assemble" -> 1;
            default -> 0;
        };

        // 未识别的自定义任务按原样要求精确覆盖，标准任务合并到最高等级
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
