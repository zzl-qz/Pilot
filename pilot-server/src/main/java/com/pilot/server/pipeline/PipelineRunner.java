package com.pilot.server.pipeline;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.util.HostOs;
import com.pilot.core.verify.VerificationFailureExtractor;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.work.products.WalkthroughService;
import com.pilot.server.work.products.WorkProductService;
import com.pilot.server.workspace.ChangeService;

import lombok.extern.slf4j.Slf4j;

/**
 * 多 Agent 审查与先测后修流水线执行引擎。
 *
 * <p>核心能力：
 * <ul>
 *   <li>{@code per_file_review}：为每个改动文件并行派发独立的只读 {@code reviewer} 子代理，汇总高信噪比结论；</li>
 *   <li>{@code test_then_fix}：运行验证命令 → 提取结构化编译/测试错误 → 派发修复子代理 → 重跑验证，带重试上限与同错停滞保护；</li>
 *   <li>{@code walkthrough}：自动生成结构化走查文档产物。</li>
 * </ul>
 */
@Service
@Slf4j
public class PipelineRunner {
    private static final int MAX_PARALLEL_REVIEWERS = 4;
    private static final int MAX_FILES_PER_REVIEW = 12;
    private static final int COMMAND_TIMEOUT_SECONDS = 180;
    private static final long CANCEL_POLL_MILLIS = 150L;

    private static final Pattern BLOCKING_SEVERITY =
        Pattern.compile("(?i)(?:^|[\\s\\-*#\\[\\(|`>：:/])(P0|CRITICAL|BLOCKER)(?=$|[\\]\\)|:`：\\s,;，。/])");
    private static final Pattern NEGATION_BEFORE_SEVERITY =
        Pattern.compile("(?i)(?:(?:未发现|未见|无发现|没有发现|不存在|无任何|未检出)[^:：。；;!！\\[]{0,40}"
            + "|(?:无|没有|\\bno\\b|\\bzero\\b|\\b0\\b)(?:\\s|[/、,，或与和]|or|and|p[0-2]|critical|blocker){0,40})$");
    private static final Pattern ZERO_AFTER_SEVERITY = Pattern
        .compile("(?i)^[\\]\\)|*`]*\\s*(?:数量|count|缺陷|问题|issues?|findings?)?\\s*[:：=]?\\s*(?:0|none|n/?a|无|暂无|没有)"
            + "\\s*(?:个|项|处|条|issues?|findings?)?\\s*[.。;；]*$");

    private record HazardRule(Pattern pattern, String reason) {
        private static HazardRule of(String regex, String reason) {
            return new HazardRule(Pattern.compile(regex), reason);
        }
    }

    private static final List<HazardRule> COMMAND_HAZARDS = List.of(
        HazardRule.of("(?i)(?:^|[;&|`$(\\s'\"])(?:/[^\\s'\";&|]*/)?(?:sudo|doas|pkexec|runas)(?=$|[\\s;&|'\"])"
            + "|(?:^|[;&|`$(])\\s*(?:/[^\\s'\";&|]*/)?su(?=$|[\\s;&|'\"])", "禁止执行提权命令（sudo/su/doas/pkexec/runas）"),
        HazardRule.of(
            "(?i)\\b(?:rm|rmdir|del|erase|unlink|rd|remove-item|ri)\\b[^;&|]*(?:\\s|/)(?:/[^\\s'\";&|]*|"
                + "~(?:[/\\\\][^\\s'\";&|]*|\\s|$|[\"'])|\\$\\{?home\\}?|\\$env:(?:home|userprofile)|%(?:userprofile|"
                + "systemdrive|systemroot)%|[a-z]:[/\\\\][^\\s'\";&|]*|\\.\\.(?:[/\\\\][^\\s'\";&|]*|\\s|$|[\"'])|"
                + "\\.(?:[/\\\\])?(?:\\s|$|[\"']))|(?:shutil\\.rmtree|os\\.remove|os\\.unlink|pathlib\\.path\\([^)]*\\)"
                + "\\.(?:unlink|rmdir)|(?:fs|require\\s*\\([^)]*fs[^)]*\\))\\.(?:rm|rmdir|unlink)(?:sync)?|fileutils\\."
                + "rm_rf?)\\s*\\(\\s*(?:r?['\"](?:/|\\\\|~|[a-z]:[/\\\\]|\\.\\.)|os\\.path\\.expanduser|os\\.environ)",
            "禁止执行删除根目录、家目录、工作区根或越界路径的破坏性删除命令"),
        HazardRule.of(
            "(?i)(?:^|[;&|`$(])\\s*(?:/[^\\s'\";&|]*/)?(?:mkfs(?:\\.[a-z0-9]+)?|fdisk|parted|diskpart|"
                + "shutdown|reboot|halt|poweroff)(?=$|[\\s;&|'\"])|\\bdd\\b[^;&|]*\\bof=/dev/|:\\(\\)\\s*\\{",
            "禁止执行磁盘格式化、底层设备写入、关机重启或资源耗尽命令"),
        HazardRule.of(
            "(?i)\\b(?:curl|wget|iwr|irm|invoke-webrequest|invoke-restmethod)\\b[^\\n]*\\|\\s*"
                + "(?:/[^\\s]*/)?(?:sh|bash|zsh|dash|fish|pwsh|powershell|iex|invoke-expression|python3?|node)\\b",
            "禁止通过 curl/wget 管道直接执行远程脚本"),
        HazardRule.of(
            "(?i)(?:^|[;&|`$(])\\s*(?:/[^\\s'\";&|]*/)?(?:kill|pkill|killall|taskkill|stop-process)"
                + "(?=$|[\\s;&|'\"])|\\b(?:os\\.kill(?:pg)?|process\\.kill)\\b",
            "禁止从流水线命令中终止宿主进程（kill/pkill/taskkill）"),
        HazardRule.of("(?i)\\bfind\\b[^;&|]*\\s-(?:exec|execdir|ok|okdir|delete)\\b", "禁止使用 find -exec/-delete"),
        HazardRule.of("(?i)(?:^|[;&|\\s])(?:LD_PRELOAD|LD_LIBRARY_PATH|DYLD_[A-Z0-9_]+|BASH_ENV|ENV|ZDOTDIR|IFS|"
            + "SHELLOPTS|JAVA_TOOL_OPTIONS|_JAVA_OPTIONS|JDK_JAVA_OPTIONS|NODE_OPTIONS|PYTHONSTARTUP|GIT_SSH_COMMAND|"
            + "GIT_CONFIG_[A-Z0-9_]+|PILOT_[A-Z0-9_]+)=", "禁止覆盖高危运行环境变量"),
        HazardRule.of("(?i)\\bgit\\b[^;&|]*\\bpush\\b[^;&|]*(?:--force(?:-with-lease|-if-includes)?|--mirror|--delete|"
            + "\\s-[a-z]*f\\b)", "禁止在自动化流水线中执行 git 强制推送或远端删除"),
        HazardRule.of("(?i)\\b(?:npm|pnpm|yarn|bun|cargo|composer|uv|pip3?)\\b[^;&|]*\\bpublish\\b",
            "禁止自动化发布包（publish）"),
        HazardRule.of("(?i)(?:\\b(?:env|printenv)\\b|\\.env\\b|id_rsa|id_ed25519|\\.aws/credentials|\\.kube/config)"
            + "[^\\n]*\\b(?:curl|wget|nc|ncat|socat|scp|rsync|ssh)\\b", "检测到疑似外发环境变量或敏感密钥文件的网络命令"));
    private static final Set<String> SAFE_INSPECTION_HEADS = Set.of("git", "ls", "stat");

    @FunctionalInterface
    public interface SubagentDispatcher {
        String dispatch(String role, String name, String task, boolean writeMode);
    }

    @FunctionalInterface
    public interface CommandExecutor {
        CommandOutcome run(Path workspace, String command);
    }

    public record CommandOutcome(int exitCode, String output) {
    }

    public record StepOutcome(String stepId, String kind, boolean passed, int attempts, String summary) {
    }

    public record PipelineReport(String name, boolean passed, List<StepOutcome> steps, String summary) {
    }

    private record FileReviewResult(String rendered, boolean blocking, boolean error) {
    }

    private final ChangeService changes;
    private WalkthroughService walkthroughs;
    private CommandExecutor commandExecutor = PipelineRunner::runLocalCommand;

    public PipelineRunner(ChangeService changes) {
        this.changes = changes;
    }

    @Autowired(required = false)
    public void setWalkthroughs(WalkthroughService walkthroughs) {
        this.walkthroughs = walkthroughs;
    }

    /** 供单测注入模拟命令执行器，避免依赖外部真实构建工具。 */
    void setCommandExecutorForTest(CommandExecutor executor) {
        this.commandExecutor = Checks.isNotNull(executor, () -> new IllegalArgumentException("executor 不能为空"));
    }

    public record ExecutionRequest(PipelineDefinition definition, String sessionId, String runId, Path workspace,
        List<String> explicitFiles, String overrideCommand, Integer overrideRetries, SubagentDispatcher dispatcher) {
    }

    public PipelineReport execute(ExecutionRequest request) {
        PipelineDefinition definition = request.definition();
        List<StepOutcome> outcomes = new ArrayList<>();
        boolean allPassed = true;
        for (PipelineDefinition.Step step : definition.steps()) {
            StepOutcome outcome = switch (step.kind()) {
                case PipelineDefinition.KIND_PER_FILE_REVIEW ->
                    runPerFileReview(step, request.workspace(), request.explicitFiles(), request.dispatcher());
                case PipelineDefinition.KIND_TEST_THEN_FIX -> runTestThenFix(step, request.workspace(),
                    request.overrideCommand(), request.overrideRetries(), request.dispatcher());
                case PipelineDefinition.KIND_SUBAGENT -> runSubagentStep(step, request.dispatcher());
                case PipelineDefinition.KIND_COMMAND ->
                    runCommandStep(step, request.workspace(), request.overrideCommand());
                case PipelineDefinition.KIND_WALKTHROUGH ->
                    runWalkthroughStep(step, request.sessionId(), request.runId());
                default -> new StepOutcome(step.id(), step.kind(), false, 1, "不支持的步骤类型：" + step.kind());
            };
            outcomes.add(outcome);
            if (!outcome.passed()) {
                allPassed = false;
                break;
            }
        }
        String summary = formatReport(definition.name(), allPassed, outcomes);
        return new PipelineReport(definition.name(), allPassed, List.copyOf(outcomes), summary);
    }

    private StepOutcome runPerFileReview(PipelineDefinition.Step step, Path workspace, List<String> explicitFiles,
        SubagentDispatcher dispatcher) {
        List<String> files = resolveTargetFiles(workspace, explicitFiles);
        if (files.isEmpty()) {
            return new StepOutcome(step.id(), step.kind(), true, 1, "未发现待审查的改动文件，跳过逐文件审查。");
        }
        List<String> bounded = files.size() > MAX_FILES_PER_REVIEW ? files.subList(0, MAX_FILES_PER_REVIEW) : files;
        String role = step.role().isEmpty() ? "reviewer" : step.role();
        Semaphore slots = new Semaphore(MAX_PARALLEL_REVIEWERS);
        List<FileReviewResult> results = new ArrayList<>(bounded.size());
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<FileReviewResult>> futures = new ArrayList<>(bounded.size());
            for (String file : bounded) {
                futures.add(
                    CompletableFuture.supplyAsync(() -> reviewSingleFile(step, role, file, slots, dispatcher), pool));
            }
            for (CompletableFuture<FileReviewResult> future : futures) {
                results.add(future.join());
            }
        }
        List<String> findings = results.stream().map(FileReviewResult::rendered).toList();
        long blockingCount = results.stream().filter(FileReviewResult::blocking).count();
        long errorCount = results.stream().filter(FileReviewResult::error).count();
        boolean passed = blockingCount == 0 && errorCount == 0;
        String truncatedNote = files.size() > MAX_FILES_PER_REVIEW
            ? "\n（共 " + files.size() + " 个改动文件，本轮并行审查前 " + MAX_FILES_PER_REVIEW + " 个）" : "";
        String statusNote = passed ? "" : "\n（审查未通过：阻断级问题文件 " + blockingCount + " 个，审查异常文件 " + errorCount + " 个）";
        return new StepOutcome(step.id(), step.kind(), passed, 1, "已并行派出 " + bounded.size() + " 位只读审查者完成逐文件审查"
            + truncatedNote + statusNote + "：\n\n" + String.join("\n\n", findings));
    }

    private FileReviewResult reviewSingleFile(PipelineDefinition.Step step, String role, String file, Semaphore slots,
        SubagentDispatcher dispatcher) {
        boolean acquired = false;
        try {
            slots.acquire();
            acquired = true;
            String task = "请仅对变更文件 `" + file + "` 进行独立代码审查。\n要求："
                + (step.prompt().isEmpty() ? "指出 P0/P1/P2 缺陷与边界风险，无问题直接回复 PASS。" : step.prompt())
                + "\n只返回精炼结论（不超过 15 行），不要贴整文件源码。";
            String reply = dispatcher.dispatch(role, "review:" + shortName(file), task, false);
            if (isErrorReply(reply)) {
                String msg = reply == null || reply.isBlank() ? "ERROR: 审查子代理返回空响应" : trimReply(reply);
                return new FileReviewResult("### `" + file + "`\n" + msg, false, true);
            }
            boolean blocking = hasBlockingReviewFinding(reply);
            return new FileReviewResult("### `" + file + "`\n" + trimReply(reply), blocking, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new FileReviewResult("### `" + file + "`\n[已中断]", false, true);
        } catch (RuntimeException e) {
            log.warn("逐文件审查 {} 失败: {}", file, e.getMessage());
            return new FileReviewResult("### `" + file + "`\nERROR: " + e.getMessage(), false, true);
        } finally {
            if (acquired) {
                slots.release();
            }
        }
    }

    static boolean isErrorReply(String reply) {
        return reply == null || reply.isBlank() || reply.strip().regionMatches(true, 0, "ERROR:", 0, 6);
    }

    static boolean hasBlockingReviewFinding(String reply) {
        if (reply == null || reply.isBlank()) {
            return false;
        }
        for (String rawLine : reply.split("\\R")) {
            String line = rawLine.strip();
            Matcher matcher = BLOCKING_SEVERITY.matcher(line);
            while (matcher.find()) {
                String before = line.substring(0, matcher.start(1));
                String after = line.substring(matcher.end(1));
                if (!NEGATION_BEFORE_SEVERITY.matcher(before).find() && !ZERO_AFTER_SEVERITY.matcher(after).matches()) {
                    return true;
                }
            }
        }
        return false;
    }

    private StepOutcome runTestThenFix(PipelineDefinition.Step step, Path workspace, String overrideCommand,
        Integer overrideRetries, SubagentDispatcher dispatcher) {
        String command = overrideCommand != null && !overrideCommand.isBlank() ? overrideCommand.strip()
            : (!step.command().isEmpty() ? step.command() : detectDefaultVerifyCommand(workspace));
        if (command.isEmpty()) {
            return new StepOutcome(step.id(), step.kind(), false, 1,
                "未指定验证命令且未能从工作区自动识别构建工具（请传 command 参数，例如 `mvn test` 或 `npm test`）。");
        }
        int maxRetries =
            overrideRetries != null && overrideRetries > 0 ? Math.min(overrideRetries, 5) : step.maxRetries();
        int maxAttempts = maxRetries + 1;
        String lastSignature = "";
        int sameSigStreak = 0;
        StringBuilder summaryLog = new StringBuilder();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            CommandOutcome outcome = commandExecutor.run(workspace, command);
            if (outcome.exitCode() == 0) {
                summaryLog.append("第 ").append(attempt).append(" 次执行 `").append(command).append("` 通过（exit 0）。");
                return new StepOutcome(step.id(), step.kind(), true, attempt, summaryLog.toString().strip());
            }
            VerificationFailureExtractor.FailureDigest digest =
                VerificationFailureExtractor.extractForExitCode(workspace, outcome.output(), outcome.exitCode());
            summaryLog.append("第 ").append(attempt).append(" 次执行 `").append(command).append("` 失败（exit ")
                .append(outcome.exitCode()).append("，signature=").append(digest.signature()).append("）。\n");
            if (!digest.signature().isEmpty() && digest.signature().equals(lastSignature)) {
                sameSigStreak++;
            } else {
                lastSignature = digest.signature();
                sameSigStreak = 1;
            }
            if (attempt >= maxAttempts) {
                summaryLog.append("已达最大自动修正重试上限（").append(maxRetries).append(" 次），停止重试。\n").append(digest.formatted());
                return new StepOutcome(step.id(), step.kind(), false, attempt, summaryLog.toString().strip());
            }
            if (sameSigStreak >= 2) {
                summaryLog.append("同一失败签名连续重复 2 次，触发停滞保护并停止盲目重试。\n").append(digest.formatted());
                return new StepOutcome(step.id(), step.kind(), false, attempt, summaryLog.toString().strip());
            }
            String fixRole = step.role().isEmpty() ? "worker" : step.role();
            String fixTask = "构建/测试命令 `" + command + "` 在第 " + attempt + " 次尝试失败。\n\n" + digest.formatted()
                + "\n\n额外要求：" + (step.prompt().isEmpty() ? "修复根因并保持最小必要改动。" : step.prompt());
            String fixReply = dispatcher.dispatch(fixRole, "autofix-" + attempt, fixTask, true);
            summaryLog.append("自动修正第 ").append(attempt).append(" 轮反馈：").append(trimReply(fixReply)).append('\n');
        }
        return new StepOutcome(step.id(), step.kind(), false, maxAttempts, summaryLog.toString().strip());
    }

    private StepOutcome runSubagentStep(PipelineDefinition.Step step, SubagentDispatcher dispatcher) {
        String role = step.role().isEmpty() ? "explorer" : step.role();
        boolean writeMode = "worker".equalsIgnoreCase(role);
        try {
            String reply = dispatcher.dispatch(role, step.id(), step.prompt(), writeMode);
            boolean error = isErrorReply(reply);
            boolean blocking = !error && "reviewer".equalsIgnoreCase(role) && hasBlockingReviewFinding(reply);
            return new StepOutcome(step.id(), step.kind(), !error && !blocking, 1, trimReply(reply));
        } catch (RuntimeException e) {
            log.warn("子代理步骤 {} 执行异常: {}", step.id(), e.getMessage());
            return new StepOutcome(step.id(), step.kind(), false, 1, "ERROR: " + e.getMessage());
        }
    }

    private StepOutcome runCommandStep(PipelineDefinition.Step step, Path workspace, String overrideCommand) {
        String command =
            overrideCommand != null && !overrideCommand.isBlank() ? overrideCommand.strip() : step.command();
        if (command.isEmpty()) {
            return new StepOutcome(step.id(), step.kind(), false, 1, "命令步骤缺少 command 配置");
        }
        CommandOutcome outcome = commandExecutor.run(workspace, command);
        if (outcome.exitCode() == 0) {
            return new StepOutcome(step.id(), step.kind(), true, 1, "命令 `" + command + "` 执行成功（exit 0）");
        }
        VerificationFailureExtractor.FailureDigest digest =
            VerificationFailureExtractor.extractForExitCode(workspace, outcome.output(), outcome.exitCode());
        return new StepOutcome(step.id(), step.kind(), false, 1, digest.formatted());
    }

    private StepOutcome runWalkthroughStep(PipelineDefinition.Step step, String sessionId, String runId) {
        if (walkthroughs == null) {
            return new StepOutcome(step.id(), step.kind(), true, 1, "未启用走查文档服务，已跳过。");
        }
        WorkProductService.Product doc = walkthroughs.generate(sessionId, runId);
        return new StepOutcome(step.id(), step.kind(), true, 1, "已生成走查文档产物 `" + doc.title() + "`（id=" + doc.id() + "）");
    }

    private List<String> resolveTargetFiles(Path workspace, List<String> explicitFiles) {
        if (explicitFiles != null && !explicitFiles.isEmpty()) {
            return explicitFiles.stream().filter(f -> f != null && !f.isBlank()).map(String::strip).distinct().toList();
        }
        if (changes == null || workspace == null) {
            return List.of();
        }
        ChangeService.ChangeReport report = changes.inspect(workspace);
        return report.files().stream().filter(file -> !"D".equalsIgnoreCase(file.status()))
            .map(ChangeService.FileChange::path).distinct().toList();
    }

    /** 跨平台检测默认测试/构建命令（Maven / Node / Python / Go）。 */
    static String detectDefaultVerifyCommand(Path workspace) {
        if (workspace == null) {
            return "";
        }
        boolean isWindows = HostOs.isWindows();
        if (Files.isRegularFile(workspace.resolve("pom.xml"))) {
            if (Files.isRegularFile(workspace.resolve(isWindows ? "mvnw.cmd" : "mvnw"))) {
                return isWindows ? "mvnw.cmd test" : "./mvnw test";
            }
            return "mvn test";
        }
        if (Files.isRegularFile(workspace.resolve("package.json"))) {
            return isWindows ? "npm.cmd test" : "npm test";
        }
        if (Files.isRegularFile(workspace.resolve("go.mod"))) {
            return "go test ./...";
        }
        if (Files.isRegularFile(workspace.resolve("pyproject.toml"))
            || Files.isRegularFile(workspace.resolve("pytest.ini"))) {
            return "pytest -q";
        }
        return "";
    }

    /** 按安全策略静态校验流水线命令，拒绝提权、破坏性删除、远程脚本管道、强推发布、敏感凭据访问与需人工确认的高危动作。 */
    static String validateCommand(Path workspace, String command) {
        if (command == null || command.isBlank()) {
            return "命令不能为空";
        }
        if (command.indexOf('\0') >= 0 || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0) {
            return "命令不能包含换行或空字符";
        }
        String trimmed = command.strip();
        String staticReason = checkStaticCommandHazard(trimmed);
        if (staticReason != null) {
            return staticReason;
        }
        if (workspace != null && Files.isDirectory(workspace)) {
            try {
                RunCommandTool policyTool = new RunCommandTool(new PathValidator(workspace));
                String confirm = policyTool.approvalDescription(Map.of("command", trimmed));
                if (confirm != null && !confirm.isBlank()) {
                    return confirm;
                }
            } catch (RuntimeException e) {
                log.warn("流水线命令策略校验失败（fail-closed）: {}", e.getMessage());
                return "工作区安全策略校验失败：" + e.getMessage();
            }
        }
        return null;
    }

    private static String checkStaticCommandHazard(String command) {
        for (HazardRule rule : COMMAND_HAZARDS) {
            if (rule.pattern().matcher(command).find()) {
                return rule.reason();
            }
        }
        String[] parts = command.split("\\s+");
        if (parts.length < 2 || SAFE_INSPECTION_HEADS
            .contains(shortName(parts[0]).toLowerCase(Locale.ROOT).replaceFirst("\\.(exe|cmd|bat)$", ""))) {
            return null;
        }
        for (int i = 1; i < parts.length; i++) {
            String token = parts[i].strip().replaceAll("^['\"]|['\"]$", "").strip();
            if (!token.isEmpty() && !token.startsWith("-") && SensitiveFileGuard.isSensitivePath(token)) {
                return "禁止流水线命令访问敏感凭据或私钥文件（" + token + "）";
            }
        }
        return null;
    }

    static CommandOutcome runLocalCommand(Path workspace, String command) {
        return runLocalCommand(workspace, command, () -> Thread.currentThread().isInterrupted(),
            COMMAND_TIMEOUT_SECONDS);
    }

    static CommandOutcome runLocalCommand(Path workspace, String command, BooleanSupplier cancelled,
        long timeoutSeconds) {
        String rejection = validateCommand(workspace, command);
        if (rejection != null) {
            return new CommandOutcome(126, "命令被安全策略拒绝：" + rejection);
        }
        BooleanSupplier isCancelled = cancelled == null ? () -> Thread.currentThread().isInterrupted() : cancelled;
        if (isCancelled.getAsBoolean()) {
            return new CommandOutcome(130, "命令执行已取消");
        }
        List<String> argv = ProcessSupport.shell(command);
        boolean validDir = workspace != null && Files.isDirectory(workspace);
        if (validDir) {
            OsSandbox.Launch launch = OsSandbox.wrap(argv, workspace);
            if (launch.command().isEmpty()) {
                return new CommandOutcome(126, "命令被沙箱策略拒绝：" + launch.label());
            }
            argv = launch.command();
        }
        ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
        if (validDir) {
            pb.directory(workspace.toFile());
        }
        Map<String, String> sanitized = EnvironmentSanitizer.defaults().inherit(System.getenv());
        sanitized.put("CI", "true");
        sanitized.put("TERM", "dumb");
        sanitized.put("FORCE_COLOR", "0");
        pb.environment().clear();
        pb.environment().putAll(sanitized);
        return executeBoundedProcess(pb, command, isCancelled,
            timeoutSeconds > 0 ? timeoutSeconds : COMMAND_TIMEOUT_SECONDS);
    }

    private static CommandOutcome executeBoundedProcess(ProcessBuilder pb, String command, BooleanSupplier isCancelled,
        long timeoutSeconds) {
        Process proc = null;
        PipelineOutputCapture output = new PipelineOutputCapture();
        Thread drainer = null;
        try {
            proc = pb.start();
            try {
                proc.getOutputStream().close();
            } catch (IOException e) {
                log.debug("关闭流水线命令 stdin 失败: {}", e.getMessage());
            }
            InputStream stream = proc.getInputStream();
            drainer = Thread.ofVirtual().name("pilot-pipeline-cmd-drain").start(() -> {
                byte[] chunk = new byte[8_192];
                try (InputStream in = stream) {
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        output.write(chunk, n);
                    }
                } catch (IOException e) {
                    log.debug("读取流水线命令输出流结束: {}", e.getMessage());
                }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            while (proc.isAlive()) {
                if (isCancelled.getAsBoolean()) {
                    return abortProcess(proc, drainer, output, 130, "命令执行已取消");
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    return abortProcess(proc, drainer, output, 124, "命令执行超过 " + timeoutSeconds + " 秒已中止：" + command);
                }
                proc.waitFor(Math.min(CANCEL_POLL_MILLIS, remainingMs), TimeUnit.MILLISECONDS);
            }
            awaitDrainer(drainer, proc, 2_000);
            return new CommandOutcome(proc.exitValue(), output.render());
        } catch (IOException e) {
            return new CommandOutcome(1, "启动命令失败：" + e.getMessage());
        } catch (InterruptedException e) {
            CommandOutcome aborted = abortProcess(proc, drainer, output, 130, "命令执行被中断");
            Thread.currentThread().interrupt();
            return aborted;
        }
    }

    private static CommandOutcome abortProcess(Process proc, Thread drainer, PipelineOutputCapture output, int code,
        String note) {
        ProcessSupport.terminate(proc);
        awaitDrainer(drainer, proc, 500);
        String captured = output.render();
        return new CommandOutcome(code, captured.isBlank() ? note : captured.stripTrailing() + "\n" + note);
    }

    private static void awaitDrainer(Thread drainer, Process proc, long millis) {
        if (drainer == null) {
            return;
        }
        try {
            drainer.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (drainer.isAlive()) {
            try {
                if (proc != null) {
                    proc.getInputStream().close();
                }
            } catch (IOException e) {
                log.debug("关闭残留流水线命令输出流失败: {}", e.getMessage());
            }
            drainer.interrupt();
        }
    }

    private static String shortName(String path) {
        String normalized = path.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }

    private static String trimReply(String reply) {
        String text = reply == null ? "" : reply.strip();
        return text.length() > 800 ? text.substring(0, 800) + "…" : text;
    }

    private static String formatReport(String name, boolean passed, List<StepOutcome> outcomes) {
        StringBuilder out = new StringBuilder();
        out.append("## 流水线 `").append(name).append("` 执行").append(passed ? "通过" : "未通过").append('\n');
        for (StepOutcome item : outcomes) {
            out.append("\n### 步骤 `").append(item.stepId()).append("`（").append(item.kind()).append(" · ")
                .append(item.passed() ? "PASS" : "FAIL").append(" · attempts=").append(item.attempts()).append("）\n")
                .append(item.summary()).append('\n');
        }
        return out.toString().strip();
    }
}
