package com.pilot.core.verify;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.workspace.PathValidator;
import lombok.Getter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * E2E 四类场景执行与断言协作类：覆盖 HTTP、受限命令、文件落盘与多步浏览器交互断言，并在插值后复核所有安全边界
 */
final class E2eScenarioExecutors {

    private static final int MAX_COMMAND_OUTPUT_BYTES = 512 * 1024; // 受限命令输出捕获字节上限
    private static final Set<String> DISALLOWED_SHELL_BINARIES = Set.of(
            "sh", "bash", "zsh", "dash", "fish", "csh", "tcsh", "ksh",
            "cmd", "cmd.exe", "cmd.com", "powershell", "powershell.exe", "pwsh", "pwsh.exe",
            "env", "env.exe", "sudo", "su", "doas", "pkexec"); // 禁止直接调用的 shell 与提权包装程序

    /**
     * 单次套件执行共享的工作区与变量上下文
     */
    @Getter
    static class ScenarioContext {

        private final Path workspace; // 规范化后的工作区根目录
        private final PathValidator pathValidator; // 工作区路径边界校验器
        private final Map<String, String> vars; // 跨步骤可变模板变量上下文

        ScenarioContext(Path workspace, PathValidator pathValidator, Map<String, String> vars) {
            this.workspace = workspace;
            this.pathValidator = pathValidator;
            this.vars = vars;
        }
    }

    /**
     * 单条场景执行元信息与超时计时起点
     */
    @Getter
    static class ScenarioMeta {

        private final String id; // 生效场景 ID
        private final String name; // 生效场景名称
        private final Duration timeout; // 单步剩余超时预算
        private final long startNanos; // 场景开始时的单调纳秒时间戳

        ScenarioMeta(String id, String name, Duration timeout, long startNanos) {
            this.id = id;
            this.name = name;
            this.timeout = timeout;
            this.startNanos = startNanos;
        }
    }

    private E2eScenarioExecutors() {
    }

    static E2eSpecReport.ScenarioResult executeHttp(ScenarioContext ctx, E2eAcceptanceSpec.HttpCheck rawCheck,
                                                    ScenarioMeta meta, LongSupplier nanosSource) {
        E2eAcceptanceSpec.HttpCheck check = E2eTemplateVars.interpolateHttp(rawCheck, ctx.getVars());
        try (E2eJsonPath.TextCapture bodyCapture = E2eJsonPath.captureSubject("响应体")) {
            E2eSpecReport.ScenarioResult result = E2eLoopbackHttp.execute(
                    meta.getId(), meta.getName(), check, meta.getTimeout(), meta.getStartNanos(), nanosSource);
            if (result.status() != E2eSpecReport.Status.PASS || check.extractJsonPath().isEmpty()) {
                return result;
            }
            List<String> failures = new ArrayList<>();
            List<String> extracted = E2eTemplateVars.extractJsonPaths(
                    bodyCapture.capturedText(), check.extractJsonPath(), "响应 JSON", ctx.getVars(), failures);
            long durationMs = elapsedMillis(meta.getStartNanos(), nanosSource);
            if (!failures.isEmpty()) {
                return E2eSpecRunner.failResult(
                        meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.HTTP, durationMs, failures,
                        result.detail());
            }
            return new E2eSpecReport.ScenarioResult(
                    meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.HTTP, E2eSpecReport.Status.PASS,
                    durationMs, "", List.of(), appendExtractedVarNames(result.detail(), extracted));
        }
    }

    static E2eSpecReport.ScenarioResult executeCommand(ScenarioContext ctx, E2eAcceptanceSpec.CommandCheck rawCheck,
                                                       ScenarioMeta meta, E2eSpecRunner.CommandExecutor commandExecutor,
                                                       LongSupplier nanosSource) {
        E2eAcceptanceSpec.CommandCheck check = E2eTemplateVars.interpolateCommand(rawCheck, ctx.getVars());
        if (check.argv().isEmpty()) {
            return E2eSpecRunner.failResult(
                    meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.COMMAND,
                    elapsedMillis(meta.getStartNanos(), nanosSource), List.of("command.argv 不能为空"), "empty_argv");
        }

        // 插值后必须复核禁止 shell/提权包装器及非法字符边界
        String argvError = validateCommandArgv(check.argv());
        if (argvError != null) {
            return E2eSpecRunner.failResult(
                    meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.COMMAND,
                    elapsedMillis(meta.getStartNanos(), nanosSource), List.of(argvError), "disallowed_argv");
        }

        Path workDir = check.workingDir().isBlank()
                ? ctx.getWorkspace()
                : ctx.getPathValidator().resolve(check.workingDir());
        if (!Files.isDirectory(workDir)) {
            return E2eSpecRunner.failResult(
                    meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.COMMAND,
                    elapsedMillis(meta.getStartNanos(), nanosSource),
                    List.of("工作目录不存在: " + check.workingDir()), "missing_workdir");
        }

        // 执行受限命令并校验退出码、输出文本与正则提取规则
        E2eSpecRunner.CommandExecutionResult exec = commandExecutor.execute(workDir, check.argv(), meta.getTimeout());
        long durationMs = elapsedMillis(meta.getStartNanos(), nanosSource);
        if (exec == null) {
            return E2eSpecRunner.failResult(
                    meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.COMMAND, durationMs,
                    List.of("命令执行器未返回结果"), "null_exec");
        }

        List<String> failures = evaluateCommandAssertions(check, exec, meta.getTimeout());
        String combinedOutput = exec.stderr().isBlank() ? exec.stdout() : exec.stdout() + "\n" + exec.stderr();
        List<String> extracted = failures.isEmpty()
                ? E2eTemplateVars.extractRegexes(combinedOutput, check.extractRegex(), ctx.getVars(), failures)
                : List.of();
        if (!failures.isEmpty()) {
            return E2eSpecRunner.failResult(
                    meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.COMMAND, durationMs, failures,
                    "exit=" + exec.exitCode());
        }
        return new E2eSpecReport.ScenarioResult(
                meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.COMMAND, E2eSpecReport.Status.PASS,
                durationMs, "", List.of(), appendExtractedVarNames("exit=" + exec.exitCode(), extracted));
    }

    static E2eSpecReport.ScenarioResult executeFilePersistence(ScenarioContext ctx,
                                                               E2eAcceptanceSpec.FilePersistenceCheck rawCheck,
                                                               ScenarioMeta meta, LongSupplier nanosSource) {
        E2eAcceptanceSpec.FilePersistenceCheck check =
                E2eTemplateVars.interpolateFilePersistence(rawCheck, ctx.getVars());
        if (check.path().isBlank()) {
            return E2eSpecRunner.failResult(
                    meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE,
                    elapsedMillis(meta.getStartNanos(), nanosSource),
                    List.of("filePersistence.path 不能为空"), "empty_path");
        }

        // 插值后必须通过 PathValidator 复核工作区路径边界
        Path target = ctx.getPathValidator().resolve(check.path());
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
            extracted = assertAndExtractFileContent(target, check, ctx.getVars(), failures);
        }
        long durationMs = elapsedMillis(meta.getStartNanos(), nanosSource);
        if (!failures.isEmpty()) {
            return E2eSpecRunner.failResult(
                    meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE, durationMs,
                    failures, ctx.getPathValidator().display(target));
        }

        String baseDetail = ctx.getPathValidator().display(target) + (exists ? "（已落盘）" : "（确认不存在）");
        return new E2eSpecReport.ScenarioResult(
                meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE,
                E2eSpecReport.Status.PASS, durationMs, "", List.of(), appendExtractedVarNames(baseDetail, extracted));
    }

    static E2eSpecReport.ScenarioResult executeBrowserAssertion(ScenarioContext ctx,
                                                                E2eAcceptanceSpec.BrowserAssertionCheck rawCheck,
                                                                ScenarioMeta meta,
                                                                E2eSpecRunner.BrowserAssertionExecutor browserExecutor,
                                                                LongSupplier nanosSource) {
        E2eAcceptanceSpec.BrowserAssertionCheck check =
                E2eTemplateVars.interpolateBrowserAssertion(rawCheck, ctx.getVars());

        // 插值后必须复核主 URL 与所有 navigate 动作的本机回环 SSRF 边界
        E2eLoopbackHttp.validateLoopbackUri(check.url());
        E2eAcceptanceSpec.validateBrowserActions(check.actions(), "browserAssertion.actions");
        for (E2eAcceptanceSpec.BrowserAction action : check.actions()) {
            if ("navigate".equals(action.action())) {
                E2eLoopbackHttp.validateLoopbackUri(action.url());
            }
        }

        E2eSpecRunner.BrowserAssertionResult result = browserExecutor.execute(check, meta.getTimeout());
        long durationMs = elapsedMillis(meta.getStartNanos(), nanosSource);
        if (result == null || !result.available()) {
            String reason = result == null || result.detail().isBlank() ? "浏览器断言执行器不可用" : result.detail();
            return new E2eSpecReport.ScenarioResult(
                    meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION,
                    E2eSpecReport.Status.UNAVAILABLE, durationMs, "", List.of(), reason);
        }

        List<String> failures = evaluateBrowserAssertions(check, result);
        if (!failures.isEmpty()) {
            return E2eSpecRunner.failResult(
                    meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION, durationMs,
                    failures, result.detail());
        }
        return new E2eSpecReport.ScenarioResult(
                meta.getId(), meta.getName(), E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION,
                E2eSpecReport.Status.PASS, durationMs, "", List.of(),
                result.detail().isBlank() ? "浏览器运行态健康且断言通过" : result.detail());
    }

    static E2eSpecRunner.CommandExecutionResult defaultCommandExecutor(Path workingDir, List<String> argv,
                                                                       Duration timeout) {
        String argvError = validateCommandArgv(argv);
        if (argvError != null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, argvError);
        }
        ProcessBuilder builder = new ProcessBuilder(argv).directory(workingDir.toFile());
        try {
            ProcessSupport.CapturedOutput captured =
                    ProcessSupport.captureUtf8(builder, timeout, MAX_COMMAND_OUTPUT_BYTES);
            return new E2eSpecRunner.CommandExecutionResult(captured.exitCode(), captured.output(), "", false, "");
        } catch (TimeoutException e) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", true, "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, "命令执行被中断");
        } catch (IOException e) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, e.getMessage());
        }
    }

    static E2eSpecRunner.BrowserAssertionResult defaultBrowserExecutor(E2eAcceptanceSpec.BrowserAssertionCheck check,
                                                                       Duration timeout) {
        return E2eSpecRunner.BrowserAssertionResult.unavailable("浏览器断言执行器未注入（BrowserTool 不可用）");
    }

    static long elapsedMillis(long startNanos, LongSupplier nanosSource) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nanosSource.getAsLong() - startNanos));
    }

    private static List<String> evaluateCommandAssertions(E2eAcceptanceSpec.CommandCheck check,
                                                          E2eSpecRunner.CommandExecutionResult exec, Duration timeout) {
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
        E2eJsonPath.checkTextAssertions(
                combinedOutput, check.expectStdoutContains(), check.expectStdoutNotContains(), "命令输出", failures);
        return failures;
    }

    private static boolean hasFileContentOrExtraction(E2eAcceptanceSpec.FilePersistenceCheck check) {
        return !check.expectContains().isEmpty()
                || !check.expectNotContains().isEmpty()
                || !check.expectJsonPathExists().isEmpty()
                || !check.expectJsonPathEquals().isEmpty()
                || !check.extractJsonPath().isEmpty();
    }

    private static List<String> assertAndExtractFileContent(Path target, E2eAcceptanceSpec.FilePersistenceCheck check,
                                                            Map<String, String> vars, List<String> failures) {
        try {
            long size = Files.size(target);
            if (size > E2eSpecStorage.MAX_FILE_READ_BYTES) {
                failures.add("目标文件超过校验大小上限（" + size + " bytes）");
                return List.of();
            }
            String content = Files.readString(target, StandardCharsets.UTF_8);
            E2eJsonPath.checkTextAssertions(content, check.expectContains(), check.expectNotContains(), "文件内容", failures);
            E2eJsonPath.checkJsonAssertions(
                    content, check.expectJsonPathExists(), check.expectJsonPathEquals(), "文件 JSON", failures);
            if (failures.isEmpty() && !check.extractJsonPath().isEmpty()) {
                return E2eTemplateVars.extractJsonPaths(content, check.extractJsonPath(), "文件 JSON", vars, failures);
            }
            return List.of();
        } catch (IOException e) {
            failures.add("读取落盘文件失败: " + e.getMessage());
            return List.of();
        }
    }

    private static List<String> evaluateBrowserAssertions(E2eAcceptanceSpec.BrowserAssertionCheck check,
                                                          E2eSpecRunner.BrowserAssertionResult result) {
        List<String> failures = new ArrayList<>();
        if (!result.reachable()) {
            failures.add("页面不可达: " + check.url());
        }
        E2eJsonPath.checkTextAssertions(
                result.pageText(), check.expectVisibleText(), check.expectAbsentText(), "页面可见文本", failures);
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
        if (first == null || first.isBlank() || first.indexOf('\0') >= 0
                || first.indexOf('\n') >= 0 || first.indexOf('\r') >= 0) {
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
}
