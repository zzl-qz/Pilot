package com.pilot.core.quality;

import com.pilot.core.lint.SourceFiles;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.util.FileNames;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 边界加固与性能结论的硬证据门禁：
 * 规范问题交给仓库自带 lint，这里只核对“要求完善边界却未更新测试”和“口头宣称性能提升却无数据支撑”
 */
public class RefactorEvidenceGate {

    private static final Set<String> CODE_EXTS = Set.of(
            "java", "kt", "kts", "js", "jsx", "ts", "tsx", "mjs", "cjs",
            "py", "go", "rs", "cs", "cpp", "cc", "c", "h", "swift"); // 可执行代码文件后缀
    private static final List<String> READ_ONLY_HINTS = List.of(
            "本轮只读", "本次只读", "本任务只读", "仅做只读", "只分析不修改", "只输出方案",
            "不改代码", "不修改业务代码", "不要修改任何仓库文件", "不得修改任何仓库文件",
            "不要修改任何文件", "不得修改任何文件", "do not modify any files",
            "do not change any files", "do not edit any files", "this task is read-only", "read-only"); // 只读任务提示词
    private static final List<String> STRONG_CONSULT_PHRASES = List.of(
            "重构方案", "重构建议", "重构思路", "优化建议", "优化方案", "优化空间",
            "怎么优化", "如何优化", "怎么重构", "如何重构", "只给建议", "先不改", "先别改", "有哪些问题", "评估一下"); // 强咨询短语
    private static final List<String> CONSULT_HINTS = List.of(
            "建议", "评估", "分析", "意见", "思路", "方案", "对比", "解释", "为什么", "是否", "怎么看",
            "判断一下", "调研", "有哪些", "看看怎么",
            "suggest", "advice", "opinion", "evaluate", "compare", "explain", "analyze", "analyse"); // 常规咨询关键词
    private static final List<String> DIRECT_EDIT_PHRASES = List.of(
            "并重构", "并修复", "并修改", "并清理", "并优化", "并完善", "并补充",
            "直接重构", "直接修改", "直接修复", "请重构", "请修复", "请清理", "动手"); // 明确动工修改短语
    private static final List<String> CLEANUP_HINTS = List.of(
            "老项目", "旧项目", "历史代码", "存量", "重构", "精简", "去重", "重复代码", "消除重复",
            "魔法值", "魔法数", "消除魔法值", "清理魔法值", "硬编码", "内聚", "坏味道",
            "refactor", "legacy", "deduplicate", "duplicate code", "magic number", "magic value", "clean up"); // 代码清理意图词
    private static final List<String> PERF_HINTS = List.of(
            "性能优化", "提升性能", "优化性能", "性能问题", "性能瓶颈", "慢查询", "耗时", "吞吐",
            "n+1", "内存泄漏", "benchmark", "optimize performance", "performance optimization",
            "bottleneck", "latency", "throughput"); // 性能优化意图词
    private static final List<String> BOUNDARY_HINTS = List.of(
            "边界情况", "边界条件", "极端情况", "异常路径", "鲁棒性", "健壮性", "容错",
            "edge case", "edge cases", "boundary condition", "boundary case", "robustness", "corner case"); // 边界加固意图词
    private static final List<String> PERF_CLAIM_HINTS = List.of(
            "性能提升", "性能大幅", "耗时降低", "耗时减少", "响应更快", "速度更快", "运行更快",
            "吞吐提升", "提速", "performance improved", "faster execution", "latency reduced"); // 候选答复性能收益宣称词
    private static final Pattern CONCRETE_PERF_PROOF = Pattern.compile(
            "(?i)(?:\\b\\d+(?:\\.\\d+)?\\s*(?:ms|ns|us|s|%|倍|x|ops|qps|tps|kb|mb)\\b|->|→|O\\([1nN]|n\\+1|批量|预编译|复用"
                    + "|StringBuilder|有界|缓存|未跑.*(?:基准|压测)|未做.*(?:基准|压测)|静态消除|not benchmarked)"); // 可核验性能证据模式

    public record Intent(boolean cleanup, boolean performance, boolean boundary) {

        public static final Intent NONE = new Intent(false, false, false);

        public boolean active() {
            return cleanup || performance || boundary;
        }
    }

    private final Intent intent; // 当前任务目标识别出的重构/性能/边界意图

    public RefactorEvidenceGate(String goal) {
        this.intent = classify(goal);
    }

    public Intent intent() {
        return intent;
    }

    /** 从用户目标文本中识别是否包含代码清理、性能优化或边界加固的动工意图（纯只读/咨询一律放行） */
    public static Intent classify(String goal) {
        if (goal == null || goal.isBlank()) {
            return Intent.NONE;
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        if (isConsultationOrReadOnly(lower)) {
            return Intent.NONE;
        }
        boolean cleanup = containsAny(lower, CLEANUP_HINTS);
        boolean perf = containsAny(lower, PERF_HINTS);
        boolean boundary = containsAny(lower, BOUNDARY_HINTS);
        return cleanup || perf || boundary ? new Intent(cleanup, perf, boundary) : Intent.NONE;
    }

    /** 核查本轮交付是否缺硬证据：要求补边界却没动测试，或宣称性能提升却拿不出测试/量化数据 */
    public String evaluate(Path workspaceRoot, Set<String> changedFiles, Map<String, TextChange> qualityChanges,
            boolean hasPassingVerification, String candidateAnswer) {
        // 先判断需不需要介入：既没命中重构/性能/边界意图，答复里也没吹性能提升就直接放行
        boolean perfClaimed = claimsPerformanceGain(candidateAnswer);
        if (!intent.active() && !perfClaimed) {
            return null;
        }
        Set<String> files = changedFiles == null ? Set.of() : changedFiles;
        boolean prodChanged = files.stream().anyMatch(SourceFiles::isProductionSource);
        boolean testChanged = files.stream().anyMatch(RefactorEvidenceGate::isTestCodePath);
        if (!prodChanged && !perfClaimed) {
            return null;
        }

        // 收集两类硬缺口：要求加固边界却未改任何测试文件；宣称性能收益却缺验证记录或量化依据
        List<String> gaps = new ArrayList<>();
        if (intent.boundary() && prodChanged && !testChanged) {
            gaps.add("目标要求完善边界情况，但本轮只改了业务代码，未新增或更新任何边界单元测试作为证据；请补充覆盖空值/极值/异常路径的测试并跑通");
        }
        collectPerformanceGap(intent.performance() || perfClaimed, hasPassingVerification, candidateAnswer, gaps);
        if (gaps.isEmpty()) {
            return null;
        }

        // 把缺口整理成编号清单后经提示词库渲染回灌给模型补证据
        StringBuilder gapLines = new StringBuilder();
        for (int i = 0; i < gaps.size(); i++) {
            if (i > 0) gapLines.append('\n');
            gapLines.append(i + 1).append(". ").append(gaps.get(i));
        }
        return PromptLibrary.standard()
                .render("completion/refactor-evidence", Map.of("gaps", gapLines.toString()))
                .strip();
    }

    /** 判断路径是否属于可执行语言的测试源码文件（排除纯测试资源和文档） */
    public static boolean isTestCodePath(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String norm = path.replace('\\', '/');
        if (!CODE_EXTS.contains(FileNames.extension(norm))) {
            return false;
        }
        return SourceFiles.isTestSource(path);
    }

    /** 检查候选答复里是否出现了“性能提升/耗时降低/提速”等收益宣称 */
    static boolean claimsPerformanceGain(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return containsAny(text.toLowerCase(Locale.ROOT), PERF_CLAIM_HINTS);
    }

    /** 核查性能任务或性能宣称是否既跑过验证又给出了具体量化/复杂度证据 */
    private static void collectPerformanceGap(boolean checkPerf, boolean hasPassingVerification,
            String candidateAnswer, List<String> gaps) {
        if (!checkPerf) return;
        if (!hasPassingVerification) {
            gaps.add("性能优化或性能提升结论缺少已通过的测试/命令执行记录；请实际运行验证或基准命令取得证据");
            return;
        }
        if (lacksConcretePerfProof(candidateAnswer)) {
            gaps.add("候选结论存在无数据支撑的性能提升表述；请补充前后真实耗时/调用次数/复杂度消减证据，未做压测的部分必须如实说明，严禁夸大或捏造收益");
        }
    }

    /** 判断候选答复是否缺少具体数字、复杂度推导或如实的“未做压测”声明 */
    private static boolean lacksConcretePerfProof(String candidateAnswer) {
        if (candidateAnswer == null || candidateAnswer.isBlank()) {
            return false;
        }
        return !CONCRETE_PERF_PROOF.matcher(candidateAnswer).find();
    }

    /** 识别只读任务或纯咨询提问（只要没带“直接重构/请修复”等明确动工词就按咨询放行） */
    private static boolean isConsultationOrReadOnly(String lower) {
        if (containsAny(lower, READ_ONLY_HINTS)) {
            return true;
        }
        boolean hasDirectEdit = containsAny(lower, DIRECT_EDIT_PHRASES);
        if (!hasDirectEdit && containsAny(lower, STRONG_CONSULT_PHRASES)) {
            return true;
        }
        return !hasDirectEdit && containsAny(lower, CONSULT_HINTS);
    }

    /** 判断小写文本是否包含任一关键词 */
    private static boolean containsAny(String lowerText, List<String> keywords) {
        for (String kw : keywords) {
            if (lowerText.contains(kw)) {
                return true;
            }
        }
        return false;
    }
}
