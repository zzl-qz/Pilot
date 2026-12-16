package com.pilot.core.verify;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.flow.WorkflowRecordStore;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

/**
 * 确定性可执行 E2E 验收契约运行引擎。
 *
 * <ul>
 *   <li>支持跨步骤安全模板插值（{@code {{varName}}}，严格单遍非递归）与变量提取（{@code extractJsonPath} / {@code extractRegex}）；</li>
 *   <li>{@code http}：插值后委托 {@link E2eLoopbackHttp} 严格限制本机回环并防重定向 SSRF；</li>
 *   <li>{@code command}：插值后复核参数数组与工作目录边界（禁止 shell/提权包装器），带硬超时和进程树清理；</li>
 *   <li>{@code file_persistence}：插值后通过 {@link PathValidator} 限制在工作区边界内校验落盘文本与 JSON 字段；</li>
 *   <li>{@code browser_assertion}：插值后复核主 URL 与多步交互 {@code navigate} 回环边界，交由 {@link BrowserAssertionExecutor} 执行。</li>
 * </ul>
 */
public final class E2eSpecRunner {
    private static final Logger LOG = LoggerFactory.getLogger(E2eSpecRunner.class);
    private static final int MAX_COMMAND_OUTPUT_BYTES = 512 * 1024;
    private static final long MAX_FILE_READ_BYTES = 4L * 1024 * 1024;
    private static final Set<String> DISALLOWED_SHELL_BINARIES =
        Set.of("sh", "bash", "zsh", "dash", "fish", "csh", "tcsh", "ksh", "cmd", "cmd.exe", "cmd.com", "powershell",
            "powershell.exe", "pwsh", "pwsh.exe", "env", "env.exe", "sudo", "su", "doas", "pkexec");

    private record ScenarioContext(Path workspace, PathValidator pathValidator, Map<String, String> vars) {
    }

    private record ScenarioMeta(String id, String name, Duration timeout, long startNanos) {
    }

    public record CommandExecutionResult(int exitCode, String stdout, String stderr, boolean timedOut, String error) {
        public CommandExecutionResult {
            stdout = stdout == null ? "" : stdout;
            stderr = stderr == null ? "" : stderr;
            error = error == null ? "" : error;
        }
    }

    @FunctionalInterface
    public interface CommandExecutor {
        CommandExecutionResult execute(Path workingDir, List<String> argv, Duration timeout);
    }

    public record BrowserAssertionResult(boolean available, boolean reachable, String pageText, int consoleErrors,
        int pageErrors, int failedRequests, boolean layoutPassed, boolean reloadPersisted, String detail) {
        public BrowserAssertionResult {
            pageText = pageText == null ? "" : pageText;
            consoleErrors = Math.max(0, consoleErrors);
            pageErrors = Math.max(0, pageErrors);
            failedRequests = Math.max(0, failedRequests);
            detail = detail == null ? "" : detail;
        }

        public static BrowserAssertionResult unavailable(String reason) {
            return new BrowserAssertionResult(false, false, "", 0, 0, 0, false, false,
                reason == null || reason.isBlank() ? "浏览器断言执行器不可用" : reason);
        }
    }

    @FunctionalInterface
    public interface BrowserAssertionExecutor {
        BrowserAssertionResult execute(E2eAcceptanceSpec.BrowserAssertionCheck check, Duration timeout);
    }

    private final CommandExecutor commandExecutor;
    private final BrowserAssertionExecutor browserExecutor;
    private final LongSupplier nanosSource;

    public E2eSpecRunner() {
        this(E2eSpecRunner::defaultCommandExecutor, E2eSpecRunner::defaultBrowserExecutor, System::nanoTime);
    }

    public E2eSpecRunner(CommandExecutor commandExecutor, BrowserAssertionExecutor browserExecutor) {
        this(commandExecutor, browserExecutor, System::nanoTime);
    }

    public E2eSpecRunner(CommandExecutor commandExecutor, BrowserAssertionExecutor browserExecutor,
        LongSupplier nanosSource) {
        this.commandExecutor = commandExecutor == null ? E2eSpecRunner::defaultCommandExecutor : commandExecutor;
        this.browserExecutor = browserExecutor == null ? E2eSpecRunner::defaultBrowserExecutor : browserExecutor;
        this.nanosSource = nanosSource == null ? System::nanoTime : nanosSource;
    }

    /** 执行 E2E 验收契约（不落盘报告）。 */
    public E2eSpecReport run(Path workspace, E2eAcceptanceSpec spec) {
        return run(workspace, spec, null, Map.of());
    }

    /** 执行 E2E 验收契约；当 {@code sessionId} 非空时自动落盘 Markdown 证据报告至 {@code .pilot/workflows/<sessionId>/e2e-report.md}。 */
    public E2eSpecReport run(Path workspace, E2eAcceptanceSpec spec, String sessionId) {
        return run(workspace, spec, sessionId, Map.of());
    }

    /** 执行 E2E 验收契约并注入运行时变量覆盖（{@code runtimeVars} 优先于契约内置 {@code vars}）。 */
    public E2eSpecReport run(Path workspace, E2eAcceptanceSpec spec, String sessionId,
        Map<String, String> runtimeVars) {
        Checks.isNotNull(workspace, () -> new IllegalArgumentException("workspace 不能为空"));
        Checks.isNotNull(spec, () -> new IllegalArgumentException("E2E 验收契约不能为空"));
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(normalizedWorkspace),
            () -> new IllegalArgumentException("工作区目录不存在: " + normalizedWorkspace));
        spec.validate();

        Map<String, String> vars = E2eTemplateVars.initialContext(spec.vars(), runtimeVars);
        ScenarioContext ctx = new ScenarioContext(normalizedWorkspace, new PathValidator(normalizedWorkspace), vars);
        long suiteStartNanos = nanosSource.getAsLong();
        long suiteTimeoutMs = spec.effectiveSuiteTimeoutMs();
        boolean suiteTimedOut = false;
        List<E2eSpecReport.ScenarioResult> results = new ArrayList<>(spec.scenarios().size());

        for (int i = 0; i < spec.scenarios().size(); i++) {
            E2eAcceptanceSpec.Scenario scenario = spec.scenarios().get(i);
            String id = scenario.effectiveId(i);
            String name = scenario.effectiveName(i);
            long remainingSuiteMs = suiteTimeoutMs - elapsedMillis(suiteStartNanos);
            if (remainingSuiteMs <= 0L) {
                suiteTimedOut = true;
                results.add(new E2eSpecReport.ScenarioResult(id, name, scenario.type(), E2eSpecReport.Status.FAIL, 0L,
                    "suite_timeout", List.of("整套件已达到硬超时上限（" + suiteTimeoutMs + "ms），中止后续场景"), "已熔断未执行"));
                continue;
            }
            long stepTimeoutMs = Math.min(scenario.effectiveTimeoutMs(), remainingSuiteMs);
            ScenarioMeta meta =
                new ScenarioMeta(id, name, Duration.ofMillis(Math.max(1L, stepTimeoutMs)), nanosSource.getAsLong());
            results.add(runScenario(ctx, scenario, meta));
            if (elapsedMillis(suiteStartNanos) >= suiteTimeoutMs && i + 1 < spec.scenarios().size()) {
                suiteTimedOut = true;
            }
        }

        E2eSpecReport report = new E2eSpecReport(spec.name(), spec.description(), Instant.now(),
            elapsedMillis(suiteStartNanos), suiteTimedOut, results, "");
        if (sessionId != null && !sessionId.isBlank()) {
            report = report.withPersistedReportPath(saveReport(normalizedWorkspace, sessionId, report));
        }
        return report;
    }

    /** 将 E2E 验收报告以 Markdown 原子写入 {@code .pilot/workflows/<sessionId>/e2e-report.md}。 */
    public static String saveReport(Path workspace, String sessionId, E2eSpecReport report) {
        if (workspace == null || report == null) {
            return "";
        }
        Path root = workspace.toAbsolutePath().normalize();
        Path target = WorkflowRecordStore.workflowDir(root, sessionId).resolve("e2e-report.md");
        String relative = root.relativize(target.toAbsolutePath().normalize()).toString().replace('\\', '/');
        try {
            FileTrees.writeAtomic(target, report.withPersistedReportPath(relative).toMarkdown());
            return relative;
        } catch (IOException e) {
            LOG.warn("写入 E2E 验收报告失败 ({}): {}", target, e.getMessage());
            return "";
        }
    }

    /** 将 E2E 验收契约持久化到 {@code .pilot/e2e/<name>.json}，沉淀为回归套件。 */
    public static String saveSpec(Path workspace, String specName, E2eAcceptanceSpec spec) throws IOException {
        Checks.isNotNull(workspace, () -> new IllegalArgumentException("workspace 不能为空"));
        Checks.isNotNull(spec, () -> new IllegalArgumentException("E2E 验收契约不能为空"));
        spec.validate();
        String safeName =
            E2eAcceptanceSpec.sanitizeSpecName(specName == null || specName.isBlank() ? spec.name() : specName);
        Path root = workspace.toAbsolutePath().normalize().toRealPath();
        Path pilotDir = root.resolve(".pilot");
        assertSafeOptionalWorkspaceDir(root, pilotDir, ".pilot");
        Path e2eDir = pilotDir.resolve("e2e");
        assertSafeOptionalWorkspaceDir(root, e2eDir, ".pilot/e2e");
        Path target = e2eDir.resolve(safeName + ".json").normalize();
        Checks.isTrue(target.startsWith(e2eDir), () -> new WorkspaceViolationException("契约路径越界: " + safeName));
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            Checks.isTrue(!Files.isSymbolicLink(target),
                () -> new WorkspaceViolationException("拒绝通过符号链接写入契约文件: " + safeName));
        }
        String json = Jsons.mapper().writerWithDefaultPrettyPrinter().writeValueAsString(spec) + "\n";
        FileTrees.writeAtomic(target, json);
        return root.relativize(target).toString().replace('\\', '/');
    }

    /** 从工作区 {@code .pilot/e2e/} 安全加载指定名称或相对路径的 E2E 契约。 */
    public static E2eAcceptanceSpec loadSpec(Path workspace, String nameOrPath) throws IOException {
        Checks.isNotNull(workspace, () -> new IllegalArgumentException("workspace 不能为空"));
        String raw = Checks.isNotBlank(nameOrPath, () -> new IllegalArgumentException("specPath 不能为空"));
        Path root = workspace.toAbsolutePath().normalize().toRealPath();
        Path pilotDir = root.resolve(".pilot");
        assertSafeOptionalWorkspaceDir(root, pilotDir, ".pilot");
        Path e2eDir = pilotDir.resolve("e2e");
        Checks.isTrue(Files.isDirectory(e2eDir, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(e2eDir)
            && e2eDir.toRealPath().startsWith(root), () -> new IllegalArgumentException("工作区尚无 .pilot/e2e 契约目录"));
        Path realE2eDir = e2eDir.toRealPath();

        String normalized = raw.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        Path candidate = normalized.startsWith(".pilot/e2e/")
            ? realE2eDir.resolve(normalized.substring(".pilot/e2e/".length())).normalize()
            : realE2eDir.resolve(E2eAcceptanceSpec.sanitizeSpecName(normalized) + ".json").normalize();
        // 先校验路径边界，再探测文件存在性，杜绝跨目录存在性探测
        Checks.isTrue(candidate.startsWith(realE2eDir),
            () -> new WorkspaceViolationException("拒绝读取 .pilot/e2e 目录之外的文件: " + raw));
        Checks.isTrue(!Files.isSymbolicLink(candidate),
            () -> new WorkspaceViolationException("拒绝通过符号链接读取 E2E 契约: " + raw));
        Checks.isTrue(Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS),
            () -> new IllegalArgumentException("未找到 E2E 验收契约: " + raw));
        Path realFile = candidate.toRealPath();
        Checks.isTrue(realFile.startsWith(realE2eDir),
            () -> new WorkspaceViolationException("拒绝读取 .pilot/e2e 目录之外的文件: " + raw));
        Checks.isTrue(Files.size(realFile) <= MAX_FILE_READ_BYTES,
            () -> new IllegalArgumentException("E2E 契约文件过大: " + raw));
        return E2eAcceptanceSpec.parse(Files.readString(realFile, StandardCharsets.UTF_8));
    }

    private static void assertSafeOptionalWorkspaceDir(Path realRoot, Path dir, String label) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Checks.isTrue(!Files.isSymbolicLink(dir) && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
            && dir.toRealPath().startsWith(realRoot), () -> new WorkspaceViolationException(label + " 目录越界或为符号链接"));
    }

    /** 列举工作区 {@code .pilot/e2e/} 下的所有契约相对路径。 */
    public static List<String> listSpecs(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of();
        }
        try {
            Path root = workspace.toAbsolutePath().normalize().toRealPath();
            Path e2eDir = root.resolve(".pilot").resolve("e2e");
            if (!Files.isDirectory(e2eDir) || Files.isSymbolicLink(e2eDir) || !e2eDir.toRealPath().startsWith(root)) {
                return List.of();
            }
            try (Stream<Path> entries = Files.list(e2eDir)) {
                return entries.filter(Files::isRegularFile).filter(p -> !Files.isSymbolicLink(p))
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json")).sorted()
                    .map(p -> root.relativize(p).toString().replace('\\', '/')).toList();
            }
        } catch (IOException e) {
            LOG.debug("列举 .pilot/e2e 契约失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 严格校验 URI 仅限本机回环（{@code 127.0.0.1} / {@code localhost} / {@code ::1}）且防 DNS 重绑定 SSRF。 */
    public static URI validateLoopbackUri(String rawUrl) {
        return E2eLoopbackHttp.validateLoopbackUri(rawUrl);
    }

    static JsonNode evaluateJsonPath(JsonNode root, String rawPath) {
        return E2eJsonPath.evaluate(root, rawPath);
    }

    static E2eSpecReport.ScenarioResult failResult(String id, String name, E2eAcceptanceSpec.ScenarioType type,
        long durationMs, List<String> failures, String detail) {
        String sig = Sha256.hex(id + "\n" + String.join("\n", failures)).substring(0, 12);
        return new E2eSpecReport.ScenarioResult(id, name, type, E2eSpecReport.Status.FAIL, durationMs, sig, failures,
            detail);
    }

    private E2eSpecReport.ScenarioResult runScenario(ScenarioContext ctx, E2eAcceptanceSpec.Scenario scenario,
        ScenarioMeta meta) {
        try {
            return switch (scenario.type()) {
                case HTTP -> executeHttp(ctx, scenario.http(), meta);
                case COMMAND -> executeCommand(ctx, scenario.command(), meta);
                case FILE_PERSISTENCE -> executeFilePersistence(ctx, scenario.filePersistence(), meta);
                case BROWSER_ASSERTION -> executeBrowserAssertion(ctx, scenario.browserAssertion(), meta);
            };
        } catch (RuntimeException e) {
            String msg =
                e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            return failResult(meta.id(), meta.name(), scenario.type(), elapsedMillis(meta.startNanos()), List.of(msg),
                e.getClass().getSimpleName());
        }
    }

    private E2eSpecReport.ScenarioResult executeHttp(ScenarioContext ctx, E2eAcceptanceSpec.HttpCheck rawCheck,
        ScenarioMeta meta) {
        E2eAcceptanceSpec.HttpCheck check = E2eTemplateVars.interpolateHttp(rawCheck, ctx.vars());
        try (E2eJsonPath.TextCapture bodyCapture = E2eJsonPath.captureSubject("响应体")) {
            E2eSpecReport.ScenarioResult result =
                E2eLoopbackHttp.execute(meta.id(), meta.name(), check, meta.timeout(), meta.startNanos(), nanosSource);
            if (result.status() != E2eSpecReport.Status.PASS || check.extractJsonPath().isEmpty()) {
                return result;
            }
            List<String> failures = new ArrayList<>();
            List<String> extracted = E2eTemplateVars.extractJsonPaths(bodyCapture.capturedText(),
                check.extractJsonPath(), "响应 JSON", ctx.vars(), failures);
            long durationMs = elapsedMillis(meta.startNanos());
            if (!failures.isEmpty()) {
                return failResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.HTTP, durationMs, failures,
                    result.detail());
            }
            return new E2eSpecReport.ScenarioResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.HTTP,
                E2eSpecReport.Status.PASS, durationMs, "", List.of(),
                appendExtractedVarNames(result.detail(), extracted));
        }
    }

    private E2eSpecReport.ScenarioResult executeCommand(ScenarioContext ctx, E2eAcceptanceSpec.CommandCheck rawCheck,
        ScenarioMeta meta) {
        E2eAcceptanceSpec.CommandCheck check = E2eTemplateVars.interpolateCommand(rawCheck, ctx.vars());
        if (check.argv().isEmpty()) {
            return failResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.COMMAND,
                elapsedMillis(meta.startNanos()), List.of("command.argv 不能为空"), "empty_argv");
        }
        // 插值后必须复核禁止 shell/提权包装器及非法字符边界
        String argvError = validateCommandArgv(check.argv());
        if (argvError != null) {
            return failResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.COMMAND,
                elapsedMillis(meta.startNanos()), List.of(argvError), "disallowed_argv");
        }
        Path workDir = check.workingDir().isBlank() ? ctx.workspace() : ctx.pathValidator().resolve(check.workingDir());
        if (!Files.isDirectory(workDir)) {
            return failResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.COMMAND,
                elapsedMillis(meta.startNanos()), List.of("工作目录不存在: " + check.workingDir()), "missing_workdir");
        }
        CommandExecutionResult exec = commandExecutor.execute(workDir, check.argv(), meta.timeout());
        long durationMs = elapsedMillis(meta.startNanos());
        if (exec == null) {
            return failResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.COMMAND, durationMs,
                List.of("命令执行器未返回结果"), "null_exec");
        }
        List<String> failures = evaluateCommandAssertions(check, exec, meta.timeout());
        String combinedOutput = exec.stderr().isBlank() ? exec.stdout() : exec.stdout() + "\n" + exec.stderr();
        List<String> extracted = failures.isEmpty()
            ? E2eTemplateVars.extractRegexes(combinedOutput, check.extractRegex(), ctx.vars(), failures) : List.of();
        if (!failures.isEmpty()) {
            return failResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.COMMAND, durationMs, failures,
                "exit=" + exec.exitCode());
        }
        return new E2eSpecReport.ScenarioResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.COMMAND,
            E2eSpecReport.Status.PASS, durationMs, "", List.of(),
            appendExtractedVarNames("exit=" + exec.exitCode(), extracted));
    }

    private static List<String> evaluateCommandAssertions(E2eAcceptanceSpec.CommandCheck check,
        CommandExecutionResult exec, Duration timeout) {
        List<String> failures = new ArrayList<>();
        if (exec.timedOut()) {
            failures.add("命令执行超时（上限 " + timeout.toMillis() + "ms）");
        }
        if (!exec.error().isBlank()) {
            failures.add("命令执行异常: " + exec.error());
        }
        if (!exec.timedOut() && exec.error().isBlank() && exec.exitCode() != check.expectedExitCode()) {
            failures.add("期望退出码 " + check.expectedExitCode() + "，实际退出码 " + exec.exitCode());
        }
        String combinedOutput = exec.stderr().isBlank() ? exec.stdout() : exec.stdout() + "\n" + exec.stderr();
        E2eJsonPath.checkTextAssertions(combinedOutput, check.expectStdoutContains(), check.expectStdoutNotContains(),
            "命令输出", failures);
        return failures;
    }

    private E2eSpecReport.ScenarioResult executeFilePersistence(ScenarioContext ctx,
        E2eAcceptanceSpec.FilePersistenceCheck rawCheck, ScenarioMeta meta) {
        E2eAcceptanceSpec.FilePersistenceCheck check = E2eTemplateVars.interpolateFilePersistence(rawCheck, ctx.vars());
        if (check.path().isBlank()) {
            return failResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE,
                elapsedMillis(meta.startNanos()), List.of("filePersistence.path 不能为空"), "empty_path");
        }
        // 插值后必须通过 PathValidator 复核工作区路径边界
        Path target = ctx.pathValidator().resolve(check.path());
        boolean exists = Files.isRegularFile(target);
        List<String> failures = new ArrayList<>();
        if (check.expectedExists() && !exists) {
            failures.add("预期落盘文件不存在: " + check.path());
        } else if (!check.expectedExists() && exists) {
            failures.add("预期文件不应存在，但实际存在: " + check.path());
        } else if (!check.expectedExists() && !check.extractJsonPath().isEmpty()) {
            failures.add("expectExists=false 时不能配置 extractJsonPath");
        }
        List<String> extracted = List.of();
        if (exists && check.expectedExists() && hasFileContentOrExtraction(check)) {
            extracted = assertAndExtractFileContent(target, check, ctx.vars(), failures);
        }
        long durationMs = elapsedMillis(meta.startNanos());
        if (!failures.isEmpty()) {
            return failResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE, durationMs,
                failures, ctx.pathValidator().display(target));
        }
        String baseDetail = ctx.pathValidator().display(target) + (exists ? "（已落盘）" : "（确认不存在）");
        return new E2eSpecReport.ScenarioResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE,
            E2eSpecReport.Status.PASS, durationMs, "", List.of(), appendExtractedVarNames(baseDetail, extracted));
    }

    private static boolean hasFileContentOrExtraction(E2eAcceptanceSpec.FilePersistenceCheck check) {
        return !check.expectContains().isEmpty() || !check.expectNotContains().isEmpty()
            || !check.expectJsonPathExists().isEmpty() || !check.expectJsonPathEquals().isEmpty()
            || !check.extractJsonPath().isEmpty();
    }

    private static List<String> assertAndExtractFileContent(Path target, E2eAcceptanceSpec.FilePersistenceCheck check,
        Map<String, String> vars, List<String> failures) {
        try {
            long size = Files.size(target);
            if (size > MAX_FILE_READ_BYTES) {
                failures.add("目标文件超过校验大小上限（" + size + " bytes）");
                return List.of();
            }
            String content = Files.readString(target, StandardCharsets.UTF_8);
            E2eJsonPath.checkTextAssertions(content, check.expectContains(), check.expectNotContains(), "文件内容",
                failures);
            E2eJsonPath.checkJsonAssertions(content, check.expectJsonPathExists(), check.expectJsonPathEquals(),
                "文件 JSON", failures);
            if (failures.isEmpty() && !check.extractJsonPath().isEmpty()) {
                return E2eTemplateVars.extractJsonPaths(content, check.extractJsonPath(), "文件 JSON", vars, failures);
            }
            return List.of();
        } catch (IOException e) {
            failures.add("读取落盘文件失败: " + e.getMessage());
            return List.of();
        }
    }

    private E2eSpecReport.ScenarioResult executeBrowserAssertion(ScenarioContext ctx,
        E2eAcceptanceSpec.BrowserAssertionCheck rawCheck, ScenarioMeta meta) {
        E2eAcceptanceSpec.BrowserAssertionCheck check =
            E2eTemplateVars.interpolateBrowserAssertion(rawCheck, ctx.vars());
        // 插值后必须复核主 URL 与所有 navigate 动作的本机回环 SSRF 边界
        validateLoopbackUri(check.url());
        E2eAcceptanceSpec.validateBrowserActions(check.actions(), "browserAssertion.actions");
        for (E2eAcceptanceSpec.BrowserAction action : check.actions()) {
            if ("navigate".equals(action.action())) {
                validateLoopbackUri(action.url());
            }
        }

        BrowserAssertionResult result = browserExecutor.execute(check, meta.timeout());
        long durationMs = elapsedMillis(meta.startNanos());
        if (result == null || !result.available()) {
            String reason = result == null || result.detail().isBlank() ? "浏览器断言执行器不可用" : result.detail();
            return new E2eSpecReport.ScenarioResult(meta.id(), meta.name(),
                E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION, E2eSpecReport.Status.UNAVAILABLE, durationMs, "",
                List.of(), reason);
        }
        List<String> failures = evaluateBrowserAssertions(check, result);
        if (!failures.isEmpty()) {
            return failResult(meta.id(), meta.name(), E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION, durationMs,
                failures, result.detail());
        }
        return new E2eSpecReport.ScenarioResult(meta.id(), meta.name(),
            E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION, E2eSpecReport.Status.PASS, durationMs, "", List.of(),
            result.detail().isBlank() ? "浏览器运行态健康且断言通过" : result.detail());
    }

    private static List<String> evaluateBrowserAssertions(E2eAcceptanceSpec.BrowserAssertionCheck check,
        BrowserAssertionResult result) {
        List<String> failures = new ArrayList<>();
        if (!result.reachable()) {
            failures.add("页面不可达: " + check.url());
        }
        E2eJsonPath.checkTextAssertions(result.pageText(), check.expectVisibleText(), check.expectAbsentText(),
            "页面可见文本", failures);
        if (check.checkZeroConsoleErrors() && result.consoleErrors() > 0) {
            failures.add("存在控制台报错: consoleErrors=" + result.consoleErrors());
        }
        if (check.checkZeroPageErrors() && result.pageErrors() > 0) {
            failures.add("存在页面未捕获异常: pageErrors=" + result.pageErrors());
        }
        if (check.checkZeroFailedRequests() && result.failedRequests() > 0) {
            failures.add("存在失败网络请求: failedRequests=" + result.failedRequests());
        }
        if (check.checkLayoutPassed() && !result.layoutPassed()) {
            failures.add("页面布局巡检未通过（layoutPassed=false）");
        }
        if (check.checkReloadPersistence() && !result.reloadPersisted()) {
            failures.add("页面刷新后状态未保持（reloadPersisted=false）");
        }
        return failures;
    }

    private static String validateCommandArgv(List<String> argv) {
        if (argv == null || argv.isEmpty()) {
            return "argv 不能为空";
        }
        String first = argv.getFirst();
        if (first == null || first.isBlank() || first.indexOf('\0') >= 0 || first.indexOf('\n') >= 0
            || first.indexOf('\r') >= 0) {
            return "非法可执行文件名";
        }
        String leaf = normalizeExecutableLeaf(first);
        if (leaf.isEmpty()) {
            return "非法可执行文件名";
        }
        if (DISALLOWED_SHELL_BINARIES.contains(leaf)) {
            return "为防止 shell 注入，默认命令执行器禁止直接调用 shell/提权程序: " + leaf;
        }
        for (String arg : argv) {
            if (arg == null || arg.indexOf('\0') >= 0) {
                return "命令参数包含非法 NUL 字符";
            }
        }
        return null;
    }

    private static CommandExecutionResult defaultCommandExecutor(Path workingDir, List<String> argv, Duration timeout) {
        String argvError = validateCommandArgv(argv);
        if (argvError != null) {
            return new CommandExecutionResult(-1, "", "", false, argvError);
        }
        ProcessBuilder builder = new ProcessBuilder(argv).directory(workingDir.toFile());
        try {
            ProcessSupport.CapturedOutput captured =
                ProcessSupport.captureUtf8(builder, timeout, MAX_COMMAND_OUTPUT_BYTES);
            return new CommandExecutionResult(captured.exitCode(), captured.output(), "", false, "");
        } catch (TimeoutException e) {
            return new CommandExecutionResult(-1, "", "", true, "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandExecutionResult(-1, "", "", false, "命令执行被中断");
        } catch (IOException e) {
            return new CommandExecutionResult(-1, "", "", false, e.getMessage());
        }
    }

    private static String normalizeExecutableLeaf(String rawExecutable) {
        Path fileName = Path.of(rawExecutable.replace('\\', '/')).getFileName();
        if (fileName == null) {
            return "";
        }
        String leaf = fileName.toString().strip().toLowerCase(Locale.ROOT);
        while (leaf.endsWith(".") || leaf.endsWith(" ")) {
            leaf = leaf.substring(0, leaf.length() - 1);
        }
        return leaf;
    }

    private static String appendExtractedVarNames(String detail, List<String> extracted) {
        if (extracted == null || extracted.isEmpty()) {
            return detail;
        }
        String suffix = "提取变量: " + String.join(", ", extracted);
        return detail == null || detail.isBlank() ? suffix : detail + "（" + suffix + "）";
    }

    private static BrowserAssertionResult defaultBrowserExecutor(E2eAcceptanceSpec.BrowserAssertionCheck check,
        Duration timeout) {
        return BrowserAssertionResult.unavailable("浏览器断言执行器未注入（BrowserTool 不可用）");
    }

    private long elapsedMillis(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nanosSource.getAsLong() - startNanos));
    }
}
