package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.nativebridge.PilotNativeShell;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

/**
 * 基于 Rust {@code tree-sitter-bash} / {@code tree-sitter-powershell} 结构化 AST 的命令安全策略评估器。
 *
 * <p>在三档沙箱强度（{@link SandboxTier#FULL_SANDBOX} / {@link SandboxTier#PARTIAL_SANDBOX} /
 * {@link SandboxTier#UNSANDBOXED}）下统一执行全部 8 条不可绕过安全红线，同时放行真实 Shell 语法。
 */
final class ShellAstPolicyEvaluator {
    private static final int MAX_COMMANDS = 64;
    private static final int MAX_ARGV = 512;

    private static final Set<String> EVAL_COMMANDS =
        Set.of("eval", "iex", "invoke-expression", "invoke-command", "icm", "invoke-scriptblock");
    private static final Set<String> SOURCE_COMMANDS = Set.of("source", ".");
    private static final Set<String> ELEVATION_COMMANDS = Set.of("sudo", "su", "doas", "pkexec", "runas", "gsudo");
    private static final Set<String> KILL_COMMANDS = Set.of("kill", "pkill", "killall", "taskkill", "stop-process");
    private static final Set<String> PROC_QUERY_COMMANDS = Set.of("ps", "pgrep", "pidof", "jps", "tasklist");
    private static final Set<String> PORT_QUERY_COMMANDS = Set.of("lsof", "fuser", "ss", "netstat");
    private static final Set<String> DELETE_EXECUTABLES =
        Set.of("rm", "rmdir", "del", "erase", "unlink", "rd", "remove-item", "ri");
    private static final Set<String> CURL_INLINE_VALUE_FLAGS =
        Set.of("-H", "--header", "-d", "--data", "--data-raw", "--data-binary", "--data-urlencode", "--json", "-w",
            "--write-out", "-A", "--user-agent", "-e", "--referer", "-u", "--user");
    private static final Pattern NUMBER_TOKEN = Pattern.compile("\\b(\\d{1,5})\\b");

    enum SandboxTier {
        FULL_SANDBOX, PARTIAL_SANDBOX, UNSANDBOXED
    }

    record Context(Path workdir, PathValidator paths, SandboxTier tier, SandboxMode sandboxMode, boolean enforceScope) {
    }

    record Evaluation(boolean readOnly, boolean trackChanges, String hostInstallReason, String confirmReason,
        List<String> allCommandNames, String error) {
        static Evaluation error(String message) {
            return new Evaluation(false, false, null, null, List.of(), message);
        }
    }

    private record ScopeFrame(int scopeId, Path workdir) {
    }

    private static final class EvalState {
        final PilotNativeShell.ShellInspection ast;
        final Context ctx;
        final Map<String, List<String>> bindings;
        final AgentScope scope;
        final boolean readOnlyEnforced;
        final List<ScopeFrame> scopeStack = new ArrayList<>();
        Path rootWorkdir;
        Path activeWorkdir;
        boolean readOnly = true;
        boolean trackChanges;
        int verifiedSourceOrExecCount;
        String hostInstallReason;
        String confirmReason;
        final List<List<String>> effectiveTokensList = new ArrayList<>();
        final List<String> allCommandNames = new ArrayList<>();

        EvalState(PilotNativeShell.ShellInspection ast, Context ctx) {
            this.ast = ast;
            this.ctx = ctx;
            this.bindings = collectStaticBindings(ast);
            this.scope = ctx.enforceScope() ? ctx.paths().scope() : null;
            this.readOnlyEnforced = ctx.sandboxMode() == SandboxMode.READ_ONLY || (scope != null && !scope.writable());
            this.rootWorkdir = ctx.workdir();
            this.activeWorkdir = ctx.workdir();
        }

        void syncSubshellScope(List<Integer> targetScope) {
            List<Integer> desired = targetScope == null ? List.of() : targetScope;
            int common = 0;
            while (common < scopeStack.size() && common < desired.size()
                && scopeStack.get(common).scopeId() == desired.get(common)) {
                common++;
            }
            while (scopeStack.size() > common) {
                scopeStack.removeLast();
            }
            Path base = scopeStack.isEmpty() ? rootWorkdir : scopeStack.getLast().workdir();
            for (int i = common; i < desired.size(); i++) {
                scopeStack.add(new ScopeFrame(desired.get(i), base));
            }
            activeWorkdir = scopeStack.isEmpty() ? rootWorkdir : scopeStack.getLast().workdir();
        }

        void setCurrentWorkdir(Path nextDir) {
            activeWorkdir = nextDir;
            if (scopeStack.isEmpty()) {
                rootWorkdir = nextDir;
            } else {
                int last = scopeStack.size() - 1;
                scopeStack.set(last, new ScopeFrame(scopeStack.get(last).scopeId(), nextDir));
            }
        }
    }

    private ShellAstPolicyEvaluator() {
    }

    static Evaluation evaluate(PilotNativeShell.ShellInspection ast, Context ctx) {
        String err = checkStructuralInvariants(ast);
        err = err != null ? err : checkAssignments(ast.assignments(), ctx);
        if (err != null) {
            return Evaluation.error(err);
        }
        EvalState state = new EvalState(ast, ctx);
        err = checkRedirects(state);
        if (err != null) {
            return Evaluation.error(err);
        }
        for (PilotNativeShell.ExtractedCommand cmd : state.ast.commands()) {
            if (!cmd.argv().isEmpty()) {
                state.syncSubshellScope(cmd.subshellScope());
                String rawLeaf = CommandPolicy.leaf(cmd.argv().getFirst());
                state.allCommandNames.add(rawLeaf);
                err = "cd".equals(rawLeaf) ? handleCdCommand(state, cmd, state.ast.commands().size() == 1)
                    : checkSingleCommand(state, cmd);
                if (err != null) {
                    return Evaluation.error(err);
                }
            }
        }
        if (ast.hasEvalOrSource() && state.verifiedSourceOrExecCount == 0) {
            return Evaluation.error("禁止通过 eval / Invoke-Expression / 动态点源执行代码");
        }
        if (state.hostInstallReason != null && ctx.tier() != SandboxTier.UNSANDBOXED) {
            return evaluate(ast, new Context(ctx.workdir(), ctx.paths(), SandboxTier.UNSANDBOXED, ctx.sandboxMode(),
                ctx.enforceScope()));
        }
        state.confirmReason = state.confirmReason != null ? state.confirmReason
            : CommandRiskGuard.confirmChainReason(state.effectiveTokensList);
        state.readOnly &= state.confirmReason == null;
        return new Evaluation(state.readOnly, state.trackChanges, state.hostInstallReason, state.confirmReason,
            List.copyOf(state.allCommandNames), null);
    }

    private static String checkStructuralInvariants(PilotNativeShell.ShellInspection ast) {
        if (ast == null || !ast.parsed() || ast.depthExceeded() || ast.hasSyntaxError()) {
            return "命令语法结构过深、不完整或存在语法错误，已拒绝执行";
        }
        if (ast.hasBackground() || ast.hasDynamicCommandName()) {
            return ast.hasBackground() ? "不支持单个 & 或后台作业语法；后台运行请用 background=true" : "禁止动态命令名（$CMD / $(...) 充当可执行文件）";
        }
        if (ast.hasUnsafeAnsiCString() || ast.hasUnsafeDotnetCall()) {
            return ast.hasUnsafeAnsiCString() ? "命令包含不安全的 ANSI-C 转义字符串（$'...'），仅允许纯空白分隔符（如 $'\\t'）"
                : "禁止通过 PowerShell .NET 静态方法调用绕过安全边界";
        }
        if (ast.commands().isEmpty() || ast.commands().size() > MAX_COMMANDS) {
            return ast.commands().isEmpty() ? "命令为空" : "单次最多执行 " + MAX_COMMANDS + " 条命令，请拆开执行";
        }
        return ast.commands().stream().anyMatch(c -> c.argv().size() > MAX_ARGV) ? "参数过多（上限 " + MAX_ARGV + " 个）" : null;
    }

    private static String checkAssignments(List<PilotNativeShell.EnvAssignment> assignments, Context ctx) {
        for (PilotNativeShell.EnvAssignment assign : assignments) {
            String name = assign.name() == null ? "" : assign.name().strip();
            if (name.isEmpty()) {
                continue;
            }
            if ("PATH".equalsIgnoreCase(name)) {
                if ("unset".equals(assign.scope())) {
                    return "禁止取消设置 PATH";
                }
                if (ctx.tier() == SandboxTier.UNSANDBOXED
                    || !CommandPolicy.isSafePathUpdate(assign.value(), ctx.workdir(), ctx.paths())) {
                    return "禁止将 PATH 修改为非受信任目录：" + assign.value();
                }
            } else {
                String problem = CommandPolicy.unsafeEnv(name);
                if (problem != null) {
                    return problem;
                }
            }
        }
        return null;
    }

    static boolean isSafePathUpdate(String rawValue) {
        return CommandPolicy.isSafePathUpdate(rawValue, null, null);
    }

    private static Map<String, List<String>> collectStaticBindings(PilotNativeShell.ShellInspection ast) {
        Map<String, List<String>> bindings = new LinkedHashMap<>();
        Set<String> poisoned = new LinkedHashSet<>();
        for (PilotNativeShell.LoopBinding loop : ast.loopBindings()) {
            if (loop.varName() == null || loop.varName().isBlank()) {
                continue;
            }
            if (!loop.hasDynamicItem() && !loop.items().isEmpty()
                && loop.items().stream().noneMatch(ShellAstPolicyEvaluator::hasDynamicSyntax)) {
                bindings.computeIfAbsent(loop.varName(), ignored -> new ArrayList<>()).addAll(loop.items());
            } else {
                poisoned.add(loop.varName());
            }
        }
        for (PilotNativeShell.EnvAssignment assign : ast.assignments()) {
            if (assign.name() == null || assign.name().isBlank() || "unset".equals(assign.scope())) {
                continue;
            }
            if (assign.dynamicValue() || hasDynamicSyntax(assign.value())) {
                poisoned.add(assign.name());
            } else {
                bindings.computeIfAbsent(assign.name(), ignored -> new ArrayList<>()).add(assign.value());
            }
        }
        poisoned.forEach(bindings::remove);
        return bindings;
    }

    private static String checkRedirects(EvalState state) {
        for (PilotNativeShell.ExtractedRedirect redir : state.ast.redirects()) {
            boolean write = "write".equals(redir.kind());
            if (!write && !"read".equals(redir.kind())) {
                continue;
            }
            if (write && state.readOnlyEnforced) {
                return state.scope != null && !state.scope.writable() ? "只读任务不允许输出重定向写文件" : "只读沙箱模式不允许输出重定向写文件";
            }
            if (write) {
                state.readOnly = false;
                state.trackChanges = true;
            }
            List<String> targets = !redir.dynamicTarget() && !hasDynamicSyntax(redir.target()) ? List.of(redir.target())
                : expandStaticVars(redir.target(), state.bindings);
            if (targets == null) {
                if (state.ctx.tier() != SandboxTier.FULL_SANDBOX) {
                    return (write ? "非完整沙箱下禁止动态路径输出重定向：" : "非完整沙箱下禁止动态路径输入重定向：") + redir.target();
                }
                continue;
            }
            for (String concrete : targets) {
                String err = validateConcreteRedirect(state, redir.operator(), concrete, write);
                if (err != null) {
                    return err;
                }
            }
        }
        return null;
    }

    private static String validateConcreteRedirect(EvalState state, String operator, String target, boolean write) {
        if (RunCommandTool.isNullDeviceRedirect(target)) {
            return null;
        }
        if (state.confirmReason == null && SensitiveFileGuard.isSensitivePath(target)) {
            state.confirmReason = "高危命令需二次确认：" + (write ? "重定向输出目标" : "输入重定向源文件") + "属于疑似敏感凭据或密钥文件（" + target + "）";
        }
        boolean stderr = write && operator != null && operator.startsWith("2");
        if ((!write || stderr) && CurlCommandPolicy.isSafeTempFile(target)) {
            return null;
        }
        try {
            String full = state.ctx.workdir().resolve(target).toString();
            Path resolved = write ? state.ctx.paths().resolveWritable(full) : state.ctx.paths().resolve(full);
            return Files.isDirectory(resolved) ? (write ? "输出重定向目标不能是目录：" : "输入重定向源文件不能是目录：") + target : null;
        } catch (RuntimeException e) {
            return !write ? "输入重定向源文件必须在工作区或临时目录内：" + target
                : (stderr ? "标准错误重定向目标必须在工作区或临时目录内：" : "输出重定向必须写在工作区内：") + target;
        }
    }

    private static String handleCdCommand(EvalState state, PilotNativeShell.ExtractedCommand cmd, boolean single) {
        if (single) {
            return "cd 只能写成命令开头的 \"cd 目录 && 命令\"；目录不会保留到下一次调用，请改用 workdir 参数";
        }
        int targetIndex = extractCdTargetIndex(cmd.argv());
        String rawTarget = targetIndex > 0 ? cmd.argv().get(targetIndex) : "";
        boolean hasExp = targetIndex > 0 && tokenHasExpansion(cmd, cmd.argv(), targetIndex);
        List<String> targets = rawTarget.isBlank() ? null : (hasExp && hasDynamicSyntax(rawTarget)
            ? expandStaticVars(rawTarget, state.bindings) : List.of(rawTarget));
        if (targets == null || targets.isEmpty()) {
            return "cd 目标无效：目录必须落在工作区内（" + rawTarget + "）";
        }
        Path nextDir = state.activeWorkdir;
        for (String item : targets) {
            if (item.isBlank() || "-".equals(item) || item.startsWith("~")) {
                return "cd 目标无效：目录必须落在工作区内（" + item + "）";
            }
            try {
                Path resolved = state.ctx.paths().resolve(state.activeWorkdir.resolve(item).toString());
                if (Files.exists(resolved) && !Files.isDirectory(resolved)) {
                    return "cd 目标不是目录：" + item;
                }
                nextDir = resolved;
            } catch (RuntimeException e) {
                return "cd 目标无效：" + e.getMessage();
            }
        }
        if (state.scope != null && !state.scope.allowsCommandArgs(cmd.argv())) {
            return state.scope.commandHint(String.join(" ", cmd.argv()));
        }
        state.setCurrentWorkdir(nextDir);
        return null;
    }

    static int extractCdTargetIndex(List<String> argv) {
        return CommandPolicy.extractCdTargetIndex(argv);
    }

    private static String checkSingleCommand(EvalState state, PilotNativeShell.ExtractedCommand cmd) {
        CommandPolicy.Unwrapped unwrapped = CommandPolicy.unwrapWrappers(cmd.argv());
        if (unwrapped.error() != null) {
            return unwrapped.error();
        }
        CommandPolicy.ChdirResolution chdir =
            CommandPolicy.resolveEnvChdirs(unwrapped.chdirs(), state.activeWorkdir, state.ctx.paths(), state.bindings);
        if (chdir.error() != null) {
            return chdir.error();
        }
        Path cmdWorkdir = chdir.workdir();
        String xargsErr = CommandPolicy.checkXargs(unwrapped, cmdWorkdir, state.ctx.paths(), state.effectiveTokensList);
        if (xargsErr != null) {
            return xargsErr;
        }
        List<String> effective = unwrapped.tokens().isEmpty() ? cmd.argv() : unwrapped.tokens();
        String leaf = CommandPolicy.leaf(effective.getFirst());
        state.allCommandNames.add(leaf);
        state.effectiveTokensList.add(effective);
        String evalKind = cmd.evalKind() == null ? "" : cmd.evalKind();
        if ("eval".equals(evalKind) || EVAL_COMMANDS.contains(leaf)) {
            return "禁止通过 " + leaf + " 动态求值执行命令";
        }
        if ("source".equals(evalKind) || SOURCE_COMMANDS.contains(leaf)) {
            String err = checkSourceCommand(state, cmd, effective, cmdWorkdir);
            if (err != null) {
                return err;
            }
            state.verifiedSourceOrExecCount++;
            state.readOnly = false;
            state.trackChanges = true;
            return null;
        }
        if ("exec".equals(evalKind)) {
            state.verifiedSourceOrExecCount++;
        }
        String err = checkHardRedlines(state, cmd, effective, leaf, cmdWorkdir);
        if (err == null && state.ctx.tier() == SandboxTier.UNSANDBOXED && cmd.inSubstitution()
            && !CommandPolicy.readOnly(effective)) {
            err = "非沙箱环境下禁止在命令替换 $(...) / <(...) 中执行变更命令：" + leaf;
        }
        err = err != null ? err : checkPolicyAndArguments(state, cmd, effective, leaf, cmdWorkdir);
        if (err == null) {
            updateReadOnlyAndTracking(state, cmd.argv(), effective, leaf);
        }
        return err;
    }

    private static String checkSourceCommand(EvalState state, PilotNativeShell.ExtractedCommand cmd,
        List<String> effective, Path cmdWorkdir) {
        if (state.ctx.tier() != SandboxTier.FULL_SANDBOX || state.ctx.sandboxMode() != SandboxMode.WORKSPACE_WRITE
            || state.readOnlyEnforced) {
            return "仅完整 OS 沙箱工作区可写模式允许 source / . 加载工作区内脚本";
        }
        String target = effective.size() >= 2 ? effective.get(1) : "";
        if (cmd.hasExpansion() || target.isBlank() || target.startsWith("~") || hasDynamicSyntax(target)) {
            return "source / . 仅允许加载工作区内的静态非敏感脚本：" + target;
        }
        if (SensitiveFileGuard.isSensitivePath(target)) {
            return "禁止通过 source / . 加载疑似敏感凭据文件：" + target;
        }
        try {
            state.ctx.paths().resolve(cmdWorkdir.resolve(target).toString());
            return null;
        } catch (RuntimeException e) {
            return "source / . 仅允许加载工作区内的脚本：" + target;
        }
    }

    private static String checkHardRedlines(EvalState state, PilotNativeShell.ExtractedCommand cmd,
        List<String> effective, String leaf, Path cmdWorkdir) {
        if (ELEVATION_COMMANDS.contains(leaf)) {
            return "禁止提权，请在工作区内直接运行命令";
        }
        String err = CommandRiskGuard.blockedShellInline(effective, cmd.heredocBody());
        err = err != null ? err : CommandRiskGuard.blockedScriptInline(effective, cmd.heredocBody());
        err = err != null ? err
            : CommandRiskGuard.blockedDelete(effective, cmdWorkdir, state.ctx.paths(), state.bindings);
        err = err != null || cmd.rawArgv().isEmpty() || cmd.rawArgv().equals(effective) ? err
            : CommandRiskGuard.blockedDelete(cmd.rawArgv(), cmdWorkdir, state.ctx.paths(), state.bindings);
        err = err != null ? err : SelfProtection.check(effective, cmd.heredocBody());
        return err != null ? err
            : (KILL_COMMANDS.contains(leaf) ? checkDynamicKillGuard(cmd, effective, state.ast) : null);
    }

    private static String checkDynamicKillGuard(PilotNativeShell.ExtractedCommand cmd, List<String> effective,
        PilotNativeShell.ShellInspection ast) {
        for (String arg : effective.subList(1, effective.size())) {
            String lower = arg.toLowerCase(Locale.ROOT);
            if (lower.contains("$ppid") || lower.contains("${ppid}") || lower.contains("$$")
                || lower.contains("$bashpid")) {
                return "禁止通过 kill 终止 Pilot 自身或其父进程；停止受管后台任务请使用 stop_command";
            }
        }
        if (!cmd.hasExpansion() && !ast.hasCommandSubstitution()) {
            return null;
        }
        Set<Integer> protectedPorts = OsSandbox.protectedLocalPorts();
        boolean hasProcQuery = false;
        boolean mentionsJavaOrPilot = false;
        boolean hasPortQuery = false;
        boolean hitsProtectedPort = false;
        for (PilotNativeShell.ExtractedCommand other : ast.commands()) {
            String otherLeaf = other.argv().isEmpty() ? "" : CommandPolicy.leaf(other.argv().getFirst());
            String joined = String.join(" ", other.argv()).toLowerCase(Locale.ROOT);
            hasProcQuery |= PROC_QUERY_COMMANDS.contains(otherLeaf);
            mentionsJavaOrPilot |= "jps".equals(otherLeaf) || joined.contains("java") || joined.contains("pilot")
                || joined.contains("javaw");
            hasPortQuery |= PORT_QUERY_COMMANDS.contains(otherLeaf);
            hitsProtectedPort |= !protectedPorts.isEmpty() && NUMBER_TOKEN.matcher(joined).results()
                .anyMatch(m -> protectedPorts.contains(Integer.parseInt(m.group(1))));
        }
        if (hasProcQuery && mentionsJavaOrPilot) {
            return "禁止通过进程查询组合 kill 终止 Java/Pilot 进程；停止受管后台任务请使用 stop_command";
        }
        return hasPortQuery && hitsProtectedPort ? "禁止通过端口查询组合 kill 终止 Pilot 受保护控制端口进程；停止受管后台任务请使用 stop_command" : null;
    }

    private static String checkPolicyAndArguments(EvalState state, PilotNativeShell.ExtractedCommand cmd,
        List<String> effective, String leaf, Path cmdWorkdir) {
        if (state.scope != null
            && (!state.scope.allowsCommandArgs(cmd.argv()) || !state.scope.allowsCommandArgs(effective))) {
            return state.scope.commandHint(String.join(" ", cmd.argv()));
        }
        String hostInstall = CommandPolicy.hostInstallEscalationReason(effective);
        state.hostInstallReason = state.hostInstallReason != null ? state.hostInstallReason : hostInstall;
        String confirm = CommandPolicy.confirmReason(effective, cmd.heredocBody());
        state.confirmReason = state.confirmReason != null ? state.confirmReason : confirm;
        if (confirm == null) {
            String forbidden = CommandPolicy.forbidden(effective);
            if (forbidden != null) {
                return forbidden;
            }
        }
        if ("curl".equals(leaf)) {
            return checkCurlCommand(state, cmd, effective, cmdWorkdir);
        }
        String err = RunCommandTool.checkPackageDirectory(effective, cmdWorkdir, state.ctx.paths());
        err = err != null ? err : checkCommandArguments(state, cmd, effective, leaf, cmdWorkdir);
        return err != null ? err : checkReadOnlyAndGitRules(state, effective, leaf, cmdWorkdir);
    }

    private static String checkCurlCommand(EvalState state, PilotNativeShell.ExtractedCommand cmd,
        List<String> effective, Path cmdWorkdir) {
        IntPredicate skipData = i -> !tokenHasExpansion(cmd, effective, i)
            || (i > 1 && CURL_INLINE_VALUE_FLAGS.contains(effective.get(i - 1)) && !effective.get(i).startsWith("@"));
        List<List<String>> variants = expandTokenVariants(effective, skipData, state.bindings, false);
        if (variants == null) {
            return "curl：禁止使用未静态绑定到本机回环地址的动态 URL 或文件路径参数";
        }
        for (List<String> variant : variants) {
            String err = CommandPolicy.curl(variant, cmdWorkdir, state.ctx.paths());
            if (err != null) {
                return "curl：" + err;
            }
        }
        return null;
    }

    private static String checkCommandArguments(EvalState state, PilotNativeShell.ExtractedCommand cmd,
        List<String> effective, String leaf, Path cmdWorkdir) {
        if (!CommandPolicy.PATH_CHECKED.contains(leaf)) {
            return CommandPolicy.arguments(effective, cmdWorkdir, state.ctx.paths());
        }
        boolean allowSandboxDot =
            state.ctx.tier() == SandboxTier.FULL_SANDBOX && !CommandPolicy.FILE_MUTATORS.contains(leaf);
        boolean[] nonPathExpr = CommandPolicy.nonPathExpressionMask(leaf, effective);
        IntPredicate skipIndex =
            i -> !tokenHasExpansion(cmd, effective, i) || (i < nonPathExpr.length && nonPathExpr[i]);
        List<List<String>> variants = expandTokenVariants(effective, skipIndex, state.bindings, allowSandboxDot);
        if (variants == null) {
            return leaf + " 的路径参数不能是未静态绑定的动态变量";
        }
        for (List<String> variant : variants) {
            if (state.confirmReason == null) {
                state.confirmReason = CommandPolicy.confirmReason(variant, cmd.heredocBody());
            }
            String err = CommandPolicy.arguments(variant, cmdWorkdir, state.ctx.paths());
            if (err != null) {
                return err;
            }
        }
        return null;
    }

    private static boolean tokenHasExpansion(PilotNativeShell.ExtractedCommand cmd, List<String> effective, int idx) {
        if (cmd != null && cmd.argHasExpansion() != null && cmd.argHasExpansion().size() == cmd.argv().size()) {
            int offset = cmd.argv().size() - effective.size();
            if (offset >= 0 && offset + idx < cmd.argHasExpansion().size()
                && cmd.argv().subList(offset, cmd.argv().size()).equals(effective)) {
                return Boolean.TRUE.equals(cmd.argHasExpansion().get(offset + idx));
            }
        }
        return idx >= 0 && idx < effective.size() && hasDynamicSyntax(effective.get(idx));
    }

    private static List<List<String>> expandTokenVariants(List<String> tokens, IntPredicate skipIndex,
        Map<String, List<String>> bindings, boolean allowUnboundDot) {
        List<List<String>> results = List.of(tokens);
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (!hasDynamicSyntax(tok) || skipIndex.test(i)) {
                continue;
            }
            List<String> expanded = expandStaticVars(tok, bindings);
            if (expanded == null && !allowUnboundDot) {
                return null;
            }
            results = substituteTokenAt(results, i, expanded == null ? List.of(".") : expanded);
            if (results == null) {
                return null;
            }
        }
        return results;
    }

    private static List<List<String>> substituteTokenAt(List<List<String>> base, int idx, List<String> values) {
        List<List<String>> next = new ArrayList<>();
        for (List<String> row : base) {
            for (String value : values) {
                if (next.size() >= CommandPolicy.MAX_STATIC_EXPANDED) {
                    return null;
                }
                List<String> copy = new ArrayList<>(row);
                copy.set(idx, value);
                next.add(copy);
            }
        }
        return next;
    }

    private static String checkReadOnlyAndGitRules(EvalState state, List<String> effective, String leaf,
        Path cmdWorkdir) {
        if ("git".equals(leaf)) {
            int subIdx = CommandRiskGuard.gitSubcommandIndex(effective);
            String sub = subIdx > 0 ? effective.get(subIdx).toLowerCase(Locale.ROOT) : "";
            if (!CommandPolicy.GIT_READONLY.contains(sub)) {
                if (state.readOnlyEnforced) {
                    return state.scope != null && !state.scope.writable() ? "只读任务不允许 git " + sub + "，改动请通过沙箱写工具提交"
                        : "只读沙箱模式不允许 git " + sub;
                }
                if (CommandPolicy.GIT_WRITE.contains(sub)) {
                    return RunCommandTool.checkGitWrite(effective, sub, subIdx, cmdWorkdir, state.ctx.paths());
                }
            }
        }
        if (state.readOnlyEnforced
            && (CommandPolicy.FILE_MUTATORS.contains(leaf) || DELETE_EXECUTABLES.contains(leaf))) {
            return "只读任务不允许 " + leaf + "，改动请通过沙箱写工具提交";
        }
        return null;
    }

    private static void updateReadOnlyAndTracking(EvalState state, List<String> rawTokens, List<String> effective,
        String leaf) {
        boolean isReadOnlyCmd = CommandPolicy.readOnly(rawTokens) && CommandPolicy.readOnly(effective);
        state.readOnly &= isReadOnlyCmd;
        boolean inspectionFlag = rawTokens.size() == 2 && CommandPolicy.INSPECTION_FLAGS.contains(rawTokens.get(1))
            && CommandPolicy.isSafeInspectionFlagCall(rawTokens.getFirst(), CommandPolicy.leaf(rawTokens.getFirst()),
                rawTokens.get(1));
        boolean gitReadOnly =
            "git".equals(leaf) && CommandRiskGuard.gitSubcommandIndex(effective) > 0 && CommandPolicy.GIT_READONLY
                .contains(effective.get(CommandRiskGuard.gitSubcommandIndex(effective)).toLowerCase(Locale.ROOT));
        if (!isReadOnlyCmd && !inspectionFlag && !gitReadOnly && !CommandPolicy.INSPECTION.contains(leaf)
            && !"curl".equals(leaf)) {
            state.trackChanges = true;
        }
    }

    static List<String> expandStaticVars(String raw, Map<String, List<String>> bindings) {
        return CommandPolicy.expandStaticVars(raw, bindings);
    }

    private static boolean hasDynamicSyntax(String value) {
        return CommandPolicy.hasDynamicSyntax(value);
    }
}
