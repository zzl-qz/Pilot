package com.pilot.core.verify;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.browser.BrowserTool;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.kit.util.Copies;
import lombok.Getter;

/**
 * 确定性交付前完成验证清单：统一核验构建语法、测试回归（杜绝窄测掩盖未决模块失败）与 UI 实测证据，
 * 输出可复现的 Markdown 核验清单
 */
public final class CompletionVerificationChecklist {

    private static final Set<String> UI_EXTENSIONS = Set.of(
            ".html", ".htm", ".css", ".scss", ".sass", ".less", ".jsx", ".tsx", ".vue", ".svelte"); // 必然触及 UI 的文件扩展名
    private static final List<String> UI_PATH_SEGMENTS = List.of(
            "/frontend/", "/templates/", "/static/", "/webapp/", "/public/", "/views/", "/components/", "/pages/"); // 前端静态与页面目录段
    private static final Set<String> UI_SCRIPT_EXTENSIONS = Set.of(".js", ".mjs", ".ts"); // 前端目录下的脚本扩展名

    /** 单项门禁核验状态：通过、阻塞失败、提示告警、无需校验 */
    public enum ItemStatus {
        PASS, FAIL, WARN, NOT_APPLICABLE
    }

    /** 交付清单中的单条核验项结果 */
    public record CheckItem(String id, String label, ItemStatus status, String detail) {

        /** 构造时裁掉文本空白并默认把空状态视作 FAIL */
        public CheckItem {
            id = Copies.trimmed(id);
            label = Copies.trimmed(label);
            status = status == null ? ItemStatus.FAIL : status;
            detail = Copies.trimmed(detail);
        }
    }

    /** 交付前核验的聚合输入快照（改动文件、已跑检查、语法错误数、最近失败分类与浏览器实测证据） */
    public record Input(Set<String> changedFiles, List<String> verificationChecks, int syntaxErrors,
            TestFailureClassifier.Classification latestFailure, BrowserTool.BrowserRuntimeHealth browserHealth,
            String screenshotPath, boolean uiVerificationRequired) {

        /** 构造时对集合做不可变拷贝并把语法错误数钳制在非负值 */
        public Input {
            changedFiles = changedFiles == null ? Set.of() : Set.copyOf(changedFiles);
            verificationChecks = Copies.list(verificationChecks);
            syntaxErrors = Math.max(0, syntaxErrors);
            screenshotPath = Copies.trimmed(screenshotPath);
        }

        public static Builder builder() {
            return new Builder();
        }

        /** 逐步组装核验输入参数的链式构造器 */
        public static class Builder {

            private Set<String> changedFiles = Set.of(); // 本轮改动文件路径集合
            private List<String> verificationChecks = List.of(); // 已记录的验证命令摘要列表
            private int syntaxErrors; // 未修复的语法/编译错误数量
            private TestFailureClassifier.Classification latestFailure; // 最近一次失败的根因分类
            private BrowserTool.BrowserRuntimeHealth browserHealth; // 浏览器运行态健康快照
            private String screenshotPath = ""; // 页面实测截图留证路径
            private boolean uiVerificationRequired; // 是否强制要求完成 UI 实测验证

            /** 设置本轮改动的相对路径集合 */
            public Builder changedFiles(Collection<String> files) {
                this.changedFiles = files == null ? Set.of() : new LinkedHashSet<>(files);
                return this;
            }

            /** 设置已执行验证命令的摘要记录列表 */
            public Builder verificationChecks(List<String> checks) {
                this.verificationChecks = checks == null ? List.of() : List.copyOf(checks);
                return this;
            }

            /** 设置尚未修复的编译/语法错误数 */
            public Builder syntaxErrors(int count) {
                this.syntaxErrors = Math.max(0, count);
                return this;
            }

            /** 设置最近一次失败的根因分类，用于在阻塞提示里附带环境冲突说明 */
            public Builder latestFailure(TestFailureClassifier.Classification failure) {
                this.latestFailure = failure;
                return this;
            }

            /** 设置真实浏览器巡检返回的运行态健康快照 */
            public Builder browserHealth(BrowserTool.BrowserRuntimeHealth health) {
                this.browserHealth = health;
                return this;
            }

            /** 设置页面实测截图的留证路径 */
            public Builder screenshotPath(String path) {
                this.screenshotPath = path == null ? "" : path.strip();
                return this;
            }

            /** 显式标记是否强制要求完成 UI 实测 */
            public Builder uiVerificationRequired(boolean required) {
                this.uiVerificationRequired = required;
                return this;
            }

            /** 构建不可变核验输入对象 */
            public Input build() {
                return new Input(changedFiles, verificationChecks, syntaxErrors, latestFailure, browserHealth,
                        screenshotPath, uiVerificationRequired);
            }
        }
    }

    /** 交付前核验汇总结果：包含放行标记、三项明细和阻塞项列表 */
    public record Result(boolean passed, List<CheckItem> items, List<String> blockers) {

        /** 构造时固化核验项和阻塞列表 */
        public Result {
            items = Copies.list(items);
            blockers = Copies.list(blockers);
        }

        /** 渲染为可粘贴到交付回复或报告中的 Markdown 清单 */
        public String formatMarkdown() {
            // 先输出总结论与各项状态勾选列表
            StringBuilder out = new StringBuilder();
            out.append("### 交付前验证清单（").append(passed ? "PASS" : "FAIL").append("）\n");
            for (CheckItem item : items) {
                out.append("- ").append(markerFor(item.status())).append(' ').append(item.label()).append("：")
                        .append(item.detail()).append('\n');
            }

            // 存在阻塞项时单独追加待解决小节，方便直接对照收口
            if (!blockers.isEmpty()) {
                out.append("\n待解决阻塞项：\n");
                for (String blocker : blockers) {
                    out.append("- ").append(blocker).append('\n');
                }
            }
            return out.toString().strip();
        }

        /** 把核验状态映射为 Markdown 勾选框符号 */
        private static String markerFor(ItemStatus status) {
            return switch (status) {
                case PASS -> "[x]";
                case FAIL -> "[ ]";
                case WARN -> "[!]";
                case NOT_APPLICABLE -> "[-]";
            };
        }
    }

    /** 解析后的单条验证命令记录，缓存分类、失败标记与是否窄范围单测过滤 */
    @Getter
    private static class ParsedCheck {

        private final String raw; // 原始验证摘要行
        private final String command; // 提取出的命令主体
        private final VerificationCheck.Kind kind; // 验证命令分类
        private final boolean failed; // 本条记录是否失败或无测试
        private final boolean narrowed; // 是否为窄范围单测过滤命令

        /** 构造解析后的验证记录 */
        ParsedCheck(String raw, String command, VerificationCheck.Kind kind, boolean failed, boolean narrowed) {
            this.raw = raw;
            this.command = command;
            this.kind = kind;
            this.failed = failed;
            this.narrowed = narrowed;
        }
    }

    private CompletionVerificationChecklist() {
    }

    /** 统一执行三项交付前核验（构建语法、测试回归、UI 实测），任一 FAIL 即产生阻塞清单 */
    public static Result evaluate(Input input) {
        Input safe = input == null ? Input.builder().build() : input;
        boolean touchesCode = VerificationCheck.touchesVerifiableCode(safe.changedFiles());
        boolean touchesUi = touchesUiFiles(safe.changedFiles());
        List<ParsedCheck> parsed = parseChecks(safe.verificationChecks());

        // 1. 分别评估构建语法、测试回归与 UI 实测三项核心门禁
        List<CheckItem> items = List.of(
                evaluateBuildAndSyntax(safe, touchesCode, parsed),
                evaluateTestsAndRegressions(safe, touchesCode, parsed),
                evaluateUiVerification(safe, touchesUi));

        // 2. 汇总所有 FAIL 条目作为阻塞清单
        List<String> blockers = new ArrayList<>();
        for (CheckItem item : items) {
            if (item.status() == ItemStatus.FAIL) {
                blockers.add(item.label() + "：" + item.detail());
            }
        }
        return new Result(blockers.isEmpty(), items, blockers);
    }

    /**
     * 判断改动文件是否触及前端模板、样式、页面组件或静态前端脚本
     */
    public static boolean touchesUiFiles(Collection<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return false;
        }

        // 逐个检查改动路径：视图/样式后缀直接命中，前端目录下的 js/ts 脚本也算触及 UI
        for (String raw : changedFiles) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String norm = ("/" + raw.strip().replace('\\', '/')).toLowerCase(Locale.ROOT);
            if (endsWithAny(norm, UI_EXTENSIONS)) {
                return true;
            }
            if (containsAny(norm, UI_PATH_SEGMENTS) && endsWithAny(norm, UI_SCRIPT_EXTENSIONS)) {
                return true;
            }
        }
        return false;
    }

    /** 判断测试命令是否带了单类/单用例过滤参数（用于识别“只过窄测未跑全模块”的情况） */
    static boolean isNarrowedTestCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String lower = command.toLowerCase(Locale.ROOT);
        return lower.contains("-dtest=") || lower.contains("-dit.test=") || lower.contains("--test-name-pattern")
                || lower.contains(" --tests ") || lower.contains(" -t ") || lower.contains(" -k ")
                || lower.contains("::");
    }

    /** 评估构建与语法门禁：先拦未修语法错与未决构建失败，再核对改了代码是否至少有一次通过的构建或测试 */
    private static CheckItem evaluateBuildAndSyntax(Input input, boolean touchesCode, List<ParsedCheck> parsed) {
        // 1. 只要还有语法/编译错或未覆盖的构建失败，直接判 FAIL
        if (input.syntaxErrors() > 0) {
            return new CheckItem("build_syntax", "构建与语法", ItemStatus.FAIL,
                    "存在 " + input.syntaxErrors() + " 处未修复语法/编译错误");
        }
        List<String> unaddressedBuildFailures = findUnaddressedFailures(parsed, true);
        if (!unaddressedBuildFailures.isEmpty()) {
            return new CheckItem("build_syntax", "构建与语法", ItemStatus.FAIL,
                    "存在未修复的构建失败：" + String.join("；", unaddressedBuildFailures));
        }

        // 2. 没改可验证源码且没跑过构建/测试时标为不适用，否则必须有至少一条通过记录
        boolean hasPassingBuildOrTest = parsed.stream()
                .anyMatch(c -> !c.isFailed() && isBuildOrTestKind(c.getKind()));
        if (!touchesCode && !hasPassingBuildOrTest) {
            return new CheckItem("build_syntax", "构建与语法", ItemStatus.NOT_APPLICABLE, "未修改可验证源码");
        }
        if (hasPassingBuildOrTest) {
            return new CheckItem("build_syntax", "构建与语法", ItemStatus.PASS, "构建与语法清洁（0 语法错误）");
        }
        return new CheckItem("build_syntax", "构建与语法", ItemStatus.FAIL, "已修改源码，但缺少通过的构建或测试记录");
    }

    /** 评估测试回归门禁：未决失败必拦，并点明“只跑了窄测”或“环境冲突分类”辅助排查 */
    private static CheckItem evaluateTestsAndRegressions(Input input, boolean touchesCode, List<ParsedCheck> parsed) {
        List<String> unaddressedFailures = findUnaddressedFailures(parsed, false);
        boolean hasNarrowPass = parsed.stream().anyMatch(c -> !c.isFailed() && c.isNarrowed());
        boolean hasPassingTest = parsed.stream()
                .anyMatch(c -> !c.isFailed() && c.getKind() == VerificationCheck.Kind.TEST);

        // 1. 存在未覆盖的失败测试时直接阻塞，顺带提醒是否只过窄测或属于环境冲突
        if (!unaddressedFailures.isEmpty()) {
            StringBuilder detail = new StringBuilder("存在未决测试失败（");
            detail.append(String.join("；", unaddressedFailures)).append('）');
            if (hasNarrowPass) {
                detail.append("；后续仅通过了窄范围过滤测试，尚未重跑完整模块回归");
            }
            if (input.latestFailure() != null && input.latestFailure().isEnvironmentConflict()) {
                detail.append("；根因分类：").append(input.latestFailure().category().name()).append("（")
                        .append(input.latestFailure().reason()).append('）');
            }
            return new CheckItem("tests_regression", "测试回归", ItemStatus.FAIL, detail.toString());
        }

        // 2. 无未决失败时，改了可验证源码就必须有至少一条有效通过的测试记录
        if (!touchesCode && !hasPassingTest) {
            return new CheckItem("tests_regression", "测试回归", ItemStatus.NOT_APPLICABLE, "未修改可验证源码");
        }
        if (hasPassingTest) {
            return new CheckItem("tests_regression", "测试回归", ItemStatus.PASS, "测试通过，0 未决失败");
        }
        return new CheckItem("tests_regression", "测试回归", ItemStatus.FAIL, "已修改源码，但缺少有效通过的测试记录");
    }

    /** 评估 UI 实测门禁：触及 UI 时核对浏览器健康快照（0 控制台/页面/网络错、布局通过）与截图留证 */
    private static CheckItem evaluateUiVerification(Input input, boolean touchesUi) {
        // 1. 未触及 UI 且未提供任何浏览器证据时直接标为不适用；必需但缺浏览器快照则直接判 FAIL
        boolean required = input.uiVerificationRequired() || touchesUi;
        BrowserTool.BrowserRuntimeHealth health = input.browserHealth();
        String shot = input.screenshotPath();
        if (!required && health == null && shot.isEmpty()) {
            return new CheckItem("ui_runtime", "UI 实测验证", ItemStatus.NOT_APPLICABLE, "未涉及 UI 改动");
        }
        if (health == null) {
            return new CheckItem("ui_runtime", "UI 实测验证", ItemStatus.FAIL, "已触及 UI 文件，但尚未完成真实浏览器验证与截图留证");
        }

        // 2. 逐项汇总浏览器运行态异常（观测失败、状态异常、控制台/页面/网络报错、布局失败、缺截图）
        List<String> issues = new ArrayList<>();
        if (health.observationFailed()) {
            issues.add("页面观测失败");
        }
        if ("error".equals(health.status()) || "blocked".equals(health.status())) {
            issues.add("浏览器状态异常(" + health.status() + ")");
        }
        if (health.consoleErrors() > 0) {
            issues.add("consoleErrors=" + health.consoleErrors());
        }
        if (health.pageErrors() > 0) {
            issues.add("pageErrors=" + health.pageErrors());
        }
        if (health.failedRequests() > 0) {
            issues.add("failedRequests=" + health.failedRequests());
        }
        if (health.layoutFailed()) {
            issues.add("布局审计未通过");
        }
        if (required && shot.isEmpty()) {
            issues.add("缺少截图证据路径");
        }

        // 3. 零问题即放行，并附上截图路径便于追溯
        if (!issues.isEmpty()) {
            return new CheckItem("ui_runtime", "UI 实测验证", ItemStatus.FAIL, String.join("，", issues));
        }
        String shotSuffix = shot.isEmpty() ? "" : "，截图证据: " + shot;
        return new CheckItem("ui_runtime", "UI 实测验证", ItemStatus.PASS, "0 控制台报错，0 页面异常，0 失败网络请求" + shotSuffix);
    }

    /** 找出未被同范围或更广范围通过记录覆盖的失败命令；统一委托 VerificationCheck.supersedes 判定覆盖关系 */
    private static List<String> findUnaddressedFailures(List<ParsedCheck> parsed, boolean buildOnly) {
        // 按时间顺序重放验证记录：失败就记入未决表，后续通过记录按范围覆盖消除对应失败
        Map<String, ParsedCheck> activeFailures = new LinkedHashMap<>();
        for (ParsedCheck check : parsed) {
            boolean matchesType = buildOnly ? check.getKind() == VerificationCheck.Kind.BUILD
                    : check.getKind() == VerificationCheck.Kind.TEST;
            if (!matchesType) {
                continue;
            }
            if (check.isFailed()) {
                activeFailures.put(check.getCommand(), check);
            } else {
                clearCoveredFailures(activeFailures, check);
            }
        }
        return activeFailures.values().stream().map(ParsedCheck::getRaw).toList();
    }

    /** 用一条新的通过记录清掉未决表里同命令或被其覆盖范围（supersedes）包含的旧失败 */
    private static void clearCoveredFailures(Map<String, ParsedCheck> activeFailures, ParsedCheck passing) {
        String passingKey = VerificationCheck.commandKey(passing.getCommand());
        activeFailures.entrySet().removeIf(entry -> {
            ParsedCheck failing = entry.getValue();
            if (failing.getCommand().equals(passing.getCommand())) {
                return true;
            }
            return VerificationCheck.supersedes(passingKey, VerificationCheck.commandKey(failing.getCommand()));
        });
    }

    /** 把原始验证摘要字符串逐条解析成命令主体、类型、失败标记与窄测标记 */
    private static List<ParsedCheck> parseChecks(List<String> checks) {
        List<ParsedCheck> out = new ArrayList<>();
        for (String raw : checks) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            // 剥离 `→ 结果` 后对命令做分类；NO_TESTS 视同失败，防止空跑蒙混过关
            String trimmed = raw.strip();
            int arrow = trimmed.indexOf('→');
            String cmd = (arrow >= 0 ? trimmed.substring(0, arrow) : trimmed).strip();
            VerificationCheck.Kind kind = VerificationCheck.classifyCommand(cmd);
            boolean noTests = trimmed.contains(" → NO_TESTS");
            boolean failed = noTests || VerificationCheck.isFailing(trimmed);
            boolean narrowed = isNarrowedTestCommand(cmd);
            out.add(new ParsedCheck(trimmed, cmd, kind, failed, narrowed));
        }
        return out;
    }

    /** 判断验证记录类别是否属于构建或测试（用于满足“代码改动至少过一次构建/测试”） */
    private static boolean isBuildOrTestKind(VerificationCheck.Kind kind) {
        return kind == VerificationCheck.Kind.BUILD || kind == VerificationCheck.Kind.TEST;
    }

    /** 判断路径是否以候选后缀集合中的任意一个结尾 */
    private static boolean endsWithAny(String text, Set<String> suffixes) {
        for (String suffix : suffixes) {
            if (text.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    /** 判断路径是否包含候选目录段列表中的任意一段 */
    private static boolean containsAny(String text, List<String> needles) {
        for (String needle : needles) {
            if (text.contains(needle)) {
                return true;
            }
        }
        return false;
    }
}
