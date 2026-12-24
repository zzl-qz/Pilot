package com.pilot.core.tool.command;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.nativebridge.PilotNativeShell;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import lombok.Getter;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * 基于 Rust {@code tree-sitter-bash} / {@code tree-sitter-powershell} 结构化 AST 的命令安全策略评估器：
 * 在三档沙箱强度下统一执行全部不可绕过安全红线，同时放行真实 Shell 语法
 */
final class ShellAstPolicyEvaluator {

    private static final Set<String> EVAL_COMMANDS = Set.of(
            "eval", "iex", "invoke-expression", "invoke-command", "icm", "invoke-scriptblock");
    private static final Set<String> SOURCE_COMMANDS = Set.of("source", ".");
    private static final Set<String> ELEVATION_COMMANDS = Set.of("sudo", "su", "doas", "pkexec", "runas", "gsudo");
    private static final Set<String> KILL_COMMANDS = Set.of("kill", "pkill", "killall", "taskkill", "stop-process");
    private static final Set<String> DELETE_EXECUTABLES = Set.of(
            "rm", "rmdir", "del", "erase", "unlink", "rd", "remove-item", "ri");
    private static final Set<String> CURL_INLINE_VALUE_FLAGS = Set.of(
            "-H", "--header", "-d", "--data", "--data-raw", "--data-binary", "--data-urlencode", "--json", "-w",
            "--write-out", "-A", "--user-agent", "-e", "--referer", "-u", "--user");

    enum SandboxTier {
        FULL_SANDBOX, PARTIAL_SANDBOX, UNSANDBOXED
    }

    record Context(Path workdir, PathValidator paths, SandboxTier tier, SandboxMode sandboxMode,
                   boolean enforceScope) {
    }

    record Evaluation(boolean readOnly, boolean trackChanges, String hostInstallReason, String confirmReason,
                      List<String> allCommandNames, String error) {
        static Evaluation error(String message) {
            return new Evaluation(false, false, null, null, List.of(), message);
        }
    }

    @Getter
    private static class ScopeFrame {

        private final int scopeId; // 子 shell 作用域编号
        private final Path workdir; // 当前作用域生效的工作目录

        private ScopeFrame(int scopeId, Path workdir) {
            this.scopeId = scopeId;
            this.workdir = workdir;
        }
    }

    static class EvalState {

        final PilotNativeShell.ShellInspection ast; // 原始 AST 解析结果
        final Context ctx; // 沙箱与工作区评估上下文
        final Map<String, List<String>> bindings; // 静态变量与循环绑定表
        final AgentScope scope; // 可选代理权限范围
        final boolean readOnlyEnforced; // 是否处于强制只读约束
        final List<ScopeFrame> scopeStack = new ArrayList<>(); // 子 shell 工作目录栈
        Path rootWorkdir; // 顶层工作目录
        Path activeWorkdir; // 当前生效工作目录
        boolean readOnly = true; // 整段脚本是否保持只读
        boolean trackChanges; // 是否需要做文件变更快照追踪
        int verifiedSourceOrExecCount; // 已校验通过的 source / exec 计数
        String hostInstallReason; // 命中宿主机包管理脱沙箱原因
        String confirmReason; // 命中强制二次确认原因
        final List<List<String>> effectiveTokensList = new ArrayList<>(); // 各段解包后的有效命令词数组
        final List<String> allCommandNames = new ArrayList<>(); // 出现过的全部命令名（供构建环境自愈使用）

        EvalState(PilotNativeShell.ShellInspection ast, Context ctx) {
            this.ast = ast;
            this.ctx = ctx;
            this.bindings = ShellAstPolicyChecks.collectStaticBindings(ast);
            this.scope = ctx.enforceScope() ? ctx.paths().scope() : null;
            this.readOnlyEnforced = ctx.sandboxMode() == SandboxMode.READ_ONLY
                    || (scope != null && !scope.writable());
            this.rootWorkdir = ctx.workdir();
            this.activeWorkdir = ctx.workdir();
        }

        // 同步子 shell 作用域栈：退出子 shell 时弹栈还原外层目录，进入新子 shell 时继承当前目录
        void syncSubshellScope(List<Integer> targetScope) {
            List<Integer> desired = targetScope == null ? List.of() : targetScope;
            // 找到新旧作用域的公共前缀，弹出已经离开的子 shell，再把新进的子 shell 压栈
            int common = 0;
            while (common < scopeStack.size() && common < desired.size()
                    && scopeStack.get(common).getScopeId() == desired.get(common)) {
                common++;
            }
            while (scopeStack.size() > common) {
                scopeStack.removeLast();
            }
            Path base = scopeStack.isEmpty() ? rootWorkdir : scopeStack.getLast().getWorkdir();
            for (int i = common; i < desired.size(); i++) {
                scopeStack.add(new ScopeFrame(desired.get(i), base));
            }
            activeWorkdir = scopeStack.isEmpty() ? rootWorkdir : scopeStack.getLast().getWorkdir();
        }

        // 更新当前作用域的工作目录（子 shell 内的 cd 只影响栈顶，不污染外层目录）
        void setCurrentWorkdir(Path nextDir) {
            activeWorkdir = nextDir;
            if (scopeStack.isEmpty()) {
                rootWorkdir = nextDir;
            } else {
                int last = scopeStack.size() - 1;
                scopeStack.set(last, new ScopeFrame(scopeStack.get(last).getScopeId(), nextDir));
            }
        }
    }

    private ShellAstPolicyEvaluator() {
    }

    /**
     * 对结构化 Shell AST 执行完整安全策略评估，返回只读性、变更追踪、审批原因或拒绝错误
     */
    static Evaluation evaluate(PilotNativeShell.ShellInspection ast, Context ctx) {
        String err = ShellAstPolicyChecks.checkStructuralInvariants(ast);
        err = err != null ? err : ShellAstPolicyChecks.checkAssignments(ast.assignments(), ctx);
        if (err != null) {
            return Evaluation.error(err);
        }

        EvalState state = new EvalState(ast, ctx);
        err = ShellAstPolicyChecks.checkRedirects(state);
        if (err != null) {
            return Evaluation.error(err);
        }

        // 逐条评估 AST 提取出的命令节点，并同步子 shell 工作目录栈
        for (PilotNativeShell.ExtractedCommand cmd : state.ast.commands()) {
            if (cmd.argv().isEmpty()) continue;
            state.syncSubshellScope(cmd.subshellScope());
            String rawLeaf = CommandPolicy.leaf(cmd.argv().getFirst());
            state.allCommandNames.add(rawLeaf);
            err = "cd".equals(rawLeaf)
                    ? ShellAstPolicyChecks.handleCdCommand(state, cmd, state.ast.commands().size() == 1)
                    : checkSingleCommand(state, cmd);
            if (err != null) return Evaluation.error(err);
        }

        if (ast.hasEvalOrSource() && state.verifiedSourceOrExecCount == 0) {
            return Evaluation.error("禁止通过 eval / Invoke-Expression / 动态点源执行代码");
        }

        // 触发宿主机包管理脱沙箱时，按无沙箱档位重新复核全链路红线
        if (state.hostInstallReason != null && ctx.tier() != SandboxTier.UNSANDBOXED) {
            return evaluate(ast, new Context(ctx.workdir(), ctx.paths(), SandboxTier.UNSANDBOXED,
                    ctx.sandboxMode(), ctx.enforceScope()));
        }

        state.confirmReason = state.confirmReason != null
                ? state.confirmReason
                : CommandRiskGuard.confirmChainReason(state.effectiveTokensList);
        state.readOnly &= state.confirmReason == null;
        return new Evaluation(state.readOnly, state.trackChanges, state.hostInstallReason, state.confirmReason,
                List.copyOf(state.allCommandNames), null);
    }

    static boolean isSafePathUpdate(String rawValue) {
        return CommandPolicy.isSafePathUpdate(rawValue, null, null);
    }

    static int extractCdTargetIndex(List<String> argv) {
        return CommandPolicy.extractCdTargetIndex(argv);
    }

    static List<String> expandStaticVars(String raw, Map<String, List<String>> bindings) {
        return CommandPolicy.expandStaticVars(raw, bindings);
    }

    // 评估单条 AST 命令节点：拆包装器 -> 校验 env -C 和 xargs -> 拦 eval/source -> 跑硬红线与参数边界 -> 更新只读/追踪态
    private static String checkSingleCommand(EvalState state, PilotNativeShell.ExtractedCommand cmd) {
        // 1. 剥离 env/nice/timeout/xargs 等包装壳，算出实际工作目录并检查 xargs 动态输入安全
        CommandPolicy.Unwrapped unwrapped = CommandPolicy.unwrapWrappers(cmd.argv());
        if (unwrapped.error() != null) {
            return unwrapped.error();
        }
        CommandPolicy.ChdirResolution chdir = CommandPolicy.resolveEnvChdirs(
                unwrapped.chdirs(), state.activeWorkdir, state.ctx.paths(), state.bindings);
        if (chdir.error() != null) {
            return chdir.error();
        }
        Path cmdWorkdir = chdir.workdir();
        String xargsErr = CommandPolicy.checkXargs(unwrapped, cmdWorkdir, state.ctx.paths(), state.effectiveTokensList);
        if (xargsErr != null) {
            return xargsErr;
        }

        // 2. 登记真实命令并拦住 eval；source 仅允许完整沙箱下加载工作区内静态脚本
        List<String> effective = unwrapped.tokens().isEmpty() ? cmd.argv() : unwrapped.tokens();
        String leaf = CommandPolicy.leaf(effective.getFirst());
        state.allCommandNames.add(leaf);
        state.effectiveTokensList.add(effective);

        String evalKind = cmd.evalKind() == null ? "" : cmd.evalKind();
        if ("eval".equals(evalKind) || EVAL_COMMANDS.contains(leaf)) {
            return "禁止通过 " + leaf + " 动态求值执行命令";
        }
        if ("source".equals(evalKind) || SOURCE_COMMANDS.contains(leaf)) {
            String err = ShellAstPolicyChecks.checkSourceCommand(state, cmd, effective, cmdWorkdir);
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

        // 3. 依次跑不可绕过硬红线、无沙箱命令替换写保护、以及策略/参数边界校验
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

    // 不可绕过硬红线：提权、内联 shell/脚本越权、越界删文件、自保护与动态 kill 守卫
    private static String checkHardRedlines(EvalState state, PilotNativeShell.ExtractedCommand cmd,
                                            List<String> effective, String leaf, Path cmdWorkdir) {
        if (ELEVATION_COMMANDS.contains(leaf)) {
            return "禁止提权，请在工作区内直接运行命令";
        }
        // 顺次排查内联脚本、删文件红线（拆壳后和原始 rawArgv 都要查防绕过）以及杀 Pilot 自身
        String err = CommandRiskGuard.blockedShellInline(effective, cmd.heredocBody());
        err = err != null ? err : CommandRiskGuard.blockedScriptInline(effective, cmd.heredocBody());
        err = err != null ? err
                : CommandRiskGuard.blockedDelete(effective, cmdWorkdir, state.ctx.paths(), state.bindings);
        err = err != null || cmd.rawArgv().isEmpty() || cmd.rawArgv().equals(effective) ? err
                : CommandRiskGuard.blockedDelete(cmd.rawArgv(), cmdWorkdir, state.ctx.paths(), state.bindings);
        err = err != null ? err : SelfProtection.check(effective, cmd.heredocBody());
        return err != null ? err
                : (KILL_COMMANDS.contains(leaf)
                        ? ShellAstPolicyChecks.checkDynamicKillGuard(cmd, effective, state.ast)
                        : null);
    }

    // 依次校验子代理范围、脱沙箱/二次确认/禁用清单、curl 专项规则、参数路径与 git/只读约束
    private static String checkPolicyAndArguments(EvalState state, PilotNativeShell.ExtractedCommand cmd,
                                                  List<String> effective, String leaf, Path cmdWorkdir) {
        if (state.scope != null
                && (!state.scope.allowsCommandArgs(cmd.argv()) || !state.scope.allowsCommandArgs(effective))) {
            return state.scope.commandHint(String.join(" ", cmd.argv()));
        }
        // 先收集脱沙箱和二次确认标记，再查禁用命令；curl 走专用回环白名单校验
        String hostInstall = CommandPolicy.hostInstallEscalationReason(effective);
        state.hostInstallReason = state.hostInstallReason != null ? state.hostInstallReason : hostInstall;
        String confirm = CommandPolicy.confirmReason(effective, cmd.heredocBody());
        state.confirmReason = state.confirmReason != null ? state.confirmReason : confirm;
        String forbidden = confirm == null ? CommandPolicy.forbidden(effective) : null;
        if (forbidden != null) return forbidden;
        if ("curl".equals(leaf)) {
            return checkCurlCommand(state, cmd, effective, cmdWorkdir);
        }
        String err = RunCommandTool.checkPackageDirectory(effective, cmdWorkdir, state.ctx.paths());
        err = err != null ? err : checkCommandArguments(state, cmd, effective, leaf, cmdWorkdir);
        return err != null ? err : checkReadOnlyAndGitRules(state, effective, leaf, cmdWorkdir);
    }

    // 校验 curl：允许跳过非 @ 文件的纯请求头/正文里的变量展开，但 URL 和文件路径必须能静态展开并过回环校验
    private static String checkCurlCommand(EvalState state, PilotNativeShell.ExtractedCommand cmd,
                                           List<String> effective, Path cmdWorkdir) {
        IntPredicate skipData = i -> !ShellAstPolicyChecks.tokenHasExpansion(cmd, effective, i)
                || (i > 1 && CURL_INLINE_VALUE_FLAGS.contains(effective.get(i - 1))
                        && !effective.get(i).startsWith("@"));
        // 展开所有静态变量组合，逐个用 CurlCommandPolicy 审核
        List<List<String>> variants = ShellAstPolicyChecks.expandTokenVariants(
                effective, skipData, state.bindings, false);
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

    // 对受路径检查约束的命令展开静态变量后逐组审核参数边界，顺手捕捉展开后才暴露的敏感文件二次确认
    private static String checkCommandArguments(EvalState state, PilotNativeShell.ExtractedCommand cmd,
                                                List<String> effective, String leaf, Path cmdWorkdir) {
        if (!CommandPolicy.PATH_CHECKED.contains(leaf)) {
            return CommandPolicy.arguments(effective, cmdWorkdir, state.ctx.paths());
        }
        // 非路径表达式位（如 sed/awk 脚本、grep 模式）允许动态变量；路径位必须展开校验
        boolean allowSandboxDot = state.ctx.tier() == SandboxTier.FULL_SANDBOX
                && !CommandPolicy.FILE_MUTATORS.contains(leaf);
        boolean[] nonPathExpr = CommandPolicy.nonPathExpressionMask(leaf, effective);
        IntPredicate skipIndex = i -> !ShellAstPolicyChecks.tokenHasExpansion(cmd, effective, i)
                || (i < nonPathExpr.length && nonPathExpr[i]);
        List<List<String>> variants = ShellAstPolicyChecks.expandTokenVariants(
                effective, skipIndex, state.bindings, allowSandboxDot);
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

    // 校验 git 子命令与只读模式下的文件修改/删除禁令
    private static String checkReadOnlyAndGitRules(EvalState state, List<String> effective, String leaf,
                                                   Path cmdWorkdir) {
        String gitErr = "git".equals(leaf) ? checkGitCommandRules(state, effective, cmdWorkdir) : null;
        if (gitErr != null) return gitErr;
        if (state.readOnlyEnforced
                && (CommandPolicy.FILE_MUTATORS.contains(leaf) || DELETE_EXECUTABLES.contains(leaf))) {
            return "只读任务不允许 " + leaf + "，改动请通过沙箱写工具提交";
        }
        return null;
    }

    // 校验 git 子命令：只读子命令直接放行，只读模式禁写子命令，常规写子命令再做工作区边界细查
    private static String checkGitCommandRules(EvalState state, List<String> effective, Path cmdWorkdir) {
        int subIdx = CommandRiskGuard.gitSubcommandIndex(effective);
        String sub = subIdx > 0 ? effective.get(subIdx).toLowerCase(Locale.ROOT) : "";
        if (CommandPolicy.GIT_READONLY.contains(sub)) return null;
        if (state.readOnlyEnforced) {
            return state.scope != null && !state.scope.writable()
                    ? "只读任务不允许 git " + sub + "，改动请通过沙箱写工具提交"
                    : "只读沙箱模式不允许 git " + sub;
        }
        if (CommandPolicy.GIT_WRITE.contains(sub)) {
            return RunCommandTool.checkGitWrite(effective, sub, subIdx, cmdWorkdir, state.ctx.paths());
        }
        return null;
    }

    // 根据本条命令是否纯只读/探测/curl，汇总更新整段脚本的 readOnly 与 trackChanges 标志
    private static void updateReadOnlyAndTracking(EvalState state, List<String> rawTokens, List<String> effective,
                                                  String leaf) {
        boolean isReadOnlyCmd = CommandPolicy.readOnly(rawTokens) && CommandPolicy.readOnly(effective);
        state.readOnly &= isReadOnlyCmd;
        boolean inspectionFlag = rawTokens.size() == 2 && CommandPolicy.INSPECTION_FLAGS.contains(rawTokens.get(1))
                && CommandPolicy.isSafeInspectionFlagCall(rawTokens.getFirst(),
                        CommandPolicy.leaf(rawTokens.getFirst()), rawTokens.get(1));
        int gitSubIdx = "git".equals(leaf) ? CommandRiskGuard.gitSubcommandIndex(effective) : -1;
        boolean gitReadOnly = gitSubIdx > 0
                && CommandPolicy.GIT_READONLY.contains(effective.get(gitSubIdx).toLowerCase(Locale.ROOT));
        if (!isReadOnlyCmd && !inspectionFlag && !gitReadOnly && !CommandPolicy.INSPECTION.contains(leaf)
                && !"curl".equals(leaf)) {
            state.trackChanges = true;
        }
    }
}
