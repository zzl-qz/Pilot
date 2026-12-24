package com.pilot.core.tool.command;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.workspace.PathValidator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 命令包装器剥离与 xargs / env -C 校验器：剥离 env、xargs、nohup、nice、timeout、command、builtin、time、stdbuf、exec，
 * 确保内层命令、目录切换链与动态输入通道均受同一套安全红线约束
 */
final class CommandPolicyWrapperAnalyzer {

    private static final int MAX_UNWRAP_DEPTH = 8; // 包装器最大嵌套剥离层数
    private static final Set<String> XARGS_VALUED_LONG_FLAGS = Set.of(
            "--max-args", "--max-procs", "--max-lines", "--replace", "--delimiter", "--eof",
            "--max-chars", "--process-slot-var");
    private static final Set<String> ENV_VALUED_FLAGS = Set.of(
            "-u", "--unset", "--block-signal", "--default-signal", "--ignore-signal");
    private static final Set<String> NICE_VALUED_FLAGS = Set.of("-n", "--adjustment");
    private static final Set<String> TIMEOUT_VALUED_FLAGS = Set.of("-k", "--kill-after", "-s", "--signal");
    private static final Set<String> STDBUF_VALUED_FLAGS = Set.of("-i", "-o", "-e");
    private static final Set<String> XARGS_ALWAYS_BLOCKED = Set.of(
            "rm", "rmdir", "del", "erase", "unlink", "rd", "remove-item", "ri", "kill", "pkill", "killall",
            "taskkill", "stop-process", "sudo", "su", "doas", "pkexec", "runas", "gsudo", "eval", "source", ".",
            "iex", "invoke-expression", "invoke-command", "icm", "invoke-scriptblock", "sh", "bash", "zsh", "dash",
            "fish", "cmd", "powershell", "pwsh", "mv", "cp", "chmod", "chown", "chgrp", "tee", "truncate", "dd",
            "ln", "install", "mkdir", "touch", "python", "python3", "node", "ruby", "perl", "php", "curl", "wget",
            "nc", "ncat", "socat", "ssh", "scp", "sftp", "rsync", "ftp");
    private static final Set<String> XARGS_TRUSTED_PATH_PRODUCERS = Set.of(
            "find", "git", "rg", "grep", "egrep", "fgrep", "ls", "fd", "tree", "echo", "printf");

    private CommandPolicyWrapperAnalyzer() {
    }

    /** 逐层剥离外层包装器（最多 8 层），抽出真实命令、env -C 目录链与 xargs 参数文件 */
    static CommandPolicy.Unwrapped unwrapWrappers(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return new CommandPolicy.Unwrapped(List.of(), null);
        }
        List<String> current = tokens;
        boolean viaXargs = false;
        List<String> chdirs = new ArrayList<>();
        List<String> xargsArgFiles = new ArrayList<>();

        // 循环剥壳（比如 timeout 30 env FOO=1 nice -n 5 ...），直到露出真正要执行的命令或报错
        for (int depth = 0; depth < MAX_UNWRAP_DEPTH && !current.isEmpty(); depth++) {
            CommandPolicy.Unwrapped step = unwrapSingleLayer(current, chdirs, xargsArgFiles);
            if (step == null) break;
            if (step.error() != null) return step;
            viaXargs |= step.viaXargs();
            current = step.tokens();
        }
        return new CommandPolicy.Unwrapped(current, null, viaXargs, List.copyOf(chdirs), List.copyOf(xargsArgFiles));
    }

    // 剥掉最外层单个包装命令（env/xargs/nohup/nice/timeout 等），不是包装器返回 null
    private static CommandPolicy.Unwrapped unwrapSingleLayer(List<String> current, List<String> chdirs,
                                                             List<String> xargsArgFiles) {
        String exec = CommandPolicy.leaf(current.getFirst());
        int nextIdx;
        switch (exec) {
            case "env" -> {
                CommandPolicy.Unwrapped envResult = unwrapEnv(current);
                if (envResult.error() != null) return envResult;
                chdirs.addAll(envResult.chdirs());
                return envResult.tokens().equals(current) ? null : envResult;
            }
            case "xargs" -> {
                CommandPolicy.Unwrapped xargsResult = unwrapXargs(current);
                if (xargsResult.error() != null) return xargsResult;
                xargsArgFiles.addAll(xargsResult.xargsArgFiles());
                return xargsResult.viaXargs() ? xargsResult : null;
            }
            case "nohup", "exec", "builtin" -> nextIdx = skipDoubleDash(current, 1);
            case "command" -> nextIdx = unwrapCommandWrapper(current);
            case "nice" -> nextIdx = skipFlagOptions(current, NICE_VALUED_FLAGS, false);
            case "time" -> nextIdx = skipFlagOptions(current, Set.of(), true);
            case "timeout", "gtimeout" -> {
                int idx = skipFlagOptions(current, TIMEOUT_VALUED_FLAGS, false);
                // 跳过 timeout 的 duration 参数，进入被包装的真实命令
                nextIdx = idx < current.size() ? idx + 1 : idx;
            }
            case "stdbuf" -> nextIdx = skipFlagOptions(current, STDBUF_VALUED_FLAGS, false);
            default -> {
                return null;
            }
        }
        if (nextIdx <= 0 || nextIdx >= current.size()) return null;
        return new CommandPolicy.Unwrapped(List.copyOf(current.subList(nextIdx, current.size())), null, false,
                List.of(), List.of());
    }

    private static int skipDoubleDash(List<String> tokens, int start) {
        return start < tokens.size() && "--".equals(tokens.get(start)) ? start + 1 : start;
    }

    // 剥离 command 包装器；如果带了 -v/-V 只是查命令路径而不执行，返回 -1 表示不用继续解包
    private static int unwrapCommandWrapper(List<String> tokens) {
        int idx = 1;
        boolean queryOnly = false;
        // 跳过包装命令自己的选项，双横线后面才是它要启动的程序。
        while (idx < tokens.size()) {
            String t = tokens.get(idx);
            if ("--".equals(t)) {
                idx++;
                break;
            }
            if ("-v".equals(t) || "-V".equals(t)) {
                queryOnly = true;
                idx++;
                continue;
            }
            if (t.startsWith("-") && t.length() > 1) {
                idx++;
                continue;
            }
            break;
        }
        return queryOnly ? -1 : idx;
    }

    // 跳过包装命令自身的选项（区分带值参数和纯开关），定位内层真实命令的起始下标
    private static int skipFlagOptions(List<String> tokens, Set<String> valuedFlags, boolean requireNonSingleDash) {
        int idx = 1;
        // 选项带值时要连值一起跳过，避免把值认成命令名。
        while (idx < tokens.size()) {
            String t = tokens.get(idx);
            if ("--".equals(t)) {
                idx++;
                break;
            }
            if (valuedFlags.contains(t)) {
                idx += 2;
                continue;
            }
            if (t.startsWith("-") && (!requireNonSingleDash || t.length() > 1)) {
                idx++;
                continue;
            }
            break;
        }
        return idx;
    }

    // 解析 xargs 选项，收齐 -a/--arg-file 输入文件路径，再抽出后面真正被反复调用的内层命令
    private static CommandPolicy.Unwrapped unwrapXargs(List<String> tokens) {
        int idx = 1;
        List<String> argFiles = new ArrayList<>();
        while (idx < tokens.size()) { // 逐个吃掉 xargs 自身的长/短选项，并收集所有 --arg-file / -a 文件
            String t = tokens.get(idx);
            if ("--".equals(t)) {
                idx++;
                break;
            }
            if ("--arg-file".equals(t) && idx + 1 >= tokens.size()) {
                return CommandPolicy.Unwrapped.error("xargs --arg-file 缺少文件路径参数");
            }
            if ("--arg-file".equals(t)) {
                argFiles.add(tokens.get(idx + 1));
                idx += 2;
                continue;
            }
            if (t.startsWith("--arg-file=")) {
                argFiles.add(t.substring("--arg-file=".length()));
                idx++;
                continue;
            }
            if (t.startsWith("--")) {
                idx += XARGS_VALUED_LONG_FLAGS.contains(t) ? 2 : 1;
                continue;
            }
            if (!t.startsWith("-") || t.length() <= 1) break;
            int next = consumeXargsShortFlags(t, tokens, idx, argFiles);
            if (next < 0) return CommandPolicy.Unwrapped.error("xargs -a 缺少文件路径参数");
            idx = next;
        }
        // xargs 后面没跟子命令时默认跑 echo，标记 viaXargs=false；跟了子命令则截取出来继续安检
        if (idx >= tokens.size()) {
            return new CommandPolicy.Unwrapped(tokens, null, false, List.of(), List.copyOf(argFiles));
        }
        return new CommandPolicy.Unwrapped(List.copyOf(tokens.subList(idx, tokens.size())), null, true,
                List.of(), List.copyOf(argFiles));
    }

    // 消费合并短选项（如 -0afile 或 -n 1），遇到 -a 提取参数文件路径并返回下一个下标
    private static int consumeXargsShortFlags(String flag, List<String> tokens, int idx, List<String> argFiles) {
        boolean consumesNext = false;
        boolean argFileNext = false;
        // 短选项可以连写。遇到带值的选项，值既可能紧跟在后面，也可能单独占一个参数。
        for (int c = 1; c < flag.length(); c++) {
            char opt = flag.charAt(c);
            if (opt == 'e') break;
            if ("nPLIJdEsaRS".indexOf(opt) < 0) continue;
            if (c + 1 == flag.length()) {
                consumesNext = true;
                argFileNext = opt == 'a';
            } else if (opt == 'a') {
                argFiles.add(flag.substring(c + 1));
            }
            break;
        }
        if (!argFileNext) return idx + (consumesNext ? 2 : 1);
        if (idx + 1 >= tokens.size()) return -1;
        argFiles.add(tokens.get(idx + 1));
        return idx + 2;
    }

    // 剥离 env 选项与环境变量赋值：禁 env -S 二次拆命令，收集 -C/--chdir 目录链，拦截危险环境变量
    private static CommandPolicy.Unwrapped unwrapEnv(List<String> tokens) {
        int idx = 1;
        List<String> chdirs = new ArrayList<>();
        while (idx < tokens.size()) {
            String t = tokens.get(idx);
            if ("--".equals(t)) {
                idx++;
                break;
            }
            // 严禁 -S/--split-string 把单个字符串二次拆成任意命令绕过词法分析
            if ("-S".equals(t) || (t.startsWith("-S") && t.length() > 2) || "--split-string".equals(t)
                    || t.startsWith("--split-string=")) {
                return CommandPolicy.Unwrapped.error("禁止通过 env -S/--split-string 二次拆分执行命令");
            }
            // 收集所有 -C / --chdir 切换目录，后面统一做工作区越界校验
            if (("-C".equals(t) || "--chdir".equals(t)) && idx + 1 >= tokens.size()) {
                return CommandPolicy.Unwrapped.error("env " + t + " 缺少目录参数");
            }
            if ("-C".equals(t) || "--chdir".equals(t)) {
                chdirs.add(tokens.get(idx + 1));
                idx += 2;
                continue;
            }
            if (t.startsWith("-C") && t.length() > 2) {
                chdirs.add(t.substring(2));
                idx++;
                continue;
            }
            if (t.startsWith("--chdir=")) {
                chdirs.add(t.substring("--chdir=".length()));
                idx++;
                continue;
            }
            if (ENV_VALUED_FLAGS.contains(t)) {
                idx += 2;
                continue;
            }
            if (t.startsWith("-") && t.length() > 1) {
                idx++;
                continue;
            }
            // 检查 KEY=VAL 赋值里的危险环境变量名，遇到非赋值词元即定位到内层真实命令
            int eq = t.indexOf('=');
            if (eq <= 0 || !t.substring(0, eq).matches("[A-Za-z_][A-Za-z0-9_]*")) break;
            String problem = CommandPolicy.unsafeEnv(t.substring(0, eq));
            if (problem != null) return CommandPolicy.Unwrapped.error(problem);
            idx++;
        }
        if (idx >= tokens.size()) {
            return new CommandPolicy.Unwrapped(tokens, null, false, List.copyOf(chdirs), List.of());
        }
        return new CommandPolicy.Unwrapped(List.copyOf(tokens.subList(idx, tokens.size())), null, false,
                List.copyOf(chdirs), List.of());
    }

    /**
     * 校验 {@code env -C/--chdir} 目录链必须全部落在工作区内，并返回最终生效的工作目录
     */
    static CommandPolicy.ChdirResolution resolveEnvChdirs(List<String> chdirs, Path baseWorkdir, PathValidator paths,
                                                          Map<String, List<String>> bindings) {
        Path current = baseWorkdir;
        if (chdirs == null || chdirs.isEmpty()) return new CommandPolicy.ChdirResolution(current, null);
        for (String rawDir : chdirs) {
            CommandPolicy.ChdirResolution step = resolveSingleChdirEntry(current, rawDir, paths, bindings);
            if (step.error() != null) return step;
            current = step.workdir();
        }
        return new CommandPolicy.ChdirResolution(current, null);
    }

    // 展开单个 env -C 目录里的静态变量并逐个校验都落在工作区内
    private static CommandPolicy.ChdirResolution resolveSingleChdirEntry(Path current, String rawDir,
                                                                         PathValidator paths,
                                                                         Map<String, List<String>> bindings) {
        if (rawDir == null || rawDir.isBlank()) {
            return new CommandPolicy.ChdirResolution(current, "env -C/--chdir 目录不能为空");
        }
        // 含 $ 或反引号时必须能完全展开成静态绑定值，否则直接拒绝防动态目录逃逸
        List<String> candidates = rawDir.indexOf('$') >= 0 || rawDir.indexOf('`') >= 0
                ? CommandPolicy.expandStaticVars(rawDir, bindings == null ? Map.of() : bindings)
                : List.of(rawDir);
        if (candidates == null || candidates.isEmpty()) {
            return new CommandPolicy.ChdirResolution(current, "env -C/--chdir 禁止使用未静态绑定的动态目录：" + rawDir);
        }
        Path nextDir = current;
        for (String candidate : candidates) {
            CommandPolicy.ChdirResolution resolved = resolveCandidateChdir(current, candidate, paths);
            if (resolved.error() != null) return resolved;
            nextDir = resolved.workdir();
        }
        return new CommandPolicy.ChdirResolution(nextDir, null);
    }

    // 校验单个切换目标在工作区内且不是已存在的普通文件
    private static CommandPolicy.ChdirResolution resolveCandidateChdir(Path current, String candidate,
                                                                       PathValidator paths) {
        if (candidate.isBlank() || candidate.startsWith("~")) {
            return new CommandPolicy.ChdirResolution(current, "env -C/--chdir 目录必须在工作区内：" + candidate);
        }
        try {
            Path resolved = paths.resolve(current.resolve(candidate).toString());
            if (Files.exists(resolved) && !Files.isDirectory(resolved)) {
                return new CommandPolicy.ChdirResolution(current, "env -C/--chdir 目标不是目录：" + candidate);
            }
            return new CommandPolicy.ChdirResolution(resolved, null);
        } catch (RuntimeException e) {
            return new CommandPolicy.ChdirResolution(current, "env -C/--chdir 目录必须在工作区内：" + candidate);
        }
    }

    /** 校验 xargs 的输入文件、内层命令和上游管道来源，堵住借 stdin 绕过路径检查或批量删文件的洞 */
    static String checkXargs(CommandPolicy.Unwrapped unwrapped, Path workdir, PathValidator paths,
                             List<List<String>> priorPipelineCommands) {
        if (unwrapped == null) {
            return null;
        }
        // 先审 -a/--arg-file 参数文件，再审内层命令，最后对读路径类命令核对上游来源是否可信
        String argFileErr = validateXargsArgFiles(unwrapped.xargsArgFiles(), workdir, paths);
        if (argFileErr != null || !unwrapped.viaXargs() || unwrapped.tokens().isEmpty()) {
            return argFileErr;
        }
        String innerErr = validateXargsInnerCommand(unwrapped.tokens());
        if (innerErr != null) {
            return innerErr;
        }
        String innerLeaf = CommandPolicy.leaf(unwrapped.tokens().getFirst());
        if (!CommandPolicy.PATH_CHECKED.contains(innerLeaf)) {
            return null;
        }
        return validateXargsPipelineProducers(innerLeaf, !unwrapped.xargsArgFiles().isEmpty(),
                priorPipelineCommands, workdir, paths);
    }

    // 校验 xargs -a/--arg-file 指定的文件必须在工作区内且不是敏感凭据
    private static String validateXargsArgFiles(List<String> argFiles, Path workdir, PathValidator paths) {
        // xargs 还可以从文件读参数，这些文件也要逐个检查。
        for (String argFile : argFiles) {
            if (argFile == null || argFile.isBlank() || argFile.startsWith("~")) {
                return "xargs -a/--arg-file 路径必须在工作区内：" + argFile;
            }
            if (SensitiveFileGuard.isSensitivePath(argFile)) {
                return "禁止通过 xargs -a/--arg-file 读取疑似敏感凭据文件：" + argFile;
            }
            try {
                paths.resolve(workdir.resolve(argFile).toString());
            } catch (RuntimeException e) {
                return "xargs -a/--arg-file 路径必须在工作区内：" + argFile;
            }
        }
        return null;
    }

    // 禁止把动态 stdin 喂给删除、杀进程、提权、脚本解释器、网络命令或 sed -i
    private static String validateXargsInnerCommand(List<String> tokens) {
        String innerLeaf = CommandPolicy.leaf(tokens.getFirst());
        if (XARGS_ALWAYS_BLOCKED.contains(innerLeaf)) {
            return "禁止通过 xargs 将动态输入传递给高危或变更命令：" + innerLeaf;
        }
        if ("sed".equals(innerLeaf) && tokens.stream().skip(1).anyMatch(t -> "-i".equals(t) || t.startsWith("-i"))) {
            return "禁止通过 xargs 执行原地修改 sed -i";
        }
        return null;
    }

    // 核对管道上游必须是可信路径生成器；如果是 echo/printf，还要把里面的字面路径全扫一遍
    private static String validateXargsPipelineProducers(String innerLeaf, boolean hasArgFile,
                                                         List<List<String>> priorPipelineCommands,
                                                         Path workdir, PathValidator paths) {
        boolean hasTrustedProducer = hasArgFile;
        List<List<String>> priors = priorPipelineCommands == null ? List.of() : priorPipelineCommands;
        for (List<String> prior : priors) {
            if (prior == null || prior.isEmpty()) continue;
            String priorLeaf = CommandPolicy.leaf(prior.getFirst());
            hasTrustedProducer |= XARGS_TRUSTED_PATH_PRODUCERS.contains(priorLeaf);
            if (!"echo".equals(priorLeaf) && !"printf".equals(priorLeaf)) continue;
            String err = validateXargsEchoArgs(innerLeaf, prior, workdir, paths);
            if (err != null) return err;
        }
        return hasTrustedProducer ? null
                : "xargs 将动态输入传给 " + innerLeaf + " 仅允许接在工作区内路径生成器（find/git/rg/grep/ls）之后";
    }

    // 跳过 echo 选项和 printf 格式串，逐个校验准备送进 xargs 的路径参数
    private static String validateXargsEchoArgs(String innerLeaf, List<String> echoTokens, Path workdir,
                                                PathValidator paths) {
        // echo 的开关和 printf 的格式串控制输出方式，检查路径时从它们后面开始。
        int start = 1;
        String head = CommandPolicy.leaf(echoTokens.getFirst());
        while (start < echoTokens.size() && "echo".equals(head) && echoTokens.get(start).matches("-[neE]+")) {
            start++;
        }
        if ("printf".equals(head) && start < echoTokens.size() && echoTokens.get(start).contains("%")) {
            start++;
        }
        for (int i = start; i < echoTokens.size(); i++) {
            String err = validateXargsEchoToken(innerLeaf, echoTokens.get(i), workdir, paths);
            if (err != null) return err;
        }
        return null;
    }

    // 拆分 echo/printf 单个参数里的空白或空字节分隔项，拦截动态变量、敏感文件和工作区外路径
    private static String validateXargsEchoToken(String innerLeaf, String rawToken, Path workdir,
                                                 PathValidator paths) {
        String raw = CommandRiskGuard.stripQuotes(rawToken);
        // 一个参数也能传进好几条路径，要拆开逐条检查，防止后面的路径越过工作区。
        for (String part : raw.split("[\\s\\u0000]+")) {
            if (part.isEmpty()) continue;
            if (part.indexOf('$') >= 0 || part.indexOf('`') >= 0 || part.startsWith("~")) {
                return "禁止通过 xargs 向 " + innerLeaf + " 传递动态或工作区外路径：" + part;
            }
            if (SensitiveFileGuard.isSensitivePath(part)) {
                return "禁止通过 xargs 向 " + innerLeaf + " 传递疑似敏感凭据文件：" + part;
            }
            try {
                paths.resolve(workdir.resolve(part).toString());
            } catch (RuntimeException e) {
                return "禁止通过 xargs 向 " + innerLeaf + " 传递工作区外路径：" + part;
            }
        }
        return null;
    }
}
