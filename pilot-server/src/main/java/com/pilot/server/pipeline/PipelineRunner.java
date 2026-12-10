package com.pilot.server.pipeline;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.verify.VerificationFailureExtractor;
import com.pilot.kit.util.Checks;
import com.pilot.server.work.products.WalkthroughService;
import com.pilot.server.work.products.WorkProductService;
import com.pilot.server.workspace.ChangeService;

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
public class PipelineRunner {
    private static final int MAX_PARALLEL_REVIEWERS = 4;
    private static final int MAX_FILES_PER_REVIEW = 12;
    private static final int COMMAND_TIMEOUT_SECONDS = 180;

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
        List<String> findings = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<String>> futures = new ArrayList<>();
            for (String file : bounded) {
                futures.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        slots.acquire();
                        String task = "请仅对变更文件 `" + file + "` 进行独立代码审查。\n要求："
                            + (step.prompt().isEmpty() ? "指出 P0/P1/P2 缺陷与边界风险，无问题直接回复 PASS。" : step.prompt())
                            + "\n只返回精炼结论（不超过 15 行），不要贴整文件源码。";
                        String reply = dispatcher.dispatch(role, "review:" + shortName(file), task, false);
                        return "### `" + file + "`\n" + trimReply(reply);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return "### `" + file + "`\n[已中断]";
                    } finally {
                        slots.release();
                    }
                }, pool));
            }
            for (CompletableFuture<String> future : futures) {
                findings.add(future.join());
            }
        }
        String truncatedNote = files.size() > MAX_FILES_PER_REVIEW
            ? "\n（共 " + files.size() + " 个改动文件，本轮并行审查前 " + MAX_FILES_PER_REVIEW + " 个）" : "";
        return new StepOutcome(step.id(), step.kind(), true, 1,
            "已并行派出 " + bounded.size() + " 位只读审查者完成逐文件审查" + truncatedNote + "：\n\n" + String.join("\n\n", findings));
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
        StringBuilder log = new StringBuilder();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            CommandOutcome outcome = commandExecutor.run(workspace, command);
            if (outcome.exitCode() == 0) {
                log.append("第 ").append(attempt).append(" 次执行 `").append(command).append("` 通过（exit 0）。");
                return new StepOutcome(step.id(), step.kind(), true, attempt, log.toString().strip());
            }
            VerificationFailureExtractor.FailureDigest digest =
                VerificationFailureExtractor.extractForExitCode(workspace, outcome.output(), outcome.exitCode());
            log.append("第 ").append(attempt).append(" 次执行 `").append(command).append("` 失败（exit ")
                .append(outcome.exitCode()).append("，signature=").append(digest.signature()).append("）。\n");
            if (!digest.signature().isEmpty() && digest.signature().equals(lastSignature)) {
                sameSigStreak++;
            } else {
                lastSignature = digest.signature();
                sameSigStreak = 1;
            }
            if (attempt >= maxAttempts) {
                log.append("已达最大自动修正重试上限（").append(maxRetries).append(" 次），停止重试。\n").append(digest.formatted());
                return new StepOutcome(step.id(), step.kind(), false, attempt, log.toString().strip());
            }
            if (sameSigStreak >= 2) {
                log.append("同一失败签名连续重复 2 次，触发停滞保护并停止盲目重试。\n").append(digest.formatted());
                return new StepOutcome(step.id(), step.kind(), false, attempt, log.toString().strip());
            }
            String fixRole = step.role().isEmpty() ? "worker" : step.role();
            String fixTask = "构建/测试命令 `" + command + "` 在第 " + attempt + " 次尝试失败。\n\n" + digest.formatted()
                + "\n\n额外要求：" + (step.prompt().isEmpty() ? "修复根因并保持最小必要改动。" : step.prompt());
            String fixReply = dispatcher.dispatch(fixRole, "autofix-" + attempt, fixTask, true);
            log.append("自动修正第 ").append(attempt).append(" 轮反馈：").append(trimReply(fixReply)).append('\n');
        }
        return new StepOutcome(step.id(), step.kind(), false, maxAttempts, log.toString().strip());
    }

    private StepOutcome runSubagentStep(PipelineDefinition.Step step, SubagentDispatcher dispatcher) {
        String role = step.role().isEmpty() ? "explorer" : step.role();
        boolean writeMode = "worker".equalsIgnoreCase(role);
        String reply = dispatcher.dispatch(role, step.id(), step.prompt(), writeMode);
        return new StepOutcome(step.id(), step.kind(), !reply.startsWith("ERROR:"), 1, trimReply(reply));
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
        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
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

    private static CommandOutcome runLocalCommand(Path workspace, String command) {
        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> argv = isWindows ? List.of("cmd.exe", "/c", command) : List.of("sh", "-lc", command);
        ProcessBuilder pb = new ProcessBuilder(argv);
        if (workspace != null && Files.isDirectory(workspace)) {
            pb.directory(workspace.toFile());
        }
        pb.redirectErrorStream(true);
        try {
            Process proc = pb.start();
            boolean finished = proc.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return new CommandOutcome(124, "命令执行超过 " + COMMAND_TIMEOUT_SECONDS + " 秒已中止：" + command);
            }
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new CommandOutcome(proc.exitValue(), out);
        } catch (IOException e) {
            return new CommandOutcome(1, "启动命令失败：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandOutcome(130, "命令执行被中断");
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
