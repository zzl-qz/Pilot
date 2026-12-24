package com.pilot.core.tool.command;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.nativebridge.PilotNativeShell;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.command.ShellAstPolicyEvaluator.Context;
import com.pilot.core.tool.command.ShellAstPolicyEvaluator.EvalState;
import com.pilot.core.tool.command.ShellAstPolicyEvaluator.SandboxTier;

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

import lombok.Getter;

/**
 * {@link ShellAstPolicyEvaluator} 的结构与专项安全校验协作者：负责 AST 结构不变量、环境变量赋值、
 * 静态变量绑定收集、重定向边界、cd/source/动态 kill 守卫与参数变量展开
 */
final class ShellAstPolicyChecks {

    private static final int MAX_COMMANDS = 64; // 单次脚本允许的最大命令节点数
    private static final int MAX_ARGV = 512; // 单条命令允许的最大参数词数
    private static final Set<String> PROC_QUERY_COMMANDS = Set.of("ps", "pgrep", "pidof", "jps", "tasklist");
    private static final Set<String> PORT_QUERY_COMMANDS = Set.of("lsof", "fuser", "ss", "netstat");
    private static final Pattern NUMBER_TOKEN = Pattern.compile("\\b(\\d{1,5})\\b");

    @Getter
    private static class CdResolution {

        private final Path dir; // 校验通过的目标工作目录
        private final String error; // 失败错误文案（成功时为 null）

        private CdResolution(Path dir, String error) {
            this.dir = dir;
            this.error = error;
        }
    }

    private ShellAstPolicyChecks() {
    }

    /**
     * 校验 AST 解析状态、深度上限、禁止语法构造与命令/参数数量边界
     */
    static String checkStructuralInvariants(PilotNativeShell.ShellInspection ast) {
        // 先卡死 AST 解析完整性与禁用高危语法（后台 &、动态命令名、ANSI-C 转义、PowerShell .NET 静态调用）
        if (ast == null || !ast.parsed() || ast.depthExceeded() || ast.hasSyntaxError()) {
            return "命令语法结构过深、不完整或存在语法错误，已拒绝执行";
        }
        if (ast.hasBackground() || ast.hasDynamicCommandName()) {
            return ast.hasBackground()
                    ? "不支持单个 & 或后台作业语法；后台运行请用 background=true"
                    : "禁止动态命令名（$CMD / $(...) 充当可执行文件）";
        }
        if (ast.hasUnsafeAnsiCString() || ast.hasUnsafeDotnetCall()) {
            return ast.hasUnsafeAnsiCString()
                    ? "命令包含不安全的 ANSI-C 转义字符串（$'...'），仅允许纯空白分隔符（如 $'\\t'）"
                    : "禁止通过 PowerShell .NET 静态方法调用绕过安全边界";
        }

        // 再卡命令条数和单条参数个数上限，防超长脚本拖垮校验器
        if (ast.commands().isEmpty() || ast.commands().size() > MAX_COMMANDS) {
            return ast.commands().isEmpty() ? "命令为空" : "单次最多执行 " + MAX_COMMANDS + " 条命令，请拆开执行";
        }
        return ast.commands().stream().anyMatch(c -> c.argv().size() > MAX_ARGV)
                ? "参数过多（上限 " + MAX_ARGV + " 个）"
                : null;
    }

    /**
     * 校验脚本内全部环境变量赋值与 PATH 变更是否安全
     */
    static String checkAssignments(List<PilotNativeShell.EnvAssignment> assignments, Context ctx) {
        for (PilotNativeShell.EnvAssignment assign : assignments) {
            String err = checkSingleAssignment(assign, ctx);
            if (err != null) return err;
        }
        return null;
    }

    // 检查单条环境变量赋值：非 PATH 走黑名单，PATH 禁止 unset 且只允许在沙箱内追加受信任目录
    private static String checkSingleAssignment(PilotNativeShell.EnvAssignment assign, Context ctx) {
        String name = assign.name() == null ? "" : assign.name().strip();
        if (name.isEmpty()) return null;
        if (!"PATH".equalsIgnoreCase(name)) return CommandPolicy.unsafeEnv(name);
        if ("unset".equals(assign.scope())) return "禁止取消设置 PATH";
        if (ctx.tier() == SandboxTier.UNSANDBOXED
                || !CommandPolicy.isSafePathUpdate(assign.value(), ctx.workdir(), ctx.paths())) {
            return "禁止将 PATH 修改为非受信任目录：" + assign.value();
        }
        return null;
    }

    /**
     * 收集脚本内纯静态的循环与变量赋值绑定，被动态赋值的变量会被污染标记移除
     */
    static Map<String, List<String>> collectStaticBindings(PilotNativeShell.ShellInspection ast) {
        Map<String, List<String>> bindings = new LinkedHashMap<>();
        Set<String> poisoned = new LinkedHashSet<>();

        // 1. 收集 for x in a b c 这类纯字面循环变量；只要列表里有动态展开就标为污染
        for (PilotNativeShell.LoopBinding loop : ast.loopBindings()) {
            if (loop.varName() == null || loop.varName().isBlank()) {
                continue;
            }
            if (!loop.hasDynamicItem() && !loop.items().isEmpty()
                    && loop.items().stream().noneMatch(CommandPolicy::hasDynamicSyntax)) {
                bindings.computeIfAbsent(loop.varName(), ignored -> new ArrayList<>()).addAll(loop.items());
            } else {
                poisoned.add(loop.varName());
            }
        }

        // 2. 收集静态变量赋值；同一变量哪怕被动态改写过一次，最后也整条删掉防误信旧静态值
        for (PilotNativeShell.EnvAssignment assign : ast.assignments()) {
            if (assign.name() == null || assign.name().isBlank() || "unset".equals(assign.scope())) {
                continue;
            }
            if (assign.dynamicValue() || CommandPolicy.hasDynamicSyntax(assign.value())) {
                poisoned.add(assign.name());
            } else {
                bindings.computeIfAbsent(assign.name(), ignored -> new ArrayList<>()).add(assign.value());
            }
        }
        poisoned.forEach(bindings::remove);
        return bindings;
    }

    /**
     * 校验脚本内所有输入/输出重定向路径边界与只读模式约束
     */
    static String checkRedirects(EvalState state) {
        for (PilotNativeShell.ExtractedRedirect redir : state.ast.redirects()) {
            boolean write = "write".equals(redir.kind());
            if (!write && !"read".equals(redir.kind())) {
                continue;
            }
            // 只读任务/只读沙箱直接禁写重定向；允许写入时同步取消脚本只读态并开启变更追踪
            if (write && state.readOnlyEnforced) {
                return state.scope != null && !state.scope.writable()
                        ? "只读任务不允许输出重定向写文件"
                        : "只读沙箱模式不允许输出重定向写文件";
            }
            if (write) {
                state.readOnly = false;
                state.trackChanges = true;
            }
            // 静态展开重定向目标里的变量；非完整沙箱下遇到未知动态路径直接拒绝
            List<String> targets = !redir.dynamicTarget() && !CommandPolicy.hasDynamicSyntax(redir.target())
                    ? List.of(redir.target())
                    : CommandPolicy.expandStaticVars(redir.target(), state.bindings);
            if (targets == null && state.ctx.tier() != SandboxTier.FULL_SANDBOX) {
                return (write ? "非完整沙箱下禁止动态路径输出重定向：" : "非完整沙箱下禁止动态路径输入重定向：") + redir.target();
            }
            if (targets == null) continue;
            String err = validateConcreteRedirects(state, redir.operator(), targets, write);
            if (err != null) return err;
        }
        return null;
    }

    private static String validateConcreteRedirects(EvalState state, String operator, List<String> targets,
                                                    boolean write) {
        for (String concrete : targets) {
            String err = validateConcreteRedirect(state, operator, concrete, write);
            if (err != null) return err;
        }
        return null;
    }

    // 校验单个具体重定向路径：/dev/null 直接放行，敏感凭据标二次确认，临时文件仅对 stdin/stderr 放行，其余须在工作区内
    private static String validateConcreteRedirect(EvalState state, String operator, String target, boolean write) {
        if (RunCommandTool.isNullDeviceRedirect(target)) {
            return null;
        }
        // 重定向碰了敏感文件时记下二次确认，不能在 AUTO 模式静默读写密钥
        if (state.confirmReason == null && SensitiveFileGuard.isSensitivePath(target)) {
            state.confirmReason = "高危命令需二次确认：" + (write ? "重定向输出目标" : "输入重定向源文件")
                    + "属于疑似敏感凭据或密钥文件（" + target + "）";
        }
        boolean stderr = write && operator != null && operator.startsWith("2");
        if ((!write || stderr) && CurlCommandPolicy.isSafeTempFile(target)) {
            return null;
        }
        // 解析路径并确认既没逃出工作区也没指到目录上
        try {
            String full = state.ctx.workdir().resolve(target).toString();
            Path resolved = write ? state.ctx.paths().resolveWritable(full) : state.ctx.paths().resolve(full);
            return Files.isDirectory(resolved)
                    ? (write ? "输出重定向目标不能是目录：" : "输入重定向源文件不能是目录：") + target
                    : null;
        } catch (RuntimeException e) {
            return !write
                    ? "输入重定向源文件必须在工作区或临时目录内：" + target
                    : (stderr ? "标准错误重定向目标必须在工作区或临时目录内：" : "输出重定向必须写在工作区内：") + target;
        }
    }

    /**
     * 校验 cd 命令目标目录落在工作区内，并推进当前作用域的工作目录状态
     */
    static String handleCdCommand(EvalState state, PilotNativeShell.ExtractedCommand cmd, boolean single) {
        // 单独一条 cd 对下次调用无效，直接提示改用 workdir 参数
        if (single) {
            return "cd 只能写成命令开头的 \"cd 目录 && 命令\"；目录不会保留到下一次调用，请改用 workdir 参数";
        }
        // 展开目标目录里的静态变量（未绑定变量直接判非法）
        int targetIndex = CommandPolicy.extractCdTargetIndex(cmd.argv());
        String rawTarget = targetIndex > 0 ? cmd.argv().get(targetIndex) : "";
        boolean hasExp = targetIndex > 0 && tokenHasExpansion(cmd, cmd.argv(), targetIndex);
        List<String> targets = rawTarget.isBlank()
                ? null
                : (hasExp && CommandPolicy.hasDynamicSyntax(rawTarget)
                        ? CommandPolicy.expandStaticVars(rawTarget, state.bindings)
                        : List.of(rawTarget));
        if (targets == null || targets.isEmpty()) {
            return "cd 目标无效：目录必须落在工作区内（" + rawTarget + "）";
        }

        // 逐个校验候选目标落在工作区内，再推进当前子 shell 作用域的 activeWorkdir
        Path nextDir = state.activeWorkdir;
        for (String item : targets) {
            CdResolution step = resolveCdTarget(state, item);
            if (step.getError() != null) return step.getError();
            nextDir = step.getDir();
        }
        if (state.scope != null && !state.scope.allowsCommandArgs(cmd.argv())) {
            return state.scope.commandHint(String.join(" ", cmd.argv()));
        }
        state.setCurrentWorkdir(nextDir);
        return null;
    }

    // 解析单个 cd 目标：拦截 cd - / cd ~ 和普通文件，确保落在工作区内
    private static CdResolution resolveCdTarget(EvalState state, String item) {
        if (item.isBlank() || "-".equals(item) || item.startsWith("~")) {
            return new CdResolution(null, "cd 目标无效：目录必须落在工作区内（" + item + "）");
        }
        try {
            Path resolved = state.ctx.paths().resolve(state.activeWorkdir.resolve(item).toString());
            if (Files.exists(resolved) && !Files.isDirectory(resolved)) {
                return new CdResolution(null, "cd 目标不是目录：" + item);
            }
            return new CdResolution(resolved, null);
        } catch (RuntimeException e) {
            return new CdResolution(null, "cd 目标无效：" + e.getMessage());
        }
    }

    /**
     * 校验 source / . 仅在完整沙箱工作区可写模式下加载工作区内静态非敏感脚本
     */
    static String checkSourceCommand(EvalState state, PilotNativeShell.ExtractedCommand cmd, List<String> effective,
                                     Path cmdWorkdir) {
        // 先卡死运行环境：必须处于完整可写沙箱，只读模式或裸机一律不允许 source
        if (state.ctx.tier() != SandboxTier.FULL_SANDBOX || state.ctx.sandboxMode() != SandboxMode.WORKSPACE_WRITE
                || state.readOnlyEnforced) {
            return "仅完整 OS 沙箱工作区可写模式允许 source / . 加载工作区内脚本";
        }
        // 再卡脚本路径：不能含变量展开、不能是敏感凭据、且必须在工作区内
        String target = effective.size() >= 2 ? effective.get(1) : "";
        if (cmd.hasExpansion() || target.isBlank() || target.startsWith("~") || CommandPolicy.hasDynamicSyntax(target)) {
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

    /**
     * 拦截 kill 结合 $PPID / $$ 或进程/端口查询命令替换误杀 Pilot 自身及控制端口进程
     */
    static String checkDynamicKillGuard(PilotNativeShell.ExtractedCommand cmd, List<String> effective,
                                        PilotNativeShell.ShellInspection ast) {
        // 1. 直接拦截 kill $PPID / $$ / $BASHPID 这类指向自身或父进程的动态参数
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

        // 2. 含变量展开或 $(...) 时，扫描同脚本里有没有 ps/pgrep/jps 找 java/pilot 或 lsof/ss 查受保护控制端口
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
        return hasPortQuery && hitsProtectedPort
                ? "禁止通过端口查询组合 kill 终止 Pilot 受保护控制端口进程；停止受管后台任务请使用 stop_command"
                : null;
    }

    // 判断解包后的第 idx 个参数是否包含 AST 标记的动态变量展开（对齐拆壳后的下标偏移）
    static boolean tokenHasExpansion(PilotNativeShell.ExtractedCommand cmd, List<String> effective, int idx) {
        if (cmd == null || cmd.argHasExpansion() == null || cmd.argHasExpansion().size() != cmd.argv().size()) {
            return idx >= 0 && idx < effective.size() && CommandPolicy.hasDynamicSyntax(effective.get(idx));
        }
        int offset = cmd.argv().size() - effective.size();
        if (offset >= 0 && offset + idx < cmd.argHasExpansion().size()
                && cmd.argv().subList(offset, cmd.argv().size()).equals(effective)) {
            return Boolean.TRUE.equals(cmd.argHasExpansion().get(offset + idx));
        }
        return idx >= 0 && idx < effective.size() && CommandPolicy.hasDynamicSyntax(effective.get(idx));
    }

    // 把命令参数里的静态变量按笛卡尔积展开成多组具体命令变体，供后续逐一过路径安全检查
    static List<List<String>> expandTokenVariants(List<String> tokens, IntPredicate skipIndex,
                                                  Map<String, List<String>> bindings, boolean allowUnboundDot) {
        List<List<String>> results = List.of(tokens);
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (!CommandPolicy.hasDynamicSyntax(tok) || skipIndex.test(i)) {
                continue;
            }
            // 未静态绑定的变量：在完整沙箱只读命令下可退化为 "." 占位继续查，否则直接判展开失败
            List<String> expanded = CommandPolicy.expandStaticVars(tok, bindings);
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
            if (!appendSubstitutedValues(next, row, idx, values)) return null;
        }
        return next;
    }

    private static boolean appendSubstitutedValues(List<List<String>> next, List<String> row, int idx,
                                                   List<String> values) {
        for (String value : values) {
            if (next.size() >= CommandPolicy.MAX_STATIC_EXPANDED) return false;
            List<String> copy = new ArrayList<>(row);
            copy.set(idx, value);
            next.add(copy);
        }
        return true;
    }
}
