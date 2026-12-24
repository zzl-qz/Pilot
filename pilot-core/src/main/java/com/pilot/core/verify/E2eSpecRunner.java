package com.pilot.core.verify;

import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 确定性可执行 E2E 验收契约运行引擎：编排跨步骤模板插值、四类场景执行、整套件硬超时熔断与报告/契约安全落盘
 */
public class E2eSpecRunner {

    /** 单次受限命令场景的执行结果快照 */
    public record CommandExecutionResult(int exitCode, String stdout, String stderr, boolean timedOut, String error) {
        /** 把 null 文本字段兜底成空串，省得下游判空 */
        public CommandExecutionResult {
            stdout = stdout == null ? "" : stdout;
            stderr = stderr == null ? "" : stderr;
            error = error == null ? "" : error;
        }
    }

    /** 受限命令场景执行器函数式接口（无 shell 拼接，直接传 argv） */
    @FunctionalInterface
    public interface CommandExecutor {
        CommandExecutionResult execute(Path workingDir, List<String> argv, Duration timeout);
    }

    /** 浏览器运行态断言的执行结果快照，含页面文本、控制台/页面/网络错计数与布局/刷新持久化标记 */
    public record BrowserAssertionResult(boolean available, boolean reachable, String pageText, int consoleErrors,
                                         int pageErrors, int failedRequests, boolean layoutPassed,
                                         boolean reloadPersisted, String detail) {
        /** 兜底文本空值并把错误计数钳制在非负范围 */
        public BrowserAssertionResult {
            pageText = pageText == null ? "" : pageText;
            consoleErrors = Math.max(0, consoleErrors);
            pageErrors = Math.max(0, pageErrors);
            failedRequests = Math.max(0, failedRequests);
            detail = detail == null ? "" : detail;
        }

        /** 构造浏览器执行器不可用的快捷结果（如未安装 Playwright 或环境受限） */
        public static BrowserAssertionResult unavailable(String reason) {
            return new BrowserAssertionResult(false, false, "", 0, 0, 0, false, false,
                    reason == null || reason.isBlank() ? "浏览器断言执行器不可用" : reason);
        }
    }

    /** 浏览器运行态断言执行器函数式接口 */
    @FunctionalInterface
    public interface BrowserAssertionExecutor {
        BrowserAssertionResult execute(E2eAcceptanceSpec.BrowserAssertionCheck check, Duration timeout);
    }

    private final CommandExecutor commandExecutor; // 受限命令场景执行器
    private final BrowserAssertionExecutor browserExecutor; // 浏览器运行态断言执行器
    private final LongSupplier nanosSource; // 单调纳秒时钟源（便于单测确定性注入）

    /** 使用默认命令/浏览器执行器与系统单调时钟构造运行引擎 */
    public E2eSpecRunner() {
        this(E2eScenarioExecutors::defaultCommandExecutor, E2eScenarioExecutors::defaultBrowserExecutor,
                System::nanoTime);
    }

    /** 使用自定义命令/浏览器执行器与系统默认时钟构造运行引擎 */
    public E2eSpecRunner(CommandExecutor commandExecutor, BrowserAssertionExecutor browserExecutor) {
        this(commandExecutor, browserExecutor, System::nanoTime);
    }

    /** 全参构造：任意参数传 null 时回退到默认实现，方便单测注入假时钟验证超时熔断 */
    public E2eSpecRunner(CommandExecutor commandExecutor, BrowserAssertionExecutor browserExecutor,
                         LongSupplier nanosSource) {
        this.commandExecutor = commandExecutor == null ? E2eScenarioExecutors::defaultCommandExecutor : commandExecutor;
        this.browserExecutor = browserExecutor == null ? E2eScenarioExecutors::defaultBrowserExecutor : browserExecutor;
        this.nanosSource = nanosSource == null ? System::nanoTime : nanosSource;
    }

    /**
     * 执行 E2E 验收契约（不落盘报告）
     */
    public E2eSpecReport run(Path workspace, E2eAcceptanceSpec spec) {
        return run(workspace, spec, null, Map.of());
    }

    /**
     * 执行 E2E 验收契约；当 sessionId 非空时自动落盘 Markdown 证据报告至 `.pilot/workflows/<sessionId>/e2e-report.md`
     */
    public E2eSpecReport run(Path workspace, E2eAcceptanceSpec spec, String sessionId) {
        return run(workspace, spec, sessionId, Map.of());
    }

    /**
     * 执行 E2E 验收契约并注入运行时变量覆盖（runtimeVars 优先于契约内置 vars）
     */
    public E2eSpecReport run(Path workspace, E2eAcceptanceSpec spec, String sessionId,
                             Map<String, String> runtimeVars) {
        Checks.isNotNull(workspace, "workspace 不能为空");
        Checks.isNotNull(spec, "E2E 验收契约不能为空");
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(normalizedWorkspace), "工作区目录不存在: " + normalizedWorkspace);
        spec.validate();

        // 1. 初始化跨步骤变量上下文与整套件超时预算
        Map<String, String> vars = E2eTemplateVars.initialContext(spec.vars(), runtimeVars);
        E2eScenarioExecutors.ScenarioContext ctx =
                new E2eScenarioExecutors.ScenarioContext(normalizedWorkspace, new PathValidator(normalizedWorkspace),
                        vars);
        long suiteStartNanos = nanosSource.getAsLong();
        long suiteTimeoutMs = spec.effectiveSuiteTimeoutMs();
        boolean suiteTimedOut = false;
        List<E2eSpecReport.ScenarioResult> results = new ArrayList<>(spec.scenarios().size());

        // 2. 按序执行场景，达到整套件超时上限后立即熔断后续场景
        for (int i = 0; i < spec.scenarios().size(); i++) {
            E2eAcceptanceSpec.Scenario scenario = spec.scenarios().get(i);
            String id = scenario.effectiveId(i);
            String name = scenario.effectiveName(i);
            long remainingSuiteMs = suiteTimeoutMs - E2eScenarioExecutors.elapsedMillis(suiteStartNanos, nanosSource);
            if (remainingSuiteMs <= 0L) {
                suiteTimedOut = true;
                results.add(new E2eSpecReport.ScenarioResult(
                        id, name, scenario.type(), E2eSpecReport.Status.FAIL, 0L, "suite_timeout",
                        List.of("整套件已达到硬超时上限（" + suiteTimeoutMs + "ms），中止后续场景"), "已熔断未执行"));
                continue;
            }
            long stepTimeoutMs = Math.min(scenario.effectiveTimeoutMs(), remainingSuiteMs);
            E2eScenarioExecutors.ScenarioMeta meta = new E2eScenarioExecutors.ScenarioMeta(
                    id, name, Duration.ofMillis(Math.max(1L, stepTimeoutMs)), nanosSource.getAsLong());
            results.add(runScenario(ctx, scenario, meta));
            if (E2eScenarioExecutors.elapsedMillis(suiteStartNanos, nanosSource) >= suiteTimeoutMs
                    && i + 1 < spec.scenarios().size()) {
                suiteTimedOut = true;
            }
        }

        // 3. 汇总报告并在指定 sessionId 时原子落盘
        E2eSpecReport report = new E2eSpecReport(
                spec.name(), spec.description(), Instant.now(),
                E2eScenarioExecutors.elapsedMillis(suiteStartNanos, nanosSource), suiteTimedOut, results, "");
        if (sessionId != null && !sessionId.isBlank()) {
            report = report.withPersistedReportPath(saveReport(normalizedWorkspace, sessionId, report));
        }
        return report;
    }

    /**
     * 将 E2E 验收报告以 Markdown 原子写入 `.pilot/workflows/<sessionId>/e2e-report.md`
     */
    public static String saveReport(Path workspace, String sessionId, E2eSpecReport report) {
        return E2eSpecStorage.saveReport(workspace, sessionId, report);
    }

    /**
     * 将 E2E 验收契约持久化到 `.pilot/e2e/<name>.json`，沉淀为回归套件
     */
    public static String saveSpec(Path workspace, String specName, E2eAcceptanceSpec spec) throws IOException {
        return E2eSpecStorage.saveSpec(workspace, specName, spec);
    }

    /**
     * 从工作区 `.pilot/e2e/` 安全加载指定名称或相对路径的 E2E 契约
     */
    public static E2eAcceptanceSpec loadSpec(Path workspace, String nameOrPath) throws IOException {
        return E2eSpecStorage.loadSpec(workspace, nameOrPath);
    }

    /**
     * 列举工作区 `.pilot/e2e/` 下的所有契约相对路径
     */
    public static List<String> listSpecs(Path workspace) {
        return E2eSpecStorage.listSpecs(workspace);
    }

    /**
     * 严格校验 URI 仅限本机回环（127.0.0.1 / localhost / ::1）且防 DNS 重绑定 SSRF
     */
    public static URI validateLoopbackUri(String rawUrl) {
        return E2eLoopbackHttp.validateLoopbackUri(rawUrl);
    }

    static JsonNode evaluateJsonPath(JsonNode root, String rawPath) {
        return E2eJsonPath.evaluate(root, rawPath);
    }

    /** 按场景失败清单算出稳定 12 位指纹并封装成 FAIL 报告项，便于跨轮去重 */
    static E2eSpecReport.ScenarioResult failResult(String id, String name, E2eAcceptanceSpec.ScenarioType type,
                                                   long durationMs, List<String> failures, String detail) {
        String sig = Sha256.hex(id + "\n" + String.join("\n", failures)).substring(0, 12);
        return new E2eSpecReport.ScenarioResult(
                id, name, type, E2eSpecReport.Status.FAIL, durationMs, sig, failures, detail);
    }

    /** 按场景类型分发到对应执行器，并兜底捕获所有运行时异常转成单条失败结果不中断整套件 */
    private E2eSpecReport.ScenarioResult runScenario(E2eScenarioExecutors.ScenarioContext ctx,
                                                     E2eAcceptanceSpec.Scenario scenario,
                                                     E2eScenarioExecutors.ScenarioMeta meta) {
        try {
            // 按四类验收场景分别路由到对应执行器
            return switch (scenario.type()) {
                case HTTP -> E2eScenarioExecutors.executeHttp(ctx, scenario.http(), meta, nanosSource);
                case COMMAND -> E2eScenarioExecutors.executeCommand(
                        ctx, scenario.command(), meta, commandExecutor, nanosSource);
                case FILE_PERSISTENCE -> E2eScenarioExecutors.executeFilePersistence(
                        ctx, scenario.filePersistence(), meta, nanosSource);
                case BROWSER_ASSERTION -> E2eScenarioExecutors.executeBrowserAssertion(
                        ctx, scenario.browserAssertion(), meta, browserExecutor, nanosSource);
            };
        } catch (RuntimeException e) {
            // 单个场景抛异常（如变量未定义、路径越界）只记该场景 FAIL，保留后续场景与整份报告
            String msg = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName()
                    : e.getMessage();
            return failResult(
                    meta.getId(), meta.getName(), scenario.type(),
                    E2eScenarioExecutors.elapsedMillis(meta.getStartNanos(), nanosSource),
                    List.of(msg), e.getClass().getSimpleName());
        }
    }
}
