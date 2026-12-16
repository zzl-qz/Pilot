package com.pilot.core.verify;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

/**
 * 确定性可执行 E2E 验收契约定义：支持内联执行与落盘至 {@code .pilot/e2e/<name>.json} 沉淀回归套件，
 * 并支持跨步骤变量提取（{@code extractJsonPath} / {@code extractRegex}）、模板插值（{@code {{varName}}}）
 * 与有界多步浏览器交互旅程（{@code browserAssertion.actions}）。
 *
 * <p>内置严格硬上限以防止无限执行与超时失控：单套件最多 {@value #MAX_SCENARIOS} 条场景、
 * 单步默认 {@value #DEFAULT_STEP_TIMEOUT_MS}ms（硬上限 {@value #MAX_STEP_TIMEOUT_MS}ms）、
 * 整套件硬上限 {@value #MAX_SUITE_TIMEOUT_MS}ms、单条浏览器场景最多 {@value #MAX_BROWSER_ACTIONS} 步交互动作。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record E2eAcceptanceSpec(String name, String description, Long suiteTimeoutMs, List<Scenario> scenarios,
    Map<String, String> vars) {
    public static final int MAX_SCENARIOS = 50;
    public static final int MAX_BROWSER_ACTIONS = 20;
    public static final int MIN_BROWSER_WAIT_MS = 50;
    public static final int DEFAULT_BROWSER_WAIT_MS = 500;
    public static final int MAX_BROWSER_WAIT_MS = 15_000;
    public static final Set<String> ALLOWED_BROWSER_ACTIONS =
        Set.of("fill", "click", "press", "select", "wait", "navigate");
    public static final long MIN_STEP_TIMEOUT_MS = 100L;
    public static final long DEFAULT_STEP_TIMEOUT_MS = 15_000L;
    public static final long MAX_STEP_TIMEOUT_MS = 60_000L;
    public static final long MIN_SUITE_TIMEOUT_MS = 500L;
    public static final long DEFAULT_SUITE_TIMEOUT_MS = 180_000L;
    public static final long MAX_SUITE_TIMEOUT_MS = 180_000L;

    public E2eAcceptanceSpec {
        name = name == null || name.isBlank() ? "e2e-suite" : name.strip();
        description = description == null ? "" : description.strip();
        scenarios = scenarios == null ? List.of() : List.copyOf(scenarios);
        vars = E2eTemplateVars.copyStringMap(vars, "vars");
    }

    /** 向后兼容旧 4 参数构造器（默认空变量表）。 */
    public E2eAcceptanceSpec(String name, String description, Long suiteTimeoutMs, List<Scenario> scenarios) {
        this(name, description, suiteTimeoutMs, scenarios, Map.of());
    }

    public enum ScenarioType {
        HTTP("http"), COMMAND("command"), FILE_PERSISTENCE("file_persistence"), BROWSER_ASSERTION("browser_assertion");

        private final String wire;

        ScenarioType(String wire) {
            this.wire = wire;
        }

        @JsonValue
        public String wire() {
            return wire;
        }

        @JsonCreator
        public static ScenarioType fromWire(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("场景类型 type 不能为空");
            }
            String normalized = raw.strip().toLowerCase(Locale.ROOT).replace('-', '_');
            for (ScenarioType type : values()) {
                if (type.wire.equals(normalized) || type.name().equalsIgnoreCase(normalized)) {
                    return type;
                }
            }
            throw new IllegalArgumentException("不支持的 E2E 场景类型: " + raw);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HttpCheck(String url, String method, Map<String, String> headers, String body, Integer expectStatus,
        Integer expectStatusMin, Integer expectStatusMax, List<String> expectBodyContains,
        List<String> expectBodyNotContains, Map<String, Object> expectJsonPathEquals, List<String> expectJsonPathExists,
        Boolean followRedirects, @JsonAlias("extract_json_path") Map<String, String> extractJsonPath) {
        public HttpCheck {
            url = url == null ? "" : url.strip();
            method = method == null || method.isBlank() ? "GET" : method.strip().toUpperCase(Locale.ROOT);
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            expectBodyContains = expectBodyContains == null ? List.of() : List.copyOf(expectBodyContains);
            expectBodyNotContains = expectBodyNotContains == null ? List.of() : List.copyOf(expectBodyNotContains);
            expectJsonPathEquals = expectJsonPathEquals == null ? Map.of() : Map.copyOf(expectJsonPathEquals);
            expectJsonPathExists = expectJsonPathExists == null ? List.of() : List.copyOf(expectJsonPathExists);
            extractJsonPath = E2eTemplateVars.copyStringMap(extractJsonPath, "http.extractJsonPath");
        }

        public boolean shouldFollowRedirects() {
            if (followRedirects != null) {
                return followRedirects;
            }
            return expectStatus == null || expectStatus < 300 || expectStatus >= 400;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CommandCheck(List<String> argv, String workingDir, Integer expectExitCode,
        List<String> expectStdoutContains, List<String> expectStdoutNotContains,
        @JsonAlias("extract_regex") Map<String, String> extractRegex) {
        public CommandCheck {
            argv = argv == null ? List.of() : List.copyOf(argv);
            workingDir = workingDir == null ? "" : workingDir.strip();
            expectStdoutContains = expectStdoutContains == null ? List.of() : List.copyOf(expectStdoutContains);
            expectStdoutNotContains =
                expectStdoutNotContains == null ? List.of() : List.copyOf(expectStdoutNotContains);
            extractRegex = E2eTemplateVars.copyStringMap(extractRegex, "command.extractRegex");
        }

        /** 向后兼容旧 5 参数构造器。 */
        public CommandCheck(List<String> argv, String workingDir, Integer expectExitCode,
            List<String> expectStdoutContains, List<String> expectStdoutNotContains) {
            this(argv, workingDir, expectExitCode, expectStdoutContains, expectStdoutNotContains, Map.of());
        }

        public int expectedExitCode() {
            return expectExitCode == null ? 0 : expectExitCode;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FilePersistenceCheck(String path, Boolean expectExists, List<String> expectContains,
        List<String> expectNotContains, Map<String, Object> expectJsonPathEquals, List<String> expectJsonPathExists,
        @JsonAlias("extract_json_path") Map<String, String> extractJsonPath) {
        public FilePersistenceCheck {
            path = path == null ? "" : path.strip();
            expectContains = expectContains == null ? List.of() : List.copyOf(expectContains);
            expectNotContains = expectNotContains == null ? List.of() : List.copyOf(expectNotContains);
            expectJsonPathEquals = expectJsonPathEquals == null ? Map.of() : Map.copyOf(expectJsonPathEquals);
            expectJsonPathExists = expectJsonPathExists == null ? List.of() : List.copyOf(expectJsonPathExists);
            extractJsonPath = E2eTemplateVars.copyStringMap(extractJsonPath, "filePersistence.extractJsonPath");
        }

        /** 向后兼容旧 6 参数构造器。 */
        public FilePersistenceCheck(String path, Boolean expectExists, List<String> expectContains,
            List<String> expectNotContains, Map<String, Object> expectJsonPathEquals,
            List<String> expectJsonPathExists) {
            this(path, expectExists, expectContains, expectNotContains, expectJsonPathEquals, expectJsonPathExists,
                Map.of());
        }

        public boolean expectedExists() {
            return expectExists == null || expectExists;
        }
    }

    /**
     * 线性有界浏览器交互动作：仅允许白名单动作 {@code fill} / {@code click} / {@code press} / {@code select} /
     * {@code wait} / {@code navigate}，禁止条件跳转与循环指令；{@code wait.ms} 自动钳制在 {@value #MIN_BROWSER_WAIT_MS}..
     * {@value #MAX_BROWSER_WAIT_MS}ms。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BrowserAction(String action, String selector, @JsonAlias("target_text") String targetText,
        String role, Boolean exact, String text, String key, List<String> values, String url, String state,
        Integer ms) {
        public BrowserAction {
            action = action == null ? "" : action.strip().toLowerCase(Locale.ROOT);
            selector = selector == null ? null : selector.strip();
            targetText = targetText == null ? null : targetText.strip();
            role = role == null ? null : role.strip();
            key = key == null ? null : key.strip();
            values = values == null ? null : List.copyOf(values);
            url = url == null ? null : url.strip();
            state = state == null ? null : state.strip();
            if (ms != null) {
                ms = clampWaitMs(ms);
            }
        }

        public static int clampWaitMs(int rawMs) {
            return Math.min(MAX_BROWSER_WAIT_MS, Math.max(MIN_BROWSER_WAIT_MS, rawMs));
        }

        public int effectiveWaitMs() {
            return ms == null ? DEFAULT_BROWSER_WAIT_MS : clampWaitMs(ms);
        }

        public boolean hasLocator() {
            return (selector != null && !selector.isBlank()) || (targetText != null && !targetText.isBlank());
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BrowserAssertionCheck(String url, List<String> expectVisibleText, List<String> expectAbsentText,
        Boolean requireZeroConsoleErrors, Boolean requireZeroPageErrors, Boolean requireZeroFailedRequests,
        Boolean requireLayoutPassed, Boolean verifyReloadPersistence, List<BrowserAction> actions) {
        public BrowserAssertionCheck {
            url = url == null ? "" : url.strip();
            expectVisibleText = expectVisibleText == null ? List.of() : List.copyOf(expectVisibleText);
            expectAbsentText = expectAbsentText == null ? List.of() : List.copyOf(expectAbsentText);
            actions = actions == null ? List.of() : List.copyOf(actions);
        }

        /** 向后兼容旧 8 参数构造调用（保持 pilot-server 既有调用点零编译破坏）。 */
        public BrowserAssertionCheck(String url, List<String> expectVisibleText, List<String> expectAbsentText,
            Boolean... flags) {
            this(url, expectVisibleText, expectAbsentText, flagAt(flags, 0), flagAt(flags, 1), flagAt(flags, 2),
                flagAt(flags, 3), flagAt(flags, 4), List.of());
            Checks.isTrue(flags == null || flags.length <= 5,
                () -> new IllegalArgumentException("BrowserAssertionCheck 兼容构造器最多接受 5 个布尔开关参数"));
        }

        private static Boolean flagAt(Boolean[] flags, int index) {
            return flags != null && index < flags.length ? flags[index] : null;
        }

        public boolean checkZeroConsoleErrors() {
            return requireZeroConsoleErrors == null || requireZeroConsoleErrors;
        }

        public boolean checkZeroPageErrors() {
            return requireZeroPageErrors == null || requireZeroPageErrors;
        }

        public boolean checkZeroFailedRequests() {
            return requireZeroFailedRequests == null || requireZeroFailedRequests;
        }

        public boolean checkLayoutPassed() {
            return requireLayoutPassed == null || requireLayoutPassed;
        }

        public boolean checkReloadPersistence() {
            return Boolean.TRUE.equals(verifyReloadPersistence);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Scenario(String id, String name, ScenarioType type, Long timeoutMs, HttpCheck http,
        CommandCheck command, @JsonAlias("file_persistence") FilePersistenceCheck filePersistence,
        @JsonAlias("browser_assertion") BrowserAssertionCheck browserAssertion) {
        public Scenario {
            id = id == null ? "" : id.strip();
            name = name == null ? "" : name.strip();
        }

        public String effectiveId(int index) {
            return id.isBlank() ? "scenario-" + (index + 1) : id;
        }

        public String effectiveName(int index) {
            return name.isBlank() ? effectiveId(index) : name;
        }

        public long effectiveTimeoutMs() {
            if (timeoutMs == null || timeoutMs <= 0L) {
                return DEFAULT_STEP_TIMEOUT_MS;
            }
            return Math.min(MAX_STEP_TIMEOUT_MS, Math.max(MIN_STEP_TIMEOUT_MS, timeoutMs));
        }
    }

    public long effectiveSuiteTimeoutMs() {
        if (suiteTimeoutMs == null || suiteTimeoutMs <= 0L) {
            return DEFAULT_SUITE_TIMEOUT_MS;
        }
        return Math.min(MAX_SUITE_TIMEOUT_MS, Math.max(MIN_SUITE_TIMEOUT_MS, suiteTimeoutMs));
    }

    /** 校验契约合法性与防死循环规模上限。 */
    public void validate() {
        E2eTemplateVars.validateVarMap(vars, "vars");
        Checks.isTrue(!scenarios.isEmpty(), () -> new IllegalArgumentException("E2E 验收契约至少需要包含 1 条场景"));
        Checks.isTrue(scenarios.size() <= MAX_SCENARIOS,
            () -> new IllegalArgumentException("E2E 验收契约场景数超过硬上限（" + scenarios.size() + " > " + MAX_SCENARIOS + "）"));
        for (int i = 0; i < scenarios.size(); i++) {
            validateScenario(scenarios.get(i), "场景 #" + (i + 1));
        }
    }

    private static void validateScenario(Scenario scenario, String label) {
        Checks.isNotNull(scenario, () -> new IllegalArgumentException(label + " 不能为空"));
        Checks.isNotNull(scenario.type(), () -> new IllegalArgumentException(label + " 缺少有效 type"));
        switch (scenario.type()) {
            case HTTP -> {
                HttpCheck http = Checks.isNotNull(scenario.http(),
                    () -> new IllegalArgumentException(label + " 类型为 http 但缺少 http 配置"));
                E2eTemplateVars.validateExtractionMap(http.extractJsonPath(), label + ".http.extractJsonPath", false);
            }
            case COMMAND -> {
                CommandCheck command = Checks.isNotNull(scenario.command(),
                    () -> new IllegalArgumentException(label + " 类型为 command 但缺少 command 配置"));
                E2eTemplateVars.validateExtractionMap(command.extractRegex(), label + ".command.extractRegex", true);
            }
            case FILE_PERSISTENCE -> {
                FilePersistenceCheck file = Checks.isNotNull(scenario.filePersistence(),
                    () -> new IllegalArgumentException(label + " 类型为 file_persistence 但缺少 filePersistence 配置"));
                E2eTemplateVars.validateExtractionMap(file.extractJsonPath(),
                    label + ".filePersistence.extractJsonPath", false);
                Checks.isTrue(file.expectedExists() || file.extractJsonPath().isEmpty(),
                    () -> new IllegalArgumentException(label + " expectExists=false 时不能配置 extractJsonPath"));
            }
            case BROWSER_ASSERTION -> {
                BrowserAssertionCheck browser = Checks.isNotNull(scenario.browserAssertion(),
                    () -> new IllegalArgumentException(label + " 类型为 browser_assertion 但缺少 browserAssertion 配置"));
                validateBrowserActions(browser.actions(), label + ".browserAssertion.actions");
            }
            default -> throw new IllegalArgumentException(label + " 不支持的场景类型: " + scenario.type());
        }
    }

    /** 校验多步浏览器交互动作的白名单、必填字段与防死循环上限。 */
    static void validateBrowserActions(List<BrowserAction> actions, String label) {
        if (actions == null || actions.isEmpty()) {
            return;
        }
        Checks.isTrue(actions.size() <= MAX_BROWSER_ACTIONS, () -> new IllegalArgumentException(
            label + " 交互步数超过硬上限（" + actions.size() + " > " + MAX_BROWSER_ACTIONS + "）"));
        for (int i = 0; i < actions.size(); i++) {
            validateSingleBrowserAction(actions.get(i), label + "[" + i + "]");
        }
    }

    private static void validateSingleBrowserAction(BrowserAction action, String label) {
        Checks.isNotNull(action, () -> new IllegalArgumentException(label + " 不能为空"));
        String type = action.action();
        Checks.isTrue(ALLOWED_BROWSER_ACTIONS.contains(type), () -> new IllegalArgumentException(
            label + " 不支持的浏览器动作（仅允许 fill/click/press/select/wait/navigate，禁止循环或跳转）: " + type));
        switch (type) {
            case "fill" -> {
                Checks.isTrue(action.hasLocator(),
                    () -> new IllegalArgumentException(label + " fill 动作缺少 selector 或 targetText"));
                Checks.isNotNull(action.text(), () -> new IllegalArgumentException(label + " fill 动作缺少 text"));
            }
            case "click" -> Checks.isTrue(action.hasLocator(),
                () -> new IllegalArgumentException(label + " click 动作缺少 selector 或 targetText"));
            case "press" ->
                Checks.isNotBlank(action.key(), () -> new IllegalArgumentException(label + " press 动作缺少 key"));
            case "select" -> {
                Checks.isTrue(action.hasLocator(),
                    () -> new IllegalArgumentException(label + " select 动作缺少 selector 或 targetText"));
                Checks.isTrue(action.values() != null && !action.values().isEmpty(),
                    () -> new IllegalArgumentException(label + " select 动作缺少非空 values"));
            }
            case "navigate" ->
                Checks.isNotBlank(action.url(), () -> new IllegalArgumentException(label + " navigate 动作缺少 url"));
            case "wait" -> {
                // ms 已在构造器钳制于 [50, 15000]；允许按时间或按 selector/targetText/state 等待
            }
            default -> throw new IllegalArgumentException(label + " 不支持的浏览器动作: " + type);
        }
    }

    public static E2eAcceptanceSpec parse(String json) {
        String text = Checks.isNotBlank(json, () -> new IllegalArgumentException("E2E 验收契约 JSON 不能为空"));
        E2eAcceptanceSpec spec = Jsons.mapper().readValue(text, E2eAcceptanceSpec.class);
        Checks.isNotNull(spec, () -> new IllegalArgumentException("无法解析 E2E 验收契约 JSON"));
        spec.validate();
        return spec;
    }

    public static E2eAcceptanceSpec fromMap(Map<String, Object> raw) {
        Checks.isNotNull(raw, () -> new IllegalArgumentException("E2E 验收契约对象不能为空"));
        E2eAcceptanceSpec spec = Jsons.mapper().convertValue(raw, E2eAcceptanceSpec.class);
        Checks.isNotNull(spec, () -> new IllegalArgumentException("无法解析 E2E 验收契约对象"));
        spec.validate();
        return spec;
    }

    /** 将契约名称规范化为安全文件名（拒绝路径遍历与特殊字符）。 */
    public static String sanitizeSpecName(String raw) {
        String text = Checks.isNotBlank(raw, () -> new IllegalArgumentException("契约名称不能为空"));
        String base = text.endsWith(".json") ? text.substring(0, text.length() - 5) : text;
        Checks.isTrue(!base.contains("/") && !base.contains("\\") && !base.contains(".."),
            () -> new IllegalArgumentException("契约名称不得包含路径分隔符或上级目录引用: " + raw));
        String cleaned = base.replaceAll("[^a-zA-Z0-9._-]", "-").replaceAll("-{2,}", "-");
        while (cleaned.startsWith("-") || cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1);
        }
        while (cleaned.endsWith("-") || cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        String result = cleaned.toLowerCase(Locale.ROOT);
        Checks.isTrue(!result.isBlank() && result.length() <= 80,
            () -> new IllegalArgumentException("契约名称无效或过长: " + raw));
        return result;
    }
}
