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

/**
 * 确定性交付前完成验证清单（Completion Verification Checklist）：
 * 统一核验构建/语法清洁、测试回归（杜绝以单个窄测掩盖未决模块失败）与 UI 实测证据
 * （0 控制台报错、0 失败网络请求及截图路径），输出可复现的 Markdown 核验清单。
 */
public final class CompletionVerificationChecklist {
    private static final Set<String> UI_EXTENSIONS =
        Set.of(".html", ".htm", ".css", ".scss", ".sass", ".less", ".jsx", ".tsx", ".vue", ".svelte");
    private static final List<String> UI_PATH_SEGMENTS =
        List.of("/frontend/", "/templates/", "/static/", "/webapp/", "/public/", "/views/", "/components/", "/pages/");
    private static final Set<String> UI_SCRIPT_EXTENSIONS = Set.of(".js", ".mjs", ".ts");

    public enum ItemStatus {
        PASS, FAIL, WARN, NOT_APPLICABLE
    }

    public record CheckItem(String id, String label, ItemStatus status, String detail) {
        public CheckItem {
            id = Copies.trimmed(id);
            label = Copies.trimmed(label);
            status = status == null ? ItemStatus.FAIL : status;
            detail = Copies.trimmed(detail);
        }
    }

    public record Input(Set<String> changedFiles, List<String> verificationChecks, int syntaxErrors,
        TestFailureClassifier.Classification latestFailure, BrowserTool.BrowserRuntimeHealth browserHealth,
        String screenshotPath, boolean uiVerificationRequired) {
        public Input {
            changedFiles = changedFiles == null ? Set.of() : Set.copyOf(changedFiles);
            verificationChecks = Copies.list(verificationChecks);
            syntaxErrors = Math.max(0, syntaxErrors);
            screenshotPath = Copies.trimmed(screenshotPath);
        }

        public static Builder builder() {
            return new Builder();
        }

        public static final class Builder {
            private Set<String> changedFiles = Set.of();
            private List<String> verificationChecks = List.of();
            private int syntaxErrors;
            private TestFailureClassifier.Classification latestFailure;
            private BrowserTool.BrowserRuntimeHealth browserHealth;
            private String screenshotPath = "";
            private boolean uiVerificationRequired;

            public Builder changedFiles(Collection<String> files) {
                this.changedFiles = files == null ? Set.of() : new LinkedHashSet<>(files);
                return this;
            }

            public Builder verificationChecks(List<String> checks) {
                this.verificationChecks = checks == null ? List.of() : List.copyOf(checks);
                return this;
            }

            public Builder syntaxErrors(int count) {
                this.syntaxErrors = Math.max(0, count);
                return this;
            }

            public Builder latestFailure(TestFailureClassifier.Classification failure) {
                this.latestFailure = failure;
                return this;
            }

            public Builder browserHealth(BrowserTool.BrowserRuntimeHealth health) {
                this.browserHealth = health;
                return this;
            }

            public Builder screenshotPath(String path) {
                this.screenshotPath = path == null ? "" : path.strip();
                return this;
            }

            public Builder uiVerificationRequired(boolean required) {
                this.uiVerificationRequired = required;
                return this;
            }

            public Input build() {
                return new Input(changedFiles, verificationChecks, syntaxErrors, latestFailure, browserHealth,
                    screenshotPath, uiVerificationRequired);
            }
        }
    }

    public record Result(boolean passed, List<CheckItem> items, List<String> blockers) {
        public Result {
            items = Copies.list(items);
            blockers = Copies.list(blockers);
        }

        public String formatMarkdown() {
            StringBuilder out = new StringBuilder();
            out.append("### 交付前验证清单（").append(passed ? "PASS" : "FAIL").append("）\n");
            for (CheckItem item : items) {
                out.append("- ").append(markerFor(item.status())).append(' ').append(item.label()).append("：")
                    .append(item.detail()).append('\n');
            }
            if (!blockers.isEmpty()) {
                out.append("\n待解决阻塞项：\n");
                for (String blocker : blockers) {
                    out.append("- ").append(blocker).append('\n');
                }
            }
            return out.toString().strip();
        }

        private static String markerFor(ItemStatus status) {
            return switch (status) {
                case PASS -> "[x]";
                case FAIL -> "[ ]";
                case WARN -> "[!]";
                case NOT_APPLICABLE -> "[-]";
            };
        }
    }

    private record ParsedCheck(String raw, String command, VerificationCheck.Kind kind, boolean failed,
        boolean narrowed, String scopeKey) {
    }

    private CompletionVerificationChecklist() {
    }

    public static Result evaluate(Input input) {
        Input safe = input == null ? Input.builder().build() : input;
        boolean touchesCode = VerificationCheck.touchesVerifiableCode(safe.changedFiles());
        boolean touchesUi = touchesUiFiles(safe.changedFiles());
        List<ParsedCheck> parsed = parseChecks(safe.verificationChecks());

        List<CheckItem> items = List.of(evaluateBuildAndSyntax(safe, touchesCode, parsed),
            evaluateTestsAndRegressions(safe, touchesCode, parsed), evaluateUiVerification(safe, touchesUi));
        List<String> blockers = new ArrayList<>();
        for (CheckItem item : items) {
            if (item.status() == ItemStatus.FAIL) {
                blockers.add(item.label() + "：" + item.detail());
            }
        }
        return new Result(blockers.isEmpty(), items, blockers);
    }

    /** 判断改动文件是否触及前端模板、样式、页面组件或静态前端脚本。 */
    public static boolean touchesUiFiles(Collection<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return false;
        }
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

    private static CheckItem evaluateBuildAndSyntax(Input input, boolean touchesCode, List<ParsedCheck> parsed) {
        if (input.syntaxErrors() > 0) {
            return new CheckItem("build_syntax", "构建与语法", ItemStatus.FAIL,
                "存在 " + input.syntaxErrors() + " 处未修复语法/编译错误");
        }
        List<String> unaddressedBuildFailures = findUnaddressedFailures(parsed, true);
        if (!unaddressedBuildFailures.isEmpty()) {
            return new CheckItem("build_syntax", "构建与语法", ItemStatus.FAIL,
                "存在未修复的构建失败：" + String.join("；", unaddressedBuildFailures));
        }
        boolean hasPassingBuildOrTest = parsed.stream().anyMatch(c -> !c.failed() && isBuildOrTestKind(c.kind()));
        if (!touchesCode && !hasPassingBuildOrTest) {
            return new CheckItem("build_syntax", "构建与语法", ItemStatus.NOT_APPLICABLE, "未修改可验证源码");
        }
        if (hasPassingBuildOrTest) {
            return new CheckItem("build_syntax", "构建与语法", ItemStatus.PASS, "构建与语法清洁（0 语法错误）");
        }
        return new CheckItem("build_syntax", "构建与语法", ItemStatus.FAIL, "已修改源码，但缺少通过的构建或测试记录");
    }

    private static CheckItem evaluateTestsAndRegressions(Input input, boolean touchesCode, List<ParsedCheck> parsed) {
        List<String> unaddressedFailures = findUnaddressedFailures(parsed, false);
        boolean hasNarrowPass = parsed.stream().anyMatch(c -> !c.failed() && c.narrowed());
        boolean hasPassingTest = parsed.stream().anyMatch(c -> !c.failed() && c.kind() == VerificationCheck.Kind.TEST);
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
        if (!touchesCode && !hasPassingTest) {
            return new CheckItem("tests_regression", "测试回归", ItemStatus.NOT_APPLICABLE, "未修改可验证源码");
        }
        if (hasPassingTest) {
            return new CheckItem("tests_regression", "测试回归", ItemStatus.PASS, "测试通过，0 未决失败");
        }
        return new CheckItem("tests_regression", "测试回归", ItemStatus.FAIL, "已修改源码，但缺少有效通过的测试记录");
    }

    private static CheckItem evaluateUiVerification(Input input, boolean touchesUi) {
        boolean required = input.uiVerificationRequired() || touchesUi;
        BrowserTool.BrowserRuntimeHealth health = input.browserHealth();
        String shot = input.screenshotPath();
        if (!required && health == null && shot.isEmpty()) {
            return new CheckItem("ui_runtime", "UI 实测验证", ItemStatus.NOT_APPLICABLE, "未涉及 UI 改动");
        }
        if (health == null) {
            return new CheckItem("ui_runtime", "UI 实测验证", ItemStatus.FAIL, "已触及 UI 文件，但尚未完成真实浏览器验证与截图留证");
        }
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
        if (!issues.isEmpty()) {
            return new CheckItem("ui_runtime", "UI 实测验证", ItemStatus.FAIL, String.join("，", issues));
        }
        String shotSuffix = shot.isEmpty() ? "" : "，截图证据: " + shot;
        return new CheckItem("ui_runtime", "UI 实测验证", ItemStatus.PASS, "0 控制台报错，0 页面异常，0 失败网络请求" + shotSuffix);
    }

    /** 找出未被同范围或更广范围通过记录覆盖的失败命令；窄范围过滤测试通过不能覆盖先前的整模块测试失败。 */
    private static List<String> findUnaddressedFailures(List<ParsedCheck> parsed, boolean buildOnly) {
        Map<String, ParsedCheck> activeFailures = new LinkedHashMap<>();
        for (ParsedCheck check : parsed) {
            boolean matchesType = buildOnly ? check.kind() == VerificationCheck.Kind.BUILD
                : check.kind() == VerificationCheck.Kind.TEST || check.kind() == VerificationCheck.Kind.OTHER;
            if (!matchesType) {
                continue;
            }
            if (check.failed()) {
                activeFailures.put(check.command(), check);
            } else {
                clearCoveredFailures(activeFailures, check);
            }
        }
        return activeFailures.values().stream().map(ParsedCheck::raw).toList();
    }

    private static void clearCoveredFailures(Map<String, ParsedCheck> activeFailures, ParsedCheck passing) {
        activeFailures.entrySet().removeIf(entry -> {
            ParsedCheck failing = entry.getValue();
            if (failing.command().equals(passing.command())) {
                return true;
            }
            if (!passing.narrowed() && !failing.scopeKey().isEmpty() && failing.scopeKey().equals(passing.scopeKey())) {
                return true;
            }
            return !passing.narrowed() && passing.scopeKey().equals("repo");
        });
    }

    private static List<ParsedCheck> parseChecks(List<String> checks) {
        List<ParsedCheck> out = new ArrayList<>();
        for (String raw : checks) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String trimmed = raw.strip();
            int arrow = trimmed.indexOf('→');
            String cmd = (arrow >= 0 ? trimmed.substring(0, arrow) : trimmed).strip();
            VerificationCheck.Kind kind = VerificationCheck.classifyCommand(cmd);
            boolean noTests = trimmed.contains(" → NO_TESTS");
            boolean failed = noTests || VerificationCheck.isFailing(trimmed);
            boolean narrowed = isNarrowedTestCommand(cmd);
            out.add(new ParsedCheck(trimmed, cmd, kind, failed, narrowed, extractScopeKey(cmd)));
        }
        return out;
    }

    static boolean isNarrowedTestCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String lower = command.toLowerCase(Locale.ROOT);
        return lower.contains("-dtest=") || lower.contains("-dit.test=") || lower.contains("--test-name-pattern")
            || lower.contains(" -t ") || lower.contains(" -k ") || lower.contains("::");
    }

    private static String extractScopeKey(String command) {
        String lower = command == null ? "" : command.toLowerCase(Locale.ROOT);
        String module = extractMavenModule(lower);
        if (!module.isEmpty()) {
            return "maven:" + module;
        }
        if (lower.contains("mvn") || lower.contains("mvnw")) {
            return "repo";
        }
        if (lower.contains("npm ") || lower.contains("pnpm ") || lower.contains("yarn ") || lower.contains("vitest")
            || lower.contains("jest") || lower.contains("node --test")) {
            return "node";
        }
        if (lower.contains("pytest")) {
            return "pytest";
        }
        return lower.contains("go test") ? "go" : "";
    }

    private static String extractMavenModule(String lowerCommand) {
        int idx = lowerCommand.indexOf(" -pl ");
        if (idx < 0) {
            return "";
        }
        int start = idx + 5;
        while (start < lowerCommand.length() && Character.isWhitespace(lowerCommand.charAt(start))) {
            start++;
        }
        int end = start;
        while (end < lowerCommand.length() && !Character.isWhitespace(lowerCommand.charAt(end))) {
            end++;
        }
        return end > start ? lowerCommand.substring(start, end) : "";
    }

    private static boolean isBuildOrTestKind(VerificationCheck.Kind kind) {
        return kind == VerificationCheck.Kind.BUILD || kind == VerificationCheck.Kind.TEST;
    }

    private static boolean endsWithAny(String text, Set<String> suffixes) {
        for (String suffix : suffixes) {
            if (text.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String text, List<String> needles) {
        for (String needle : needles) {
            if (text.contains(needle)) {
                return true;
            }
        }
        return false;
    }
}
