package com.pilot.core.tool.command;

import com.pilot.core.workspace.PathValidator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ACP 受控终端的命令与环境变量安全校验（复用 {@link CommandPolicy}、{@link CommandChain} 与 {@link CommandRiskGuard}）
 */
public final class TerminalCommandPolicy {

    private static final int MAX_TOKENS = 64; // 单条终端命令允许的最大参数词数

    private TerminalCommandPolicy() {
    }

    /**
     * 校验终端命令、参数、工作目录与附加环境变量；通过返回 null，否则返回拒绝原因
     */
    public static String validate(Path workspace, Path workdir, String command, List<String> args,
                                  Map<String, String> env) {
        if (command == null || command.isBlank()) {
            return "Terminal command must not be blank";
        }
        // 先校验附加环境变量，防止通过 env 注入 PATH / LD_PRELOAD 等高危变量
        String envProblem = validateEnv(env);
        if (envProblem != null) {
            return envProblem;
        }

        // 未分拆 args 时按整行 shell 命令链解析，否则拼成单段 argv 直接校验
        PathValidator paths = new PathValidator(workspace);
        if (args == null || args.isEmpty()) return validateShellCommand(command.strip(), workdir, paths);
        List<String> tokens = new ArrayList<>(args.size() + 1);
        tokens.add(command.strip());
        tokens.addAll(args);
        return validateSingleSegment(tokens, null, null, workdir, paths, null);
    }

    // 校验终端附加环境变量名，拒绝空键名和危险系统环境变量覆盖
    private static String validateEnv(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return null;
        }
        // 逐项检查变量名，命中 PATH / LD_PRELOAD / DYLD_* / PILOT_* 等黑名单立刻拦截
        for (String key : env.keySet()) {
            if (key == null || key.isBlank()) {
                return "终端环境变量名不能为空";
            }
            String problem = CommandPolicy.unsafeEnv(key);
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    // 解析整行终端命令：先剥离前置合法 cd，再逐段校验，最后查跨段敏感外发组合风险
    private static String validateShellCommand(String rawCommand, Path workdir, PathValidator paths) {
        CommandChain.Parsed parsed = CommandChain.parse(rawCommand);
        if (parsed.error() != null) {
            return parsed.error();
        }

        List<CommandChain.Segment> segments = new ArrayList<>(parsed.segments());
        List<String> operators = new ArrayList<>(parsed.operators());
        Path activeDir = workdir;

        // 消费前置工作区内 cd <dir> && / ; 片段并推进当前有效目录
        while (!segments.isEmpty() && "cd".equals(segments.getFirst().tokens().getFirst())) {
            List<String> cdTokens = segments.getFirst().tokens();
            boolean validCd = segments.size() > 1 && cdTokens.size() == 2
                    && ("&&".equals(operators.getFirst()) || ";".equals(operators.getFirst()));
            if (!validCd) {
                return "cd 只能写成命令开头的 \"cd 目录 && 命令\"，且目录必须在工作区内";
            }
            activeDir = resolveSubdir(activeDir, cdTokens.get(1), paths);
            if (activeDir == null) {
                return "cd 目标目录无效或超出工作区：" + cdTokens.get(1);
            }
            segments.removeFirst();
            operators.removeFirst();
        }

        // 逐段过策略检查并收集解包后的有效词列表，最后再做跨段凭据外发链路检查
        List<List<String>> effectiveSegments = new ArrayList<>(segments.size());
        for (CommandChain.Segment segment : segments) {
            String error = validateSingleSegment(segment.tokens(), segment.stdinText(), segment.redirectTo(),
                    activeDir, paths, effectiveSegments);
            if (error != null) {
                return error;
            }
        }
        return CommandRiskGuard.confirmChainReason(effectiveSegments);
    }

    // 解析并确认 cd 目标是工作区内存在的目录
    private static Path resolveSubdir(Path baseDir, String target, PathValidator paths) {
        try {
            Path resolved = paths.resolve(baseDir.resolve(target).toString());
            return Files.isDirectory(resolved) ? resolved : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // 单段终端命令校验：依次过环境变量前缀、参数个数上限、包装器剥离、硬红线、自保护、高危确认、参数边界与重定向目标
    private static String validateSingleSegment(List<String> rawTokens, String stdinText, String redirectTo,
                                                Path workdir, PathValidator paths,
                                                List<List<String>> effectiveSegments) {
        // 1. 剥离前缀环境变量并限制参数词数，再剥掉 env/timeout 等外层包装器露出真实命令
        CommandPolicy.Prefix prefix = CommandPolicy.prefix(rawTokens);
        if (prefix.error() != null) {
            return prefix.error();
        }
        List<String> tokens = prefix.tokens();
        if (tokens.size() > MAX_TOKENS) {
            return "参数过多（上限 " + MAX_TOKENS + " 个）";
        }
        CommandPolicy.Unwrapped unwrapped = CommandPolicy.unwrapWrappers(tokens);
        if (unwrapped.error() != null) {
            return unwrapped.error();
        }
        List<String> effective = unwrapped.tokens().isEmpty() ? tokens : unwrapped.tokens();

        // 2. ACP 终端不支持二次确认弹窗，因此命中硬红线、自保护或需确认的高危规则一律直接拦截
        String blocked = CommandPolicy.blocked(effective, workdir, paths, stdinText);
        if (blocked != null) {
            return blocked;
        }
        String selfProtection = SelfProtection.check(effective, stdinText);
        if (selfProtection != null) {
            return selfProtection;
        }
        String confirm = CommandPolicy.confirmReason(effective, stdinText);
        if (confirm != null) {
            return confirm;
        }

        // 3. 校验命令专属参数和输出重定向目标均落在工作区内
        String argsProblem = CommandPolicy.arguments(effective, workdir, paths);
        if (argsProblem != null) {
            return argsProblem;
        }
        String redirectErr = validateRedirectTarget(paths, workdir, redirectTo);
        if (redirectErr != null) return redirectErr;
        if (effectiveSegments != null) effectiveSegments.add(effective);
        return null;
    }

    // 校验输出重定向目标在工作区内可写（放行 /dev/null 和 NUL）
    private static String validateRedirectTarget(PathValidator paths, Path workdir, String redirectTo) {
        if (redirectTo == null || "/dev/null".equals(redirectTo) || "nul".equalsIgnoreCase(redirectTo)) return null;
        try {
            paths.resolveWritable(workdir.resolve(redirectTo).toString());
            return null;
        } catch (RuntimeException e) {
            return "输出重定向必须写在工作区内：" + redirectTo;
        }
    }
}
