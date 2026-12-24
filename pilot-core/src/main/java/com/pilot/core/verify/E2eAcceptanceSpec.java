package com.pilot.core.verify;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 确定性可执行 E2E 验收契约定义：支持内联执行、`.pilot/e2e/<name>.json` 沉淀回归、跨步骤变量提取插值与有界多步浏览器交互旅程
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record E2eAcceptanceSpec(String name, String description, Long suiteTimeoutMs, List<Scenario> scenarios,
                                Map<String, String> vars) {

    public static final int MAX_SCENARIOS = 50; // 单套件最大场景数硬上限
    public static final int MAX_BROWSER_ACTIONS = 20; // 单条浏览器场景最大交互动作数
    public static final int MIN_BROWSER_WAIT_MS = 50; // 浏览器 wait 动作最小等待毫秒数
    public static final int DEFAULT_BROWSER_WAIT_MS = 500; // 浏览器 wait 动作默认等待毫秒数
    public static final int MAX_BROWSER_WAIT_MS = 15_000; // 浏览器 wait 动作最大等待毫秒数
    public static final Set<String> ALLOWED_BROWSER_ACTIONS = Set.of(
            "fill", "click", "press", "select", "wait", "navigate"); // 浏览器交互动作白名单
    public static final long MIN_STEP_TIMEOUT_MS = 100L; // 单步最小超时毫秒数
    public static final long DEFAULT_STEP_TIMEOUT_MS = 15_000L; // 单步默认超时毫秒数
    public static final long MAX_STEP_TIMEOUT_MS = 60_000L; // 单步最大超时毫秒数
    public static final long MIN_SUITE_TIMEOUT_MS = 500L; // 整套件最小超时毫秒数
    public static final long DEFAULT_SUITE_TIMEOUT_MS = 180_000L; // 整套件默认超时毫秒数
    public static final long MAX_SUITE_TIMEOUT_MS = 180_000L; // 整套件最大超时毫秒数

    private static final Pattern UNSAFE_SPEC_NAME_CHARS = Pattern.compile("[^a-zA-Z0-9._-]"); // 契约文件名非法字符
    private static final Pattern MULTI_DASH = Pattern.compile("-{2,}"); // 连续短横线折叠

    /** 构造时兜底默认套件名并固化场景列表与初始变量表 */
    public E2eAcceptanceSpec {
        name = name == null || name.isBlank() ? "e2e-suite" : name.strip();
        description = description == null ? "" : description.strip();
        scenarios = scenarios == null ? List.of() : List.copyOf(scenarios);
        vars = E2eTemplateVars.copyStringMap(vars, "vars");
    }

    /**
     * 向后兼容旧 4 参数构造器（默认空变量表）
     */
    public E2eAcceptanceSpec(String name, String description, Long suiteTimeoutMs, List<Scenario> scenarios) {
        this(name, description, suiteTimeoutMs, scenarios, Map.of());
    }

    /** 支持的四类确定性验收场景枚举 */
    public enum ScenarioType {
        HTTP("http"),
        COMMAND("command"),
        FILE_PERSISTENCE("file_persistence"),
        BROWSER_ASSERTION("browser_assertion");

        private final String wire; // JSON 协议字段值

        /** 绑定 JSON 序列化协议名 */
        ScenarioType(String wire) {
            this.wire = wire;
        }

        @JsonValue
        public String wire() {
            return wire;
        }

        /** 兼容蛇形、短横线与枚举大写名的场景类型反序列化入口 */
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

    /** HTTP 回环接口验收配置（含状态码、文本/JSON 断言、重定向策略与变量提取） */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HttpCheck(String url, String method, Map<String, String> headers, String body, Integer expectStatus,
                            Integer expectStatusMin, Integer expectStatusMax, List<String> expectBodyContains,
                            List<String> expectBodyNotContains, Map<String, Object> expectJsonPathEquals,
                            List<String> expectJsonPathExists, Boolean followRedirects,
                            @JsonAlias("extract_json_path") Map<String, String> extractJsonPath) {
        /** 兜底默认 GET 方法并对各断言集合做不可变拷贝 */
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

        /** 未显式指定时默认跟随重定向；但若明确断言 3xx 状态码则不跟随，以便直接验 3xx 响应 */
        public boolean shouldFollowRedirects() {
            if (followRedirects != null) {
                return followRedirects;
            }
            return expectStatus == null || expectStatus < 300 || expectStatus >= 400;
        }
    }

    /** 受限命令验收配置（无 shell 拼接，直接传 argv 与退出码/stdout 断言） */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CommandCheck(List<String> argv, String workingDir, Integer expectExitCode,
                               List<String> expectStdoutContains, List<String> expectStdoutNotContains,
                               @JsonAlias("extract_regex") Map<String, String> extractRegex) {
        /** 构造时固化 argv、文本期望与正则提取表 */
        public CommandCheck {
            argv = argv == null ? List.of() : List.copyOf(argv);
            workingDir = workingDir == null ? "" : workingDir.strip();
            expectStdoutContains = expectStdoutContains == null ? List.of() : List.copyOf(expectStdoutContains);
            expectStdoutNotContains = expectStdoutNotContains == null ? List.of() : List.copyOf(expectStdoutNotContains);
            extractRegex = E2eTemplateVars.copyStringMap(extractRegex, "command.extractRegex");
        }

        /**
         * 向后兼容旧 5 参数构造器
         */
        public CommandCheck(List<String> argv, String workingDir, Integer expectExitCode,
                            List<String> expectStdoutContains, List<String> expectStdoutNotContains) {
            this(argv, workingDir, expectExitCode, expectStdoutContains, expectStdoutNotContains, Map.of());
        }

        public int expectedExitCode() {
            return expectExitCode == null ? 0 : expectExitCode;
        }
    }

    /** 工作区文件落盘验收配置（校验存在性、文本/JSON 断言与变量提取） */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FilePersistenceCheck(String path, Boolean expectExists, List<String> expectContains,
                                       List<String> expectNotContains, Map<String, Object> expectJsonPathEquals,
                                       List<String> expectJsonPathExists,
                                       @JsonAlias("extract_json_path") Map<String, String> extractJsonPath) {
        /** 构造时规范化路径并不可变拷贝各类断言集合 */
        public FilePersistenceCheck {
            path = path == null ? "" : path.strip();
            expectContains = expectContains == null ? List.of() : List.copyOf(expectContains);
            expectNotContains = expectNotContains == null ? List.of() : List.copyOf(expectNotContains);
            expectJsonPathEquals = expectJsonPathEquals == null ? Map.of() : Map.copyOf(expectJsonPathEquals);
            expectJsonPathExists = expectJsonPathExists == null ? List.of() : List.copyOf(expectJsonPathExists);
            extractJsonPath = E2eTemplateVars.copyStringMap(extractJsonPath, "filePersistence.extractJsonPath");
        }

        /**
         * 向后兼容旧 6 参数构造器
         */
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
     * 线性有界浏览器交互动作：仅允许白名单动作，wait.ms 自动钳制在 [50, 15000]ms
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BrowserAction(String action, String selector, @JsonAlias("target_text") String targetText,
                                String role, Boolean exact, String text, String key, List<String> values,
                                String url, String state, Integer ms) {
        /** 构造时统一动作名小写、裁掉定位参数空白并钳制 wait 毫秒数 */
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

    /** 浏览器运行态与多步交互验收配置 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BrowserAssertionCheck(String url, List<String> expectVisibleText, List<String> expectAbsentText,
                                        Boolean requireZeroConsoleErrors, Boolean requireZeroPageErrors,
                                        Boolean requireZeroFailedRequests, Boolean requireLayoutPassed,
                                        Boolean verifyReloadPersistence, List<BrowserAction> actions) {
        /** 构造时规范化目标地址并固化文本期望与交互动作列表 */
        public BrowserAssertionCheck {
            url = url == null ? "" : url.strip();
            expectVisibleText = expectVisibleText == null ? List.of() : List.copyOf(expectVisibleText);
            expectAbsentText = expectAbsentText == null ? List.of() : List.copyOf(expectAbsentText);
            actions = actions == null ? List.of() : List.copyOf(actions);
        }

        /**
         * 向后兼容旧 8 参数构造调用（保持 pilot-server 既有调用点零编译破坏）
         */
        public BrowserAssertionCheck(String url, List<String> expectVisibleText, List<String> expectAbsentText,
                                     Boolean... flags) {
            this(url, expectVisibleText, expectAbsentText, flagAt(flags, 0), flagAt(flags, 1), flagAt(flags, 2),
                    flagAt(flags, 3), flagAt(flags, 4), List.of());
            Checks.isTrue(flags == null || flags.length <= 5,
                    "BrowserAssertionCheck 兼容构造器最多接受 5 个布尔开关参数");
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

    /** 单条验收场景定义：按 type 关联对应的四选一检查配置 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Scenario(String id, String name, ScenarioType type, Long timeoutMs, HttpCheck http,
                           CommandCheck command, @JsonAlias("file_persistence") FilePersistenceCheck filePersistence,
                           @JsonAlias("browser_assertion") BrowserAssertionCheck browserAssertion) {
        /** 构造时裁掉 id 和 name 前后空白 */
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

        /** 返回钳制在 [MIN_STEP_TIMEOUT_MS, MAX_STEP_TIMEOUT_MS] 内的单步有效超时 */
        public long effectiveTimeoutMs() {
            if (timeoutMs == null || timeoutMs <= 0L) {
                return DEFAULT_STEP_TIMEOUT_MS;
            }
            return Math.min(MAX_STEP_TIMEOUT_MS, Math.max(MIN_STEP_TIMEOUT_MS, timeoutMs));
        }
    }

    /** 返回钳制在 [MIN_SUITE_TIMEOUT_MS, MAX_SUITE_TIMEOUT_MS] 内的整套件有效硬超时 */
    public long effectiveSuiteTimeoutMs() {
        if (suiteTimeoutMs == null || suiteTimeoutMs <= 0L) {
            return DEFAULT_SUITE_TIMEOUT_MS;
        }
        return Math.min(MAX_SUITE_TIMEOUT_MS, Math.max(MIN_SUITE_TIMEOUT_MS, suiteTimeoutMs));
    }

    /**
     * 校验契约合法性与防死循环规模上限
     */
    public void validate() {
        E2eTemplateVars.validateVarMap(vars, "vars");
        Checks.isTrue(!scenarios.isEmpty(), "E2E 验收契约至少需要包含 1 条场景");
        Checks.isTrue(scenarios.size() <= MAX_SCENARIOS,
                "E2E 验收契约场景数超过硬上限（" + scenarios.size() + " > " + MAX_SCENARIOS + "）");
        for (int i = 0; i < scenarios.size(); i++) {
            validateScenario(scenarios.get(i), "场景 #" + (i + 1));
        }
    }

    /**
     * 校验多步浏览器交互动作的白名单、必填字段与防死循环上限
     */
    static void validateBrowserActions(List<BrowserAction> actions, String label) {
        if (actions == null || actions.isEmpty()) {
            return;
        }
        Checks.isTrue(actions.size() <= MAX_BROWSER_ACTIONS,
                label + " 交互步数超过硬上限（" + actions.size() + " > " + MAX_BROWSER_ACTIONS + "）");
        for (int i = 0; i < actions.size(); i++) {
            validateSingleBrowserAction(actions.get(i), label + "[" + i + "]");
        }
    }

    /** 反序列化 JSON 字符串为契约对象并立即执行完整合法性校验 */
    public static E2eAcceptanceSpec parse(String json) {
        String text = Checks.isNotBlank(json, "E2E 验收契约 JSON 不能为空");
        E2eAcceptanceSpec spec = Jsons.mapper().readValue(text, E2eAcceptanceSpec.class);
        Checks.isNotNull(spec, "无法解析 E2E 验收契约 JSON");
        spec.validate();
        return spec;
    }

    /** 将工具入参 Map 转换为契约对象并立即执行完整合法性校验 */
    public static E2eAcceptanceSpec fromMap(Map<String, Object> raw) {
        Checks.isNotNull(raw, "E2E 验收契约对象不能为空");
        E2eAcceptanceSpec spec = Jsons.mapper().convertValue(raw, E2eAcceptanceSpec.class);
        Checks.isNotNull(spec, "无法解析 E2E 验收契约对象");
        spec.validate();
        return spec;
    }

    /**
     * 将契约名称规范化为安全文件名（拒绝路径遍历与特殊字符）
     */
    public static String sanitizeSpecName(String raw) {
        // 先剥掉可选 .json 后缀，并直接拒绝含斜杠或 `..` 的路径遍历输入
        String text = Checks.isNotBlank(raw, "契约名称不能为空");
        String base = text.endsWith(".json") ? text.substring(0, text.length() - 5) : text;
        Checks.isTrue(!base.contains("/") && !base.contains("\\") && !base.contains(".."),
                "契约名称不得包含路径分隔符或上级目录引用: " + raw);

        // 非白名单字符压成单个短横线，再剥掉首尾点号/横线防止生成隐藏文件或非法文件名
        String cleaned = MULTI_DASH.matcher(UNSAFE_SPEC_NAME_CHARS.matcher(base).replaceAll("-")).replaceAll("-");
        while (cleaned.startsWith("-") || cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1);
        }
        while (cleaned.endsWith("-") || cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        String result = cleaned.toLowerCase(Locale.ROOT);
        Checks.isTrue(!result.isBlank() && result.length() <= 80, "契约名称无效或过长: " + raw);
        return result;
    }

    /** 按场景类型校验对应子配置块非空，并复核变量提取表或浏览器动作列表合法性 */
    private static void validateScenario(Scenario scenario, String label) {
        Checks.isNotNull(scenario, label + " 不能为空");
        Checks.isNotNull(scenario.type(), label + " 缺少有效 type");
        // 按四类场景分别核对必填配置块、变量提取规则及语义冲突（如 expectExists=false 不得提取变量）
        switch (scenario.type()) {
            case HTTP -> {
                HttpCheck http = Checks.isNotNull(scenario.http(), label + " 类型为 http 但缺少 http 配置");
                E2eTemplateVars.validateExtractionMap(http.extractJsonPath(), label + ".http.extractJsonPath", false);
            }
            case COMMAND -> {
                CommandCheck command = Checks.isNotNull(scenario.command(), label + " 类型为 command 但缺少 command 配置");
                E2eTemplateVars.validateExtractionMap(command.extractRegex(), label + ".command.extractRegex", true);
            }
            case FILE_PERSISTENCE -> {
                FilePersistenceCheck file = Checks.isNotNull(
                        scenario.filePersistence(), label + " 类型为 file_persistence 但缺少 filePersistence 配置");
                E2eTemplateVars.validateExtractionMap(
                        file.extractJsonPath(), label + ".filePersistence.extractJsonPath", false);
                Checks.isTrue(file.expectedExists() || file.extractJsonPath().isEmpty(),
                        label + " expectExists=false 时不能配置 extractJsonPath");
            }
            case BROWSER_ASSERTION -> {
                BrowserAssertionCheck browser = Checks.isNotNull(
                        scenario.browserAssertion(), label + " 类型为 browser_assertion 但缺少 browserAssertion 配置");
                validateBrowserActions(browser.actions(), label + ".browserAssertion.actions");
            }
            default -> throw new IllegalArgumentException(label + " 不支持的场景类型: " + scenario.type());
        }
    }

    /** 校验单条浏览器动作属于白名单且具备该动作对应的必填定位符或参数 */
    private static void validateSingleBrowserAction(BrowserAction action, String label) {
        Checks.isNotNull(action, label + " 不能为空");
        String type = action.action();
        Checks.isTrue(ALLOWED_BROWSER_ACTIONS.contains(type),
                label + " 不支持的浏览器动作（仅允许 fill/click/press/select/wait/navigate，禁止循环或跳转）: " + type);
        switch (type) {
            case "fill" -> {
                Checks.isTrue(action.hasLocator(), label + " fill 动作缺少 selector 或 targetText");
                Checks.isNotNull(action.text(), label + " fill 动作缺少 text");
            }
            case "click" -> Checks.isTrue(action.hasLocator(), label + " click 动作缺少 selector 或 targetText");
            case "press" -> Checks.isNotBlank(action.key(), label + " press 动作缺少 key");
            case "select" -> {
                Checks.isTrue(action.hasLocator(), label + " select 动作缺少 selector 或 targetText");
                Checks.isTrue(action.values() != null && !action.values().isEmpty(),
                        label + " select 动作缺少非空 values");
            }
            case "navigate" -> Checks.isNotBlank(action.url(), label + " navigate 动作缺少 url");
            case "wait" -> {
                // ms 已在构造器钳制于 [50, 15000]；允许按时间或按 selector/targetText/state 等待
            }
            default -> throw new IllegalArgumentException(label + " 不支持的浏览器动作: " + type);
        }
    }
}
