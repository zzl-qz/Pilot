package com.pilot.core.tool.command;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.exec.NativeShellResolver;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.nativebridge.PilotNativeShell;
import com.pilot.core.tool.command.RunCommandSegmentValidator.FallbackCheckSummary;
import com.pilot.core.tool.command.RunCommandSegmentValidator.LeadingCdResult;
import com.pilot.core.tool.command.RunCommandSegmentValidator.SegmentCheck;
import com.pilot.core.tool.command.RunCommandTool.Preparation;
import com.pilot.core.tool.command.RunCommandTool.Prepared;
import com.pilot.core.workspace.PathValidator;

import lombok.Getter;

/**
 * 命令执行计划构造工具：
 * 负责原生 Shell AST 策略路径与纯 Java 回退链路径的计划装配，产出可直接交由执行器的 Prepared 实例
 */
final class RunCommandPlanBuilder {

    @Getter
    private static class AstPlan {

        private final Path workdir;
        private final boolean background;
        private final long timeoutMs;
        private final ShellAstPolicyEvaluator.Evaluation eval;
        private final boolean readOnly;
        private final boolean unsandboxed;
        private final String unsandboxedReason;

        private AstPlan(Path workdir, boolean background, long timeoutMs, ShellAstPolicyEvaluator.Evaluation eval,
            boolean readOnly, boolean unsandboxed, String unsandboxedReason) {
            this.workdir = workdir;
            this.background = background;
            this.timeoutMs = timeoutMs;
            this.eval = eval;
            this.readOnly = readOnly;
            this.unsandboxed = unsandboxed;
            this.unsandboxedReason = unsandboxedReason;
        }
    }

    @Getter
    private static class ResolvedWorkdir {

        private final Path path; // 校验通过的工作目录路径
        private final String error; // 失败错误文案（成功时为 null）

        private ResolvedWorkdir(Path path, String error) {
            this.path = path;
            this.error = error;
        }
    }

    private RunCommandPlanBuilder() {
    }

    /**
     * 执行完整准备流程：专用工具守卫、workdir 解析、原生 AST 策略优先、否则回退到 CommandChain
     */
    static Preparation build(PathValidator paths, boolean supportsTasks, boolean enforceDedicatedTools,
        boolean managedServiceMode, RunCommandArgs args, String raw, boolean enforceScope, SandboxMode sandboxMode,
        ShellAstPolicyEvaluator.SandboxTier sandboxTier) {
        String dedicatedRedirect = enforceDedicatedTools ? DedicatedToolGuard.check(raw) : null;
        if (dedicatedRedirect != null) return Preparation.error(dedicatedRedirect);

        // 1. 解析并校验目标工作目录
        ResolvedWorkdir workdir = resolveWorkdir(paths, args.getWorkdir());
        if (workdir.getError() != null) return Preparation.error(workdir.getError());

        // 2. 非交互/非 PTY 命令优先走原生 Shell AST 策略判定，其余走纯 Java 回退链
        PilotNativeShell.ShellInspection ast = inspectEligibleAst(args, raw);
        if (ast != null) {
            return prepareWithAst(paths, supportsTasks, managedServiceMode, args, raw, workdir.getPath(), enforceScope,
                sandboxMode, sandboxTier, ast);
        }
        return prepareFallbackCommandChain(paths, supportsTasks, managedServiceMode, args, raw, workdir.getPath(),
            enforceScope);
    }

    private static ResolvedWorkdir resolveWorkdir(PathValidator paths, String directory) {
        if (directory == null) return new ResolvedWorkdir(paths.root(), null);
        Path workdir;
        try {
            workdir = paths.resolve(directory);
        } catch (RuntimeException e) {
            return new ResolvedWorkdir(null, "ERROR: workdir 无效：" + e.getMessage());
        }
        if (!Files.isDirectory(workdir)) return new ResolvedWorkdir(null, "ERROR: workdir 不是现有目录：" + directory);
        return new ResolvedWorkdir(workdir, null);
    }

    private static PilotNativeShell.ShellInspection inspectEligibleAst(RunCommandArgs args, String raw) {
        if (Boolean.TRUE.equals(args.getInteractive()) || Boolean.TRUE.equals(args.getPty())) return null;
        String dialect =
            RunCommandScriptBuilder.WINDOWS ? PilotNativeShell.SHELL_POWERSHELL : PilotNativeShell.SHELL_BASH;
        PilotNativeShell.ShellInspection ast = PilotNativeShell.inspect(raw, dialect).orElse(null);
        if (ast == null || RunCommandArgChecks.canFallbackLiteralSyntaxError(raw, ast)) return null;
        return ast;
    }

    private static Preparation prepareWithAst(PathValidator paths, boolean supportsTasks, boolean managedServiceMode,
        RunCommandArgs args, String raw, Path workdir, boolean enforceScope, SandboxMode sandboxMode,
        ShellAstPolicyEvaluator.SandboxTier sandboxTier, PilotNativeShell.ShellInspection ast) {
        ShellAstPolicyEvaluator.Evaluation eval = ShellAstPolicyEvaluator.evaluate(ast,
            new ShellAstPolicyEvaluator.Context(workdir, paths, sandboxTier, sandboxMode, enforceScope));
        if (eval.error() != null) {
            return Preparation.error("ERROR: " + eval.error());
        }
        String unsandboxedReason = RunCommandArgs.resolveUnsandboxedReason(args, eval.hostInstallReason());
        boolean unsandboxed = unsandboxedReason != null;
        if (unsandboxed && paths.scope() != null && !paths.scope().writable()) {
            return Preparation.error("ERROR: 只读任务不允许脱离 OS 沙箱执行");
        }
        boolean readOnly = !unsandboxed && eval.readOnly();
        boolean background = Boolean.TRUE.equals(args.getBackground());
        if (background && !supportsTasks && !managedServiceMode) {
            return Preparation.error("ERROR: 当前运行环境不支持后台命令");
        }
        AstPlan plan = new AstPlan(workdir, background,
            RunCommandArgs.resolveTimeoutMs(args.getTimeoutSeconds(), background), eval, readOnly, unsandboxed,
            unsandboxedReason);

        if (!ast.hasShellFeatures() && ast.commands().size() == 1 && ast.redirects().isEmpty()) {
            return prepareDirectAstCommand(paths.root(), ast.commands().getFirst(), plan);
        }
        return prepareRealShellCommand(paths, supportsTasks, managedServiceMode, raw, plan, enforceScope);
    }

    private static Preparation prepareDirectAstCommand(Path workspaceRoot, PilotNativeShell.ExtractedCommand only,
        AstPlan plan) {
        List<String> tokens = new ArrayList<>(only.argv());
        String executable = CommandPolicy.leaf(tokens.getFirst());
        boolean hasSeparator = tokens.getFirst().indexOf('/') >= 0 || tokens.getFirst().indexOf('\\') >= 0;
        boolean wrapper = "mvnw".equals(executable) || "gradlew".equals(executable);
        if (wrapper || (!hasSeparator && !executable.equals(tokens.getFirst()))) {
            tokens.set(0, executable);
        }
        Map<String, String> env = new LinkedHashMap<>();
        for (PilotNativeShell.EnvAssignment assign : only.envAssignments()) {
            if (assign.name() != null && !assign.name().isBlank()) {
                env.put(assign.name(), assign.value());
            }
        }
        List<String> command =
            RunCommandScriptBuilder.withWrapper(workspaceRoot, tokens, System.getenv("PATH"), plan.getWorkdir());
        List<String> hints = new ArrayList<>(plan.getEval().allCommandNames());
        hints.addAll(command);
        return new Preparation(new Prepared(command, List.copyOf(tokens), plan.getWorkdir(), plan.isBackground(),
            plan.getTimeoutMs(), plan.getEval().trackChanges(), plan.isReadOnly(), Map.copyOf(env), false,
            RunCommandScriptBuilder.shellLabel(command), plan.isUnsandboxed(), plan.getUnsandboxedReason(),
            plan.getEval().confirmReason(), false, null, "", List.copyOf(hints), null), null);
    }

    private static Preparation prepareRealShellCommand(PathValidator paths, boolean supportsTasks,
        boolean managedServiceMode, String raw, AstPlan plan, boolean enforceScope) {
        if (!RunCommandScriptBuilder.WINDOWS) {
            String posixShell = NativeShellResolver.resolvePosixBash();
            List<String> commandLine = List.of(posixShell, "-c", raw);
            return new Preparation(new Prepared(commandLine, List.of(raw), plan.getWorkdir(), plan.isBackground(),
                plan.getTimeoutMs(), plan.getEval().trackChanges(), plan.isReadOnly(), Map.of(), false,
                RunCommandScriptBuilder.shellLabel(List.of(posixShell)), plan.isUnsandboxed(),
                plan.getUnsandboxedReason(), plan.getEval().confirmReason(), false, null, "",
                plan.getEval().allCommandNames(), null), null);
        }
        Path shell = NativeShellResolver.resolveWindowsPowerShell().orElse(null);
        if (shell == null) {
            return Preparation.error("ERROR: Windows 上执行命令需要 PowerShell（powershell.exe 或 pwsh.exe），当前都没找到");
        }
        // PowerShell 5.1 不原生支持 && / ||，检测到时自动回退到带 $pilotCode 的兼容链式脚本
        Preparation legacyFallback = tryLegacyPowerShellFallback(paths, supportsTasks, managedServiceMode, raw, plan,
            enforceScope, shell);
        if (legacyFallback != null) return legacyFallback;

        String fullScript = NativeShellResolver.PWSH_UTF8_PREAMBLE + "\n" + raw;
        String encoded = Base64.getEncoder().encodeToString(fullScript.getBytes(StandardCharsets.UTF_16LE));
        List<String> commandLine;
        String pendingScript = null;
        if (encoded.length() <= RunCommandScriptBuilder.WINDOWS_ENCODED_COMMAND_LIMIT) {
            commandLine = List.of(shell.toString(), "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded);
        } else {
            commandLine = List.of(shell.toString(), "-NoProfile", "-NonInteractive", "-File",
                RunCommandScriptBuilder.WINDOWS_TEMP_SCRIPT_PLACEHOLDER);
            pendingScript = fullScript;
        }
        return new Preparation(new Prepared(commandLine, List.of(raw), plan.getWorkdir(), plan.isBackground(),
            plan.getTimeoutMs(), plan.getEval().trackChanges(), plan.isReadOnly(), Map.of(), false,
            RunCommandScriptBuilder.shellLabel(commandLine), plan.isUnsandboxed(), plan.getUnsandboxedReason(),
            plan.getEval().confirmReason(), false, null, "", plan.getEval().allCommandNames(), pendingScript), null);
    }

    private static Preparation tryLegacyPowerShellFallback(PathValidator paths, boolean supportsTasks,
        boolean managedServiceMode, String raw, AstPlan plan, boolean enforceScope, Path shell) {
        if (!RunCommandScriptBuilder.isLegacyWindowsPowerShell(shell)) return null;
        CommandChain.Parsed legacy = CommandChain.parse(raw);
        if (legacy.error() != null || (!legacy.operators().contains("&&") && !legacy.operators().contains("||"))) {
            return null;
        }
        RunCommandArgs fallbackArgs = new RunCommandArgs(raw, null, plan.isUnsandboxed(), plan.getUnsandboxedReason(),
            plan.isBackground(), false, false, plan.getTimeoutMs() / 1000L);
        return prepareFallbackCommandChain(paths, supportsTasks, managedServiceMode, fallbackArgs, raw,
            plan.getWorkdir(), enforceScope);
    }

    private static Preparation prepareFallbackCommandChain(PathValidator paths, boolean supportsTasks,
        boolean managedServiceMode, RunCommandArgs args, String raw, Path initialWorkdir, boolean enforceScope) {
        CommandChain.Parsed parsed = CommandChain.parse(raw);
        if (parsed.error() != null) {
            return Preparation.error("ERROR: " + parsed.error());
        }
        List<CommandChain.Segment> segments = new ArrayList<>(parsed.segments());
        List<String> operators = new ArrayList<>(parsed.operators());
        LeadingCdResult cd = RunCommandSegmentValidator.stripLeadingCd(paths, segments, operators, initialWorkdir);
        if (cd.getError() != null) {
            return Preparation.error(cd.getError());
        }
        Path workdir = cd.getWorkdir();
        FallbackCheckSummary summary =
            RunCommandSegmentValidator.checkFallbackSegments(paths, segments, operators, workdir, enforceScope);
        if (summary.getError() != null) {
            return Preparation.error(summary.getError());
        }
        String unsandboxedReason = RunCommandArgs.resolveUnsandboxedReason(args, summary.getHostInstallReason());
        boolean unsandboxed = unsandboxedReason != null;
        if (unsandboxed && paths.scope() != null && !paths.scope().writable()) {
            return Preparation.error("ERROR: 只读任务不允许脱离 OS 沙箱执行");
        }
        boolean background = Boolean.TRUE.equals(args.getBackground());
        if (background && !supportsTasks && !managedServiceMode) {
            return Preparation.error("ERROR: 当前运行环境不支持后台命令");
        }
        String stdinText =
            segments.stream().map(CommandChain.Segment::stdinText).filter(Objects::nonNull).findFirst().orElse(null);
        String modeErr = RunCommandArgChecks.validateInteractiveAndPty(args, supportsTasks, background,
            segments.size() > 1, summary.isRedirected(), stdinText);
        if (modeErr != null) {
            return Preparation.error(modeErr);
        }
        return buildFallbackPrepared(paths.root(), args, segments, operators, summary, workdir, unsandboxedReason);
    }

    private static Preparation buildFallbackPrepared(Path workspaceRoot, RunCommandArgs args,
        List<CommandChain.Segment> segments, List<String> operators, FallbackCheckSummary summary, Path workdir,
        String unsandboxedReason) {
        boolean unsandboxed = unsandboxedReason != null;
        boolean readOnly = !unsandboxed && summary.isReadOnly();
        String stdinText = segments.size() == 1 ? segments.getFirst().stdinText() : null;
        boolean background = Boolean.TRUE.equals(args.getBackground());
        long timeoutMs = RunCommandArgs.resolveTimeoutMs(args.getTimeoutSeconds(), background);

        if (segments.size() == 1 && !summary.isRedirected()) {
            SegmentCheck only = summary.getChecks().getFirst();
            List<String> command =
                RunCommandScriptBuilder.withWrapper(workspaceRoot, only.getTokens(), System.getenv("PATH"), workdir);
            String ptyNote = "";
            if (Boolean.TRUE.equals(args.getPty())) {
                CommandPty.Wrapped wrapped = CommandPty.wrap(command);
                command = wrapped.command();
                ptyNote = wrapped.note();
            }
            return new Preparation(new Prepared(command, only.getTokens(), workdir, background, timeoutMs,
                summary.isTrackChanges(), readOnly, only.getEnv(), Boolean.TRUE.equals(args.getInteractive()),
                RunCommandScriptBuilder.shellLabel(command), unsandboxed, unsandboxedReason, summary.getConfirmReason(),
                segments.getFirst().discardStderr(), stdinText, ptyNote, command, null), null);
        }

        List<List<String>> checked = summary.getChecks().stream().map(SegmentCheck::getTokens).toList();
        String display = String.join(" ", RunCommandScriptBuilder.segmentsDisplay(checked, operators));
        List<List<String>> resolved =
            RunCommandScriptBuilder.withWrapperSegments(workspaceRoot, checked, summary.getSegmentWorkdirs());
        if (RunCommandScriptBuilder.WINDOWS) {
            Path shell = NativeShellResolver.resolveWindowsPowerShell().orElse(null);
            if (shell == null) {
                return Preparation.error("ERROR: Windows 上执行命令需要 PowerShell（powershell.exe 或 pwsh.exe），当前都没找到");
            }
            String scriptText = RunCommandScriptBuilder.chainScript(resolved, summary.getChecks(), operators, segments);
            List<String> commandLine =
                List.of(shell.toString(), "-NoProfile", "-NonInteractive", "-Command", scriptText);
            return new Preparation(new Prepared(commandLine, List.of(display), workdir, background, timeoutMs,
                summary.isTrackChanges(), readOnly, Map.of(), false, RunCommandScriptBuilder.shellLabel(commandLine),
                unsandboxed, unsandboxedReason, summary.getConfirmReason(), false, stdinText, "", commandLine, null),
                null);
        }
        String scriptText = RunCommandScriptBuilder.script(resolved, summary.getChecks(), operators, segments);
        String posixShell = NativeShellResolver.resolvePosixBash();
        List<String> commandLine = List.of(posixShell, "-c", scriptText);
        return new Preparation(new Prepared(commandLine, List.of(display), workdir, background, timeoutMs,
            summary.isTrackChanges(), readOnly, Map.of(), false,
            RunCommandScriptBuilder.shellLabel(List.of(posixShell)), unsandboxed, unsandboxedReason,
            summary.getConfirmReason(), false, stdinText, "", commandLine, null), null);
    }
}
