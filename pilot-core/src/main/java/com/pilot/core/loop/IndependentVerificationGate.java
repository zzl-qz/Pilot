package com.pilot.core.loop;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.flow.WorkflowRecordStore;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.verify.ProjectTestDetector;
import com.pilot.core.verify.VerificationFailureExtractor;

/**
 * 独立于执行者的编码后验证门禁：
 *
 * <ul>
 *   <li>由运行时亲自根据仓库配置自动识别项目测试命令并执行，不信任模型口头声称的「已通过」；</li>
 *   <li>项目尚无有效测试时强制退回先编写测试再运行；</li>
 *   <li>测试失败时抽取真实错误摘要与失败指纹驱动有界自动修复（默认最多重试 {@value #DEFAULT_MAX_RETRIES} 次，
 *       同一错误指纹连续 {@value #DEFAULT_SAME_FAILURE_LIMIT} 次提前熔断），耗尽后硬停为 {@code VERIFICATION_FAILED}；</li>
 *   <li>每轮真实命令与输出摘要均落盘到工作区 {@code .pilot/workflows/<sessionId>/verification.md} 可追溯。</li>
 * </ul>
 */
public final class IndependentVerificationGate {
    public static final int DEFAULT_MAX_RETRIES = 3;
    public static final int DEFAULT_SAME_FAILURE_LIMIT = 2;
    private static final long COMMAND_TIMEOUT_SECONDS = 180;
    private static final long POLL_SLICE_MILLIS = 200;
    private static final int HEAD_CAPTURE_BYTES = 16 * 1024;
    private static final int TAIL_CAPTURE_BYTES = 128 * 1024;
    private static final int MAX_EXCERPT_CHARS = 2_400;
    private static final Pattern DANGEROUS_CUSTOM_SCRIPT =
        Pattern.compile("(?i)(?:\\b(?:curl|wget)\\b[^|\\n]*\\|\\s*(?:sh|bash|zsh|python3?|node)\\b|\\bsudo\\b)");
    private static final Logger LOG = LoggerFactory.getLogger(IndependentVerificationGate.class);

    public record CommandExecution(int exitCode, String output) {
    }

    @FunctionalInterface
    public interface CommandRunner {
        CommandExecution run(Path workspace, String command);
    }

    public enum Status {
        PASS, RETRY_FIX, HALT_FAILED
    }

    public record Outcome(Status status, String reason, String guidance, String executedCheckLine, String reportSummary,
        String verificationPath, int attempt, int maxAttempts) {
        public Outcome(Status status, String reason, String guidance, String executedCheckLine, String reportSummary,
            String verificationPath) {
            this(status, reason, guidance, executedCheckLine, reportSummary, verificationPath, 0, DEFAULT_MAX_RETRIES);
        }

        static Outcome pass(String checkLine, String reportSummary, String verificationPath) {
            return new Outcome(Status.PASS, "", "", checkLine == null ? "" : checkLine,
                reportSummary == null ? "" : reportSummary, verificationPath == null ? "" : verificationPath, 0,
                DEFAULT_MAX_RETRIES);
        }
    }

    private final boolean enabled;
    private final Path workspace;
    private final String sessionId;
    private final String goal;
    private final int maxRetries;
    private final int sameFailureLimit;
    private final CommandRunner commandRunner;
    private final boolean hasCustomRunner;
    private volatile BooleanSupplier cancelled = () -> false;
    private volatile BooleanSupplier sandboxEnabled;
    private volatile Function<String, String> commandAuthorizer;

    private final List<WorkflowRecordStore.VerificationAttempt> attempts = new ArrayList<>();
    private int codeVersion;
    private int verifiedCodeVersion = -1;
    private int fixAttempts;
    private String lastFailureFingerprint = "";
    private int sameFailureStreak;
    private String lastCheckLine = "";
    private String lastReportSummary = "";
    private String lastVerificationPath = "";
    private boolean lastPassNoSuite;

    private IndependentVerificationGate(boolean enabled, Path workspace, String sessionId, String goal, int maxRetries,
        int sameFailureLimit, CommandRunner customRunner) {
        this.enabled = enabled;
        this.workspace = workspace;
        this.sessionId = sessionId == null ? "default" : sessionId;
        this.goal = goal == null ? "" : goal;
        this.maxRetries = Math.max(1, maxRetries);
        this.sameFailureLimit = Math.max(2, sameFailureLimit);
        this.hasCustomRunner = customRunner != null;
        this.commandRunner = customRunner == null
            ? (dir, cmd) -> runShellCommand(dir, cmd, this::isCancelled, currentSandboxOverride()) : customRunner;
    }

    public static IndependentVerificationGate disabled() {
        return new IndependentVerificationGate(false, null, "default", "", DEFAULT_MAX_RETRIES,
            DEFAULT_SAME_FAILURE_LIMIT, null);
    }

    public static IndependentVerificationGate create(Path workspace, String sessionId, String goal, int maxRetries,
        int sameFailureLimit, CommandRunner customRunner) {
        return new IndependentVerificationGate(true, workspace, sessionId, goal, maxRetries, sameFailureLimit,
            customRunner);
    }

    public IndependentVerificationGate withCancellation(BooleanSupplier cancelled) {
        this.cancelled = cancelled == null ? () -> false : cancelled;
        return this;
    }

    /** 绑定按项目/会话动态解析的 OS 沙箱开关，确保独立验证与普通命令遵循一致沙箱边界。 */
    public IndependentVerificationGate withSandboxEnabled(BooleanSupplier sandboxEnabled) {
        this.sandboxEnabled = sandboxEnabled;
        return this;
    }

    /** 绑定执行前权限与风险审批校验回调（返回非空文本表示拦截原因，null 表示放行）。 */
    public IndependentVerificationGate withCommandAuthorizer(Function<String, String> commandAuthorizer) {
        this.commandAuthorizer = commandAuthorizer;
        return this;
    }

    private Boolean currentSandboxOverride() {
        BooleanSupplier supplier = this.sandboxEnabled;
        return supplier == null ? null : supplier.getAsBoolean();
    }

    private boolean isCancelled() {
        return cancelled != null && cancelled.getAsBoolean();
    }

    public boolean enabled() {
        return enabled;
    }

    /** 每次源码改动后递增版本，保证旧版本的测试通过不能冒充当前代码已验证。 */
    public synchronized void onCodeChanged() {
        if (enabled) {
            codeVersion++;
        }
    }

    /** 执行独立验证门禁：无代码改动直接放行；有代码改动则强制探测并真实运行项目测试。 */
    public synchronized Outcome evaluate(Set<String> changedFiles, List<String> checks) {
        return evaluate(changedFiles, checks, false);
    }

    /**
     * 执行独立验证门禁。
     *
     * @param verifiedTestsAlreadyPassed 当前代码版本是否已在本轮由执行者真实跑通过定向测试且无失败项；
     *                                   为 {@code true} 时直接采信既有真实测试证据，避免重复跑全仓库测试。
     */
    public synchronized Outcome evaluate(Set<String> changedFiles, List<String> checks,
        boolean verifiedTestsAlreadyPassed) {
        lastPassNoSuite = false;
        if (!enabled || workspace == null || !VerificationCheck.touchesVerifiableCode(changedFiles)) {
            return Outcome.pass("", "", lastVerificationPath);
        }
        if (verifiedCodeVersion == codeVersion && !lastCheckLine.isBlank()) {
            return Outcome.pass(lastCheckLine, lastReportSummary, lastVerificationPath);
        }
        if (verifiedTestsAlreadyPassed && checks != null) {
            List<String> passingTests =
                checks.stream().filter(c -> VerificationCheck.passingKind(c) == VerificationCheck.Kind.TEST).toList();
            if (!passingTests.isEmpty()) {
                String latestTest = passingTests.getLast();
                attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, latestTest, 0, true, "",
                    "沿用本轮当前代码版本已通过的定向测试证据", String.join("\n", passingTests)));
                verifiedCodeVersion = codeVersion;
                sameFailureStreak = 0;
                lastFailureFingerprint = "";
                lastCheckLine = latestTest;
                lastReportSummary = "";
                lastVerificationPath = saveReport(new ProjectTestDetector.DetectedTestSuite("agent-verified",
                    latestTest, true, "本轮已在当前代码版本运行定向测试并全部通过", workspace), changedFiles, "PASSED");
                return Outcome.pass("", "", lastVerificationPath);
            }
        }
        ProjectTestDetector.DetectedTestSuite detected = ProjectTestDetector.detect(workspace, changedFiles);
        if (!detected.hasExistingTests() || !detected.hasCommand()) {
            return handleMissingTests(detected, changedFiles);
        }
        return runDetectedTests(detected, changedFiles);
    }

    public synchronized boolean lastPassNoSuite() {
        return lastPassNoSuite;
    }

    private Outcome handleMissingTests(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles) {
        if ("unknown".equalsIgnoreCase(detected.ecosystem())) {
            attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, "(无工程测试框架)", 0, true, "",
                "当前目录未检测到标准工程构建或测试配置，按只读记录放行", detected.detail()));
            verifiedCodeVersion = codeVersion;
            sameFailureStreak = 0;
            lastFailureFingerprint = "";
            lastPassNoSuite = true;
            lastVerificationPath = saveReport(detected, changedFiles, "PASSED_NO_SUITE");
            lastReportSummary = "### 独立验证记录（未配置测试框架）\n- 检测结论：" + detected.detail()
                + (lastVerificationPath.isBlank() ? "" : "\n- 记录路径：`" + lastVerificationPath + "`");
            return Outcome.pass("", lastReportSummary, lastVerificationPath);
        }
        fixAttempts++;
        attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1,
            detected.hasCommand() ? detected.command() : "(未配置测试命令)", 1, false, "NO_TESTS", detected.detail(), ""));
        boolean exhausted = fixAttempts > maxRetries;
        String finalStatus = exhausted ? "VERIFICATION_FAILED" : "WAITING_FOR_TESTS_" + fixAttempts;
        lastVerificationPath = saveReport(detected, changedFiles, finalStatus);
        if (exhausted) {
            String msg = "独立验证门禁阻断：已重试 " + maxRetries + " 次仍未检测到可执行测试（" + detected.detail() + "），验证记录已保存至 `"
                + lastVerificationPath + "`。";
            return new Outcome(Status.HALT_FAILED, msg, "", "", msg, lastVerificationPath, fixAttempts, maxRetries);
        }
        String guidance = "【独立验证门禁拦截·项目尚无有效测试（第 " + fixAttempts + "/" + maxRetries + " 次修复机会）】\n" + "检测结论："
            + detected.detail() + "（生态：" + detected.ecosystem() + "）。\n"
            + "严禁在未运行真实测试的情况下宣称完成：请先针对本次修改编写对应的单元测试/回归测试（必要时补齐测试入口脚本），然后继续提交验证。";
        return new Outcome(Status.RETRY_FIX, "项目缺少有效测试，要求先补写测试再验证", guidance, "", "", lastVerificationPath, fixAttempts,
            maxRetries);
    }

    private Outcome runDetectedTests(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles) {
        String command = detected.command();
        Path runDir = detected.workingDir() == null ? workspace : detected.workingDir();
        String denied = authorizeVerificationCommand(command);
        if (denied != null) {
            lastVerificationPath = saveReport(detected, changedFiles, "VERIFICATION_BLOCKED");
            return new Outcome(Status.HALT_FAILED, denied, "", "", denied, lastVerificationPath, fixAttempts,
                maxRetries);
        }
        Instant startedAt = Instant.now();
        CommandExecution execution = commandRunner.run(runDir, command);
        int exitCode = execution == null ? 1 : execution.exitCode();
        String rawOutput = execution == null || execution.output() == null ? "" : execution.output();
        String checkLine = command + " → exit " + exitCode;
        String excerpt = excerptOutput(rawOutput);

        if (exitCode == 0) {
            attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, command, 0, true, "",
                "测试命令通过", excerpt));
            verifiedCodeVersion = codeVersion;
            sameFailureStreak = 0;
            lastFailureFingerprint = "";
            lastCheckLine = checkLine;
            lastVerificationPath = saveReport(detected, changedFiles, "PASSED");
            lastReportSummary = buildPassSummary(command, excerpt, lastVerificationPath);
            return Outcome.pass(checkLine, lastReportSummary, lastVerificationPath);
        }

        VerificationFailureExtractor.FailureDigest digest =
            VerificationFailureExtractor.extract(runDir, checkLine, rawOutput, startedAt);
        String fingerprint = digest.hasDetails() ? digest.signature() : fallbackFingerprint(command, exitCode, excerpt);
        if (!fingerprint.isEmpty() && fingerprint.equals(lastFailureFingerprint)) {
            sameFailureStreak++;
        } else {
            lastFailureFingerprint = fingerprint;
            sameFailureStreak = 1;
        }
        fixAttempts++;
        attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, command, exitCode, false,
            fingerprint, digest.hasDetails() ? digest.formatted() : "测试命令执行失败（exit " + exitCode + "）", excerpt));

        boolean fingerprintTripped = sameFailureStreak >= sameFailureLimit;
        boolean retriesExhausted = fixAttempts > maxRetries;
        if (fingerprintTripped || retriesExhausted) {
            lastVerificationPath = saveReport(detected, changedFiles, "VERIFICATION_FAILED");
            String stopReason =
                fingerprintTripped ? "同一测试失败指纹（" + fingerprint + "）连续出现 " + sameFailureStreak + " 次，已触发熔断避免死循环"
                    : "测试失败自动修复已达上限（" + maxRetries + " 次）仍未通过";
            String summary = buildFailureSummary(command, exitCode, stopReason, excerpt, lastVerificationPath);
            return new Outcome(Status.HALT_FAILED, stopReason, "", checkLine, summary, lastVerificationPath,
                fixAttempts, maxRetries);
        }

        lastVerificationPath = saveReport(detected, changedFiles, "FIXING_ATTEMPT_" + fixAttempts);
        StringBuilder guidance = new StringBuilder();
        guidance.append("【独立验证门禁拦截·测试失败，进入自动修复（第 ").append(fixAttempts).append('/').append(maxRetries)
            .append(" 次重试）】\n");
        guidance.append("- 实际执行命令：`").append(command).append("` → exit ").append(exitCode).append('\n');
        guidance.append("- 失败指纹：`").append(fingerprint).append("`\n");
        if (digest.hasDetails()) {
            guidance.append('\n').append(digest.formatted()).append('\n');
        }
        if (!excerpt.isBlank()) {
            guidance.append("\n真实命令输出摘要：\n```text\n").append(excerpt).append("\n```\n");
        }
        guidance.append("\n请根据真实错误输出修复代码或测试，修复后再次收尾触发独立验证（严禁篡改或绕过测试）。");
        return new Outcome(Status.RETRY_FIX, "独立验证失败（exit " + exitCode + "），进入第 " + fixAttempts + " 次自动修复",
            guidance.toString(), checkLine, "", lastVerificationPath, fixAttempts, maxRetries);
    }

    private String saveReport(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles,
        String finalStatus) {
        return WorkflowRecordStore.saveVerification(workspace,
            new WorkflowRecordStore.VerificationDocument(sessionId, goal, detected.ecosystem(), detected.command(),
                detected.hasExistingTests(), changedFiles.stream().sorted().toList(), List.copyOf(attempts),
                finalStatus));
    }

    private static String buildPassSummary(String command, String excerpt, String verificationPath) {
        StringBuilder out = new StringBuilder();
        out.append("### 独立验证结果（已通过）\n");
        out.append("- 执行命令：`").append(command).append("` → `exit 0`\n");
        if (!verificationPath.isBlank()) {
            out.append("- 验证记录：`").append(verificationPath).append("`\n");
        }
        if (!excerpt.isBlank()) {
            out.append("- 真实输出摘要：\n```text\n").append(excerpt).append("\n```");
        }
        return out.toString();
    }

    private static String buildFailureSummary(String command, int exitCode, String stopReason, String excerpt,
        String verificationPath) {
        StringBuilder out = new StringBuilder();
        out.append("### 独立验证失败（未标记完成）\n");
        out.append("- 阻断原因：").append(stopReason).append('\n');
        out.append("- 最后执行命令：`").append(command).append("` → `exit ").append(exitCode).append("`\n");
        if (!verificationPath.isBlank()) {
            out.append("- 完整验证记录：`").append(verificationPath).append("`\n");
        }
        if (!excerpt.isBlank()) {
            out.append("- 真实错误输出摘要：\n```text\n").append(excerpt).append("\n```");
        }
        return out.toString();
    }

    private static String excerptOutput(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.strip();
        if (trimmed.length() <= MAX_EXCERPT_CHARS) {
            return trimmed;
        }
        return "...（已截取末尾真实输出）...\n" + trimmed.substring(trimmed.length() - MAX_EXCERPT_CHARS);
    }

    private static String fallbackFingerprint(String command, int exitCode, String excerpt) {
        String tail = excerpt.length() > 160 ? excerpt.substring(excerpt.length() - 160) : excerpt;
        return Integer.toHexString((command + ":" + exitCode + ":" + tail).hashCode());
    }

    /** 跨平台真实命令执行器：Windows 走 cmd.exe /c，macOS/Linux 走 /bin/sh -c；注入 CI=true 防 watch 挂死，头尾保真且支持取消与整树终止。 */
    static CommandExecution runShellCommand(Path workspace, String command) {
        return runShellCommand(workspace, command, () -> false);
    }

    private String authorizeVerificationCommand(String command) {
        if (DANGEROUS_CUSTOM_SCRIPT.matcher(command == null ? "" : command).find()) {
            return "独立验证命令包含高危远端管道执行或提权语法，已拒绝自动执行：" + command;
        }
        Function<String, String> authorizer = this.commandAuthorizer;
        if (authorizer != null && !hasCustomRunner) {
            String reason = authorizer.apply(command);
            if (reason != null && !reason.isBlank()) {
                return reason;
            }
        }
        return null;
    }

    static CommandExecution runShellCommand(Path workspace, String command, BooleanSupplier cancelled) {
        return runShellCommand(workspace, command, cancelled, null);
    }

    static CommandExecution runShellCommand(Path workspace, String command, BooleanSupplier cancelled,
        Boolean sandboxOverride) {
        OsSandbox.Launch sandbox = OsSandbox.wrap(ProcessSupport.shell(command), workspace, List.of(), sandboxOverride);
        if (sandbox.command().isEmpty()) {
            return new CommandExecution(126, sandbox.label());
        }
        ProcessBuilder pb = new ProcessBuilder(sandbox.command());
        pb.directory(workspace.toFile());
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        Map<String, String> sanitized = EnvironmentSanitizer.defaults().merge(System.getenv(),
            Map.of("CI", "true", "TERM", "dumb", "FORCE_COLOR", "0"));
        env.clear();
        env.putAll(sanitized);
        if (isJvmBuildCommand(command)
            && (sanitized.get("JAVA_HOME") == null || sanitized.get("JAVA_HOME").isBlank())) {
            String javaHome = System.getProperty("java.home");
            if (javaHome != null && !javaHome.isBlank() && Files.isDirectory(Path.of(javaHome))) {
                env.put("JAVA_HOME", javaHome);
            }
        }
        Process process = null;
        try {
            process = pb.start();
            closeQuietly(process);
            HeadTailBuffer buffer = new HeadTailBuffer(HEAD_CAPTURE_BYTES, TAIL_CAPTURE_BYTES);
            Thread drainer = drainHeadTail(process.getInputStream(), buffer);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(COMMAND_TIMEOUT_SECONDS);
            while (process.isAlive()) {
                if (cancelled != null && cancelled.getAsBoolean()) {
                    ProcessSupport.terminate(process);
                    drainer.join(500);
                    return new CommandExecution(130, buffer.decode() + "\n[独立验证已取消]");
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    ProcessSupport.terminate(process);
                    drainer.join(500);
                    return new CommandExecution(124, buffer.decode() + "\n[独立验证超时（" + COMMAND_TIMEOUT_SECONDS + "s）]");
                }
                process.waitFor(Math.min(POLL_SLICE_MILLIS, remainingMs), TimeUnit.MILLISECONDS);
            }
            drainer.join(2_000);
            return new CommandExecution(process.exitValue(), buffer.decode());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            ProcessSupport.terminate(process);
            return new CommandExecution(130, "独立验证被中断");
        } catch (IOException e) {
            LOG.warn("独立验证命令启动失败 ({}): {}", command, e.getMessage());
            return new CommandExecution(127, "无法启动测试命令 `" + command + "`：" + e.getMessage());
        }
    }

    private static boolean isJvmBuildCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String lower = command.stripLeading().toLowerCase(Locale.ROOT);
        return lower.startsWith("mvnw") || lower.startsWith("./mvnw") || lower.startsWith("mvn ")
            || lower.startsWith("gradlew") || lower.startsWith("./gradlew") || lower.startsWith("gradle ");
    }

    private static void closeQuietly(Process process) {
        try {
            process.getOutputStream().close();
        } catch (IOException e) {
            LOG.debug("关闭验证进程 stdin 忽略: {}", e.getMessage());
        }
    }

    private static Thread drainHeadTail(InputStream input, HeadTailBuffer buffer) {
        return Thread.ofVirtual().name("pilot-verify-drain").start(() -> {
            byte[] chunk = new byte[4096];
            try (InputStream stream = input) {
                int read;
                while ((read = stream.read(chunk)) != -1) {
                    buffer.append(chunk, read);
                }
            } catch (IOException e) {
                LOG.debug("读取验证命令输出结束: {}", e.getMessage());
            }
        });
    }

    /** 头尾环形保真缓冲：大日志（如 Maven/Gradle/Vitest）永不丢弃末尾真实失败摘要与堆栈。 */
    static final class HeadTailBuffer {
        private final int headCap;
        private final int tailCap;
        private final ByteArrayOutputStream head;
        private final byte[] tailRing;
        private int tailPos;
        private int tailCount;
        private long droppedBytes;

        HeadTailBuffer(int headCap, int tailCap) {
            this.headCap = headCap;
            this.tailCap = tailCap;
            this.head = new ByteArrayOutputStream(Math.min(headCap, 4096));
            this.tailRing = new byte[tailCap];
        }

        synchronized void append(byte[] data, int len) {
            int offset = 0;
            int headRem = headCap - head.size();
            if (headRem > 0) {
                int take = Math.min(len, headRem);
                head.write(data, 0, take);
                offset += take;
            }
            for (int i = offset; i < len; i++) {
                if (tailCount == tailCap) {
                    droppedBytes++;
                } else {
                    tailCount++;
                }
                tailRing[tailPos] = data[i];
                tailPos = (tailPos + 1) % tailCap;
            }
        }

        synchronized String decode() {
            String headText = ProcessSupport.decode(head.toByteArray());
            if (tailCount == 0) {
                return headText;
            }
            byte[] tail = new byte[tailCount];
            int start = tailCount == tailCap ? tailPos : 0;
            int firstPart = Math.min(tailCount, tailCap - start);
            System.arraycopy(tailRing, start, tail, 0, firstPart);
            if (firstPart < tailCount) {
                System.arraycopy(tailRing, 0, tail, firstPart, tailCount - firstPart);
            }
            String tailText = ProcessSupport.decode(tail);
            if (droppedBytes > 0) {
                return headText + "\n...（已省略中间 " + droppedBytes + " 字节日志，保留完整末尾摘要）...\n" + tailText;
            }
            return headText + tailText;
        }
    }
}
