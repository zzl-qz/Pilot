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

        /** 构造单次套件执行的共享上下文 */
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

        /** 构造单条场景的元信息与计时起点 */
        ScenarioMeta(String id, String name, Duration timeout, long startNanos) {
            this.id = id;
            this.name = name;
            this.timeout = timeout;
            this.startNanos = startNanos;
        }
    }

    private E2eScenarioExecutors() {
    }

    /** 执行 HTTP 场景：先变量插值再发回环请求，通过且配了 extractJsonPath 时从旁路捕获的响应体提取变量 */
    static E2eSpecReport.ScenarioResult executeHttp(ScenarioContext ctx, E2eAcceptanceSpec.HttpCheck rawCheck,
                                                    ScenarioMeta meta, LongSupplier nanosSource) {
        // 1. 插值后开启响应体旁路捕获，避免提取 JSONPath 变量时再重复请求一遍
        E2eAcceptanceSpec.HttpCheck check = E2eTemplateVars.interpolateHttp(rawCheck, ctx.getVars());
        try (E2eJsonPath.TextCapture bodyCapture = E2eJsonPath.captureSubject("响应体")) {
            E2eSpecReport.ScenarioResult result = E2eLoopbackHttp.execute(
                    meta.getId(), meta.getName(), check, meta.getTimeout(), meta.getStartNanos(), nanosSource);
            if (result.status() != E2eSpecReport.Status.PASS || check.extractJsonPath().isEmpty()) {
                return result;
            }

            // 2. 只有断言全部通过后才提取变量写入上下文，提取失败同样把本场景判为 FAIL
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

    /** 执行受限命令场景：插值后复核禁用 shell 与工作目录边界，再校验退出码、输出文本和正则提取 */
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

    /** 执行文件落盘场景：插值后走 PathValidator 复核工作区边界，依次检查存在性、内容断言与变量提取 */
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

    /** 执行浏览器断言场景：插值后复核主 URL 与所有 navigate 动作的回环边界，执行器不可用时优雅降级 UNAVAILABLE */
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

    /** 默认受限命令执行器：先过 argv 安全复核，再用 ProcessBuilder 直跑并按字节上限截断捕获输出 */
    static E2eSpecRunner.CommandExecutionResult defaultCommandExecutor(Path workingDir, List<String> argv,
                                                                       Duration timeout) {
        // 先二次拦截 shell/提权程序与 NUL 字符，防止绕过上层直接调用默认执行器
        String argvError = validateCommandArgv(argv);
        if (argvError != null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, argvError);
        }

        // 直启子进程并带硬超时和输出上限捕获；中断时第一时间恢复线程中断位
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

    /** 默认浏览器执行器占位实现：未注入 BrowserTool 时直接返回 UNAVAILABLE */
    static E2eSpecRunner.BrowserAssertionResult defaultBrowserExecutor(E2eAcceptanceSpec.BrowserAssertionCheck check,
                                                                       Duration timeout) {
        return E2eSpecRunner.BrowserAssertionResult.unavailable("浏览器断言执行器未注入（BrowserTool 不可用）");
    }

    /** 按单调纳秒时钟计算非负已耗时毫秒数 */
    static long elapsedMillis(long startNanos, LongSupplier nanosSource) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nanosSource.getAsLong() - startNanos));
    }

    /** 校验命令超时、执行异常、退出码以及 stdout+stderr 合并文本断言 */
    private static List<String> evaluateCommandAssertions(E2eAcceptanceSpec.CommandCheck check,
                                                          E2eSpecRunner.CommandExecutionResult exec, Duration timeout) {
        // 先检查超时、底层执行异常和退出码（超时或异常时不再叠加报退出码 -1 噪声）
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

        // 把 stdout 与 stderr 拼一起跑必含/禁含文本断言
        String combinedOutput = exec.stderr().isBlank() ? exec.stdout() : exec.stdout() + "\n" + exec.stderr();
        E2eJsonPath.checkTextAssertions(
                combinedOutput, check.expectStdoutContains(), check.expectStdoutNotContains(), "命令输出", failures);
        return failures;
    }

    /** 判断文件落盘场景是否配置了任何正文断言或变量提取（全空时只需验证文件存在即可，省掉读盘） */
    private static boolean hasFileContentOrExtraction(E2eAcceptanceSpec.FilePersistenceCheck check) {
        return !check.expectContains().isEmpty()
                || !check.expectNotContains().isEmpty()
                || !check.expectJsonPathExists().isEmpty()
                || !check.expectJsonPathEquals().isEmpty()
                || !check.extractJsonPath().isEmpty();
    }

    /** 在大小上限内读取落盘文件，依次执行文本断言、JSON 路径断言，全通过后再提取变量 */
    private static List<String> assertAndExtractFileContent(Path target, E2eAcceptanceSpec.FilePersistenceCheck check,
                                                            Map<String, String> vars, List<String> failures) {
        try {
            // 先查文件大小防止误读大二进制或超大日志撑爆内存
            long size = Files.size(target);
            if (size > E2eSpecStorage.MAX_FILE_READ_BYTES) {
                failures.add("目标文件超过校验大小上限（" + size + " bytes）");
                return List.of();
            }

            // 跑完文本和 JSONPath 断言，零失败时才执行跨步骤变量提取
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

    /** 逐项核对浏览器可达性、页面文本、控制台/页面/网络零错误、布局巡检与刷新持久化 */
    private static List<String> evaluateBrowserAssertions(E2eAcceptanceSpec.BrowserAssertionCheck check,
                                                          E2eSpecRunner.BrowserAssertionResult result) {
        // 1. 先查页面是否可达，再比对期望出现/不应出现的可见文本
        List<String> failures = new ArrayList<>();
        if (!result.reachable()) {
            failures.add("页面不可达: " + check.url());
        }
        E2eJsonPath.checkTextAssertions(
                result.pageText(), check.expectVisibleText(), check.expectAbsentText(), "页面可见文本", failures);

        // 2. 按契约开关逐项校验运行态零报错、布局和刷新持久化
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

    /** 校验命令 argv 安全边界：禁空参数、禁换行/NUL 字符、禁直接拉起 shell 或提权包装器 */
    private static String validateCommandArgv(List<String> argv) {
        // 1. 校验可执行程序名非空且不含换行/NUL 注入字符
        if (argv == null || argv.isEmpty()) {
            return "argv 不能为空";
        }
        String first = argv.getFirst();
        if (first == null || first.isBlank() || first.indexOf('\0') >= 0
                || first.indexOf('\n') >= 0 || first.indexOf('\r') >= 0) {
            return "非法可执行文件名";
        }

        // 2. 剥离路径和尾部空格/点号后查黑名单，挡掉 bash/cmd/powershell/sudo 等间接注入入口
        String leaf = normalizeExecutableLeaf(first);
        if (leaf.isEmpty()) {
            return "非法可执行文件名";
        }
        if (DISALLOWED_SHELL_BINARIES.contains(leaf)) {
            return "为防止 shell 注入，默认命令执行器禁止直接调用 shell/提权程序: " + leaf;
        }

        // 3. 逐个参数挡掉 null 和 NUL 字节
        for (String arg : argv) {
            if (arg == null || arg.indexOf('\0') >= 0) {
                return "命令参数包含非法 NUL 字符";
            }
        }
        return null;
    }

    /** 抽出可执行文件的小写裸名，并剥掉 Windows 路径尾部可能用来绕过黑名单的点号和空格 */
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

    /** 把本步骤成功提取到的变量名追加到场景详情末尾，方便在报告里一眼看清数据流 */
    private static String appendExtractedVarNames(String detail, List<String> extracted) {
        if (extracted == null || extracted.isEmpty()) {
            return detail;
        }
        String suffix = "提取变量: " + String.join(", ", extracted);
        return detail == null || detail.isBlank() ? suffix : detail + "（" + suffix + "）";
    }
}
