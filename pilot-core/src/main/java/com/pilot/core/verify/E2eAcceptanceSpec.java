package com.pilot.core.verify;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

/**
 * 确定性可执行 E2E 验收契约定义：支持内联执行与落盘至 {@code .pilot/e2e/<name>.json} 沉淀回归套件。
 *
 * <p>内置严格硬上限以防止无限执行与超时失控：单套件最多 {@value #MAX_SCENARIOS} 条场景、
 * 单步默认 {@value #DEFAULT_STEP_TIMEOUT_MS}ms（硬上限 {@value #MAX_STEP_TIMEOUT_MS}ms）、
 * 整套件硬上限 {@value #MAX_SUITE_TIMEOUT_MS}ms。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record E2eAcceptanceSpec(String name, String description, Long suiteTimeoutMs, List<Scenario> scenarios) {
    public static final int MAX_SCENARIOS = 50;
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
        Boolean followRedirects) {
        public HttpCheck {
            url = url == null ? "" : url.strip();
            method = method == null || method.isBlank() ? "GET" : method.strip().toUpperCase(Locale.ROOT);
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            expectBodyContains = expectBodyContains == null ? List.of() : List.copyOf(expectBodyContains);
            expectBodyNotContains = expectBodyNotContains == null ? List.of() : List.copyOf(expectBodyNotContains);
            expectJsonPathEquals = expectJsonPathEquals == null ? Map.of() : Map.copyOf(expectJsonPathEquals);
            expectJsonPathExists = expectJsonPathExists == null ? List.of() : List.copyOf(expectJsonPathExists);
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
        List<String> expectStdoutContains, List<String> expectStdoutNotContains) {
        public CommandCheck {
            argv = argv == null ? List.of() : List.copyOf(argv);
            workingDir = workingDir == null ? "" : workingDir.strip();
            expectStdoutContains = expectStdoutContains == null ? List.of() : List.copyOf(expectStdoutContains);
            expectStdoutNotContains =
                expectStdoutNotContains == null ? List.of() : List.copyOf(expectStdoutNotContains);
        }

        public int expectedExitCode() {
            return expectExitCode == null ? 0 : expectExitCode;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FilePersistenceCheck(String path, Boolean expectExists, List<String> expectContains,
        List<String> expectNotContains, Map<String, Object> expectJsonPathEquals, List<String> expectJsonPathExists) {
        public FilePersistenceCheck {
            path = path == null ? "" : path.strip();
            expectContains = expectContains == null ? List.of() : List.copyOf(expectContains);
            expectNotContains = expectNotContains == null ? List.of() : List.copyOf(expectNotContains);
            expectJsonPathEquals = expectJsonPathEquals == null ? Map.of() : Map.copyOf(expectJsonPathEquals);
            expectJsonPathExists = expectJsonPathExists == null ? List.of() : List.copyOf(expectJsonPathExists);
        }

        public boolean expectedExists() {
            return expectExists == null || expectExists;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BrowserAssertionCheck(String url, List<String> expectVisibleText, List<String> expectAbsentText,
        Boolean requireZeroConsoleErrors, Boolean requireZeroPageErrors, Boolean requireZeroFailedRequests,
        Boolean requireLayoutPassed, Boolean verifyReloadPersistence) {
        public BrowserAssertionCheck {
            url = url == null ? "" : url.strip();
            expectVisibleText = expectVisibleText == null ? List.of() : List.copyOf(expectVisibleText);
            expectAbsentText = expectAbsentText == null ? List.of() : List.copyOf(expectAbsentText);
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
        Checks.isTrue(!scenarios.isEmpty(), () -> new IllegalArgumentException("E2E 验收契约至少需要包含 1 条场景"));
        Checks.isTrue(scenarios.size() <= MAX_SCENARIOS,
            () -> new IllegalArgumentException("E2E 验收契约场景数超过硬上限（" + scenarios.size() + " > " + MAX_SCENARIOS + "）"));
        for (int i = 0; i < scenarios.size(); i++) {
            Scenario scenario = scenarios.get(i);
            String label = "场景 #" + (i + 1);
            Checks.isNotNull(scenario, () -> new IllegalArgumentException(label + " 不能为空"));
            Checks.isNotNull(scenario.type(), () -> new IllegalArgumentException(label + " 缺少有效 type"));
            switch (scenario.type()) {
                case HTTP -> Checks.isNotNull(scenario.http(),
                    () -> new IllegalArgumentException(label + " 类型为 http 但缺少 http 配置"));
                case COMMAND -> Checks.isNotNull(scenario.command(),
                    () -> new IllegalArgumentException(label + " 类型为 command 但缺少 command 配置"));
                case FILE_PERSISTENCE -> Checks.isNotNull(scenario.filePersistence(),
                    () -> new IllegalArgumentException(label + " 类型为 file_persistence 但缺少 filePersistence 配置"));
                case BROWSER_ASSERTION -> Checks.isNotNull(scenario.browserAssertion(),
                    () -> new IllegalArgumentException(label + " 类型为 browser_assertion 但缺少 browserAssertion 配置"));
                default -> throw new IllegalArgumentException(label + " 不支持的场景类型: " + scenario.type());
            }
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
