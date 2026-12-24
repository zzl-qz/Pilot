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

    // 解析并校验工作目录，缺省时直接落到工作区根目录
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

    // 交互/PTY 模式不走 AST 直通；其余命令优先用原生 tree-sitter 解析，遇到可回退字面语法误差时让 Java 链兜底
    private static PilotNativeShell.ShellInspection inspectEligibleAst(RunCommandArgs args, String raw) {
        if (Boolean.TRUE.equals(args.getInteractive()) || Boolean.TRUE.equals(args.getPty())) return null;
        String dialect =
            RunCommandScriptBuilder.WINDOWS ? PilotNativeShell.SHELL_POWERSHELL : PilotNativeShell.SHELL_BASH;
        PilotNativeShell.ShellInspection ast = PilotNativeShell.inspect(raw, dialect).orElse(null);
        if (ast == null || RunCommandArgChecks.canFallbackLiteralSyntaxError(raw, ast)) return null;
        return ast;
    }

    // 基于原生 AST 评估结果组装执行计划：单条纯命令直接走进程启动，带管道/重定向/特性则交给真实 Shell
    private static Preparation prepareWithAst(PathValidator paths, boolean supportsTasks, boolean managedServiceMode,
        RunCommandArgs args, String raw, Path workdir, boolean enforceScope, SandboxMode sandboxMode,
        ShellAstPolicyEvaluator.SandboxTier sandboxTier, PilotNativeShell.ShellInspection ast) {
        // 先跑 AST 安全评估，再核算是否需要出沙箱及运行环境是否允许后台任务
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

        // 没有任何 shell 特性且只有单条无重定向命令时直接 exec，省去多起一层 shell 进程
        AstPlan plan = new AstPlan(workdir, background,
            RunCommandArgs.resolveTimeoutMs(args.getTimeoutSeconds(), background), eval, readOnly, unsandboxed,
            unsandboxedReason);
        if (!ast.hasShellFeatures() && ast.commands().size() == 1 && ast.redirects().isEmpty()) {
            return prepareDirectAstCommand(paths.root(), ast.commands().getFirst(), plan);
        }
        return prepareRealShellCommand(paths, supportsTasks, managedServiceMode, raw, plan, enforceScope);
    }

    // 构造直启进程的执行计划：处理 mvnw/gradlew 包装器路径，并提取 AST 中的前缀环境变量赋值
    private static Preparation prepareDirectAstCommand(Path workspaceRoot, PilotNativeShell.ExtractedCommand only,
        AstPlan plan) {
        // 归一化可执行名（如 ./mvnw -> mvnw），方便后续统一替换成当前平台的 wrapper 脚本
        List<String> tokens = new ArrayList<>(only.argv());
        String executable = CommandPolicy.leaf(tokens.getFirst());
        boolean hasSeparator = tokens.getFirst().indexOf('/') >= 0 || tokens.getFirst().indexOf('\\') >= 0;
        boolean wrapper = "mvnw".equals(executable) || "gradlew".equals(executable);
        if (wrapper || (!hasSeparator && !executable.equals(tokens.getFirst()))) {
            tokens.set(0, executable);
        }

        // 收集命令前缀里的 FOO=bar 赋值，挂到子进程 env，不通过 shell 展开
        Map<String, String> env = new LinkedHashMap<>();
        for (PilotNativeShell.EnvAssignment assign : only.envAssignments()) {
            if (assign.name() != null && !assign.name().isBlank()) {
                env.put(assign.name(), assign.value());
            }
        }

        // 解析最终可执行命令（必要时切到项目自带 wrapper）并拼装 Prepared
        List<String> command =
            RunCommandScriptBuilder.withWrapper(workspaceRoot, tokens, System.getenv("PATH"), plan.getWorkdir());
        List<String> hints = new ArrayList<>(plan.getEval().allCommandNames());
        hints.addAll(command);
        return new Preparation(new Prepared(command, List.copyOf(tokens), plan.getWorkdir(), plan.isBackground(),
            plan.getTimeoutMs(), plan.getEval().trackChanges(), plan.isReadOnly(), Map.copyOf(env), false,
            RunCommandScriptBuilder.shellLabel(command), plan.isUnsandboxed(), plan.getUnsandboxedReason(),
            plan.getEval().confirmReason(), false, null, "", List.copyOf(hints), null), null);
    }

    // 构造真实 Shell（Unix bash / Windows PowerShell）执行计划；Windows 超长脚本自动切临时文件模式
    private static Preparation prepareRealShellCommand(PathValidator paths, boolean supportsTasks,
        boolean managedServiceMode, String raw, AstPlan plan, boolean enforceScope) {
        // 非 Windows 直接走 bash -c 原样执行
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

        // 拼 UTF-8 前置序言后优先用 -EncodedCommand 避免引号转义坑；超长则延迟落盘用 -File 执行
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

    // 针对 Windows 自带 PowerShell 5.1 遇到 && / || 时回退到兼容链式脚本路径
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

    // 纯 Java 回退链准备流程：词法切段 -> 剥离前置 cd -> 逐段策略校验 -> 交互/PTY 约束校验
    private static Preparation prepareFallbackCommandChain(PathValidator paths, boolean supportsTasks,
        boolean managedServiceMode, RunCommandArgs args, String raw, Path initialWorkdir, boolean enforceScope) {
        // 1. 词法拆分并剥离合法的前置 cd，把目录切换折算成实际 workdir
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

        // 2. 逐段做权限/路径/高危校验，再校验出沙箱与后台运行前置条件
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

        // 3. 校验 interactive / pty 组合约束（例如多段串联或重定向不能混用 PTY）
        String stdinText =
            segments.stream().map(CommandChain.Segment::stdinText).filter(Objects::nonNull).findFirst().orElse(null);
        String modeErr = RunCommandArgChecks.validateInteractiveAndPty(args, supportsTasks, background,
            segments.size() > 1, summary.isRedirected(), stdinText);
        if (modeErr != null) {
            return Preparation.error(modeErr);
        }
        return buildFallbackPrepared(paths.root(), args, segments, operators, summary, workdir, unsandboxedReason);
    }

    // 把回退链校验结果装配成最终 Prepared：单段无重定向直接起进程（可选包 PTY），多段或带重定向生成跨平台脚本
    private static Preparation buildFallbackPrepared(Path workspaceRoot, RunCommandArgs args,
        List<CommandChain.Segment> segments, List<String> operators, FallbackCheckSummary summary, Path workdir,
        String unsandboxedReason) {
        boolean unsandboxed = unsandboxedReason != null;
        boolean readOnly = !unsandboxed && summary.isReadOnly();
        String stdinText = segments.size() == 1 ? segments.getFirst().stdinText() : null;
        boolean background = Boolean.TRUE.equals(args.getBackground());
        long timeoutMs = RunCommandArgs.resolveTimeoutMs(args.getTimeoutSeconds(), background);

        // 单段且无文件重定向：直接启动目标进程，必要时在外层套上 PTY 包装器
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

        // 多段串联或带重定向：逐段补齐 wrapper 后按平台生成 PowerShell 或 POSIX bash 执行脚本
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
