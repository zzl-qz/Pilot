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

    /**
     * 逐层剥离外层命令包装器，提取真实执行词数组、env -C 目录链与 xargs 参数文件
     */
    static CommandPolicy.Unwrapped unwrapWrappers(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return new CommandPolicy.Unwrapped(List.of(), null);
        }
        List<String> current = tokens;
        boolean viaXargs = false;
        List<String> chdirs = new ArrayList<>();
        List<String> xargsArgFiles = new ArrayList<>();

        for (int depth = 0; depth < MAX_UNWRAP_DEPTH && !current.isEmpty(); depth++) {
            String exec = CommandPolicy.leaf(current.getFirst());
            int nextIdx;
            switch (exec) {
                case "env" -> {
                    CommandPolicy.Unwrapped envResult = unwrapEnv(current);
                    if (envResult.error() != null) {
                        return envResult;
                    }
                    chdirs.addAll(envResult.chdirs());
                    if (envResult.tokens().equals(current)) {
                        return new CommandPolicy.Unwrapped(current, null, viaXargs,
                                List.copyOf(chdirs), List.copyOf(xargsArgFiles));
                    }
                    current = envResult.tokens();
                    continue;
                }
                case "xargs" -> {
                    CommandPolicy.Unwrapped xargsResult = unwrapXargs(current);
                    if (xargsResult.error() != null) {
                        return xargsResult;
                    }
                    xargsArgFiles.addAll(xargsResult.xargsArgFiles());
                    if (!xargsResult.viaXargs()) {
                        return new CommandPolicy.Unwrapped(current, null, viaXargs,
                                List.copyOf(chdirs), List.copyOf(xargsArgFiles));
                    }
                    viaXargs = true;
                    current = xargsResult.tokens();
                    continue;
                }
                case "nohup", "exec", "builtin" -> nextIdx = skipDoubleDash(current, 1);
                case "command" -> {
                    nextIdx = unwrapCommandWrapper(current);
                    if (nextIdx < 0) {
                        return new CommandPolicy.Unwrapped(current, null, viaXargs,
                                List.copyOf(chdirs), List.copyOf(xargsArgFiles));
                    }
                }
                case "nice" -> nextIdx = skipFlagOptions(current, NICE_VALUED_FLAGS, false);
                case "time" -> nextIdx = skipFlagOptions(current, Set.of(), true);
                case "timeout", "gtimeout" -> {
                    int idx = skipFlagOptions(current, TIMEOUT_VALUED_FLAGS, false);
                    // 跳过 timeout 的 duration 参数，进入被包装的真实命令
                    nextIdx = idx < current.size() ? idx + 1 : idx;
                }
                case "stdbuf" -> nextIdx = skipFlagOptions(current, STDBUF_VALUED_FLAGS, false);
                default -> {
                    return new CommandPolicy.Unwrapped(current, null, viaXargs,
                            List.copyOf(chdirs), List.copyOf(xargsArgFiles));
                }
            }
            if (nextIdx <= 0 || nextIdx >= current.size()) {
                return new CommandPolicy.Unwrapped(current, null, viaXargs,
                        List.copyOf(chdirs), List.copyOf(xargsArgFiles));
            }
            current = List.copyOf(current.subList(nextIdx, current.size()));
        }
        return new CommandPolicy.Unwrapped(current, null, viaXargs, List.copyOf(chdirs), List.copyOf(xargsArgFiles));
    }

    private static int skipDoubleDash(List<String> tokens, int start) {
        return start < tokens.size() && "--".equals(tokens.get(start)) ? start + 1 : start;
    }

    private static int unwrapCommandWrapper(List<String> tokens) {
        int idx = 1;
        boolean queryOnly = false;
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

    private static int skipFlagOptions(List<String> tokens, Set<String> valuedFlags, boolean requireNonSingleDash) {
        int idx = 1;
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

    private static CommandPolicy.Unwrapped unwrapXargs(List<String> tokens) {
        int idx = 1;
        List<String> argFiles = new ArrayList<>();
        while (idx < tokens.size()) {
            String t = tokens.get(idx);
            if ("--".equals(t)) {
                idx++;
                break;
            }
            if (t.startsWith("--")) {
                if ("--arg-file".equals(t)) {
                    if (idx + 1 >= tokens.size()) {
                        return CommandPolicy.Unwrapped.error("xargs --arg-file 缺少文件路径参数");
                    }
                    argFiles.add(tokens.get(idx + 1));
                    idx += 2;
                    continue;
                }
                if (t.startsWith("--arg-file=")) {
                    argFiles.add(t.substring("--arg-file=".length()));
                    idx++;
                    continue;
                }
                idx += XARGS_VALUED_LONG_FLAGS.contains(t) ? 2 : 1;
                continue;
            }
            if (t.startsWith("-") && t.length() > 1) {
                boolean consumesNext = false;
                boolean argFileNext = false;
                for (int c = 1; c < t.length(); c++) {
                    char opt = t.charAt(c);
                    if ("nPLIJdEsaRS".indexOf(opt) >= 0) {
                        if (c + 1 == t.length()) {
                            consumesNext = true;
                            argFileNext = opt == 'a';
                        } else if (opt == 'a') {
                            argFiles.add(t.substring(c + 1));
                        }
                        break;
                    }
                    if (opt == 'e') {
                        break;
                    }
                }
                if (argFileNext) {
                    if (idx + 1 >= tokens.size()) {
                        return CommandPolicy.Unwrapped.error("xargs -a 缺少文件路径参数");
                    }
                    argFiles.add(tokens.get(idx + 1));
                }
                idx += consumesNext ? 2 : 1;
                continue;
            }
            break;
        }
        if (idx >= tokens.size()) {
            return new CommandPolicy.Unwrapped(tokens, null, false, List.of(), List.copyOf(argFiles));
        }
        return new CommandPolicy.Unwrapped(List.copyOf(tokens.subList(idx, tokens.size())), null, true,
                List.of(), List.copyOf(argFiles));
    }

    private static CommandPolicy.Unwrapped unwrapEnv(List<String> tokens) {
        int idx = 1;
        List<String> chdirs = new ArrayList<>();
        while (idx < tokens.size()) {
            String t = tokens.get(idx);
            if ("--".equals(t)) {
                idx++;
                break;
            }
            if ("-S".equals(t) || (t.startsWith("-S") && t.length() > 2) || "--split-string".equals(t)
                    || t.startsWith("--split-string=")) {
                return CommandPolicy.Unwrapped.error("禁止通过 env -S/--split-string 二次拆分执行命令");
            }
            if ("-C".equals(t) || "--chdir".equals(t)) {
                if (idx + 1 >= tokens.size()) {
                    return CommandPolicy.Unwrapped.error("env " + t + " 缺少目录参数");
                }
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
            int eq = t.indexOf('=');
            if (eq > 0 && t.substring(0, eq).matches("[A-Za-z_][A-Za-z0-9_]*")) {
                String problem = CommandPolicy.unsafeEnv(t.substring(0, eq));
                if (problem != null) {
                    return CommandPolicy.Unwrapped.error(problem);
                }
                idx++;
                continue;
            }
            break;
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
        if (chdirs == null || chdirs.isEmpty()) {
            return new CommandPolicy.ChdirResolution(current, null);
        }
        for (String rawDir : chdirs) {
            if (rawDir == null || rawDir.isBlank()) {
                return new CommandPolicy.ChdirResolution(current, "env -C/--chdir 目录不能为空");
            }
            List<String> candidates;
            if (rawDir.indexOf('$') >= 0 || rawDir.indexOf('`') >= 0) {
                candidates = CommandPolicy.expandStaticVars(rawDir, bindings == null ? Map.of() : bindings);
                if (candidates == null || candidates.isEmpty()) {
                    return new CommandPolicy.ChdirResolution(current, "env -C/--chdir 禁止使用未静态绑定的动态目录：" + rawDir);
                }
            } else {
                candidates = List.of(rawDir);
            }
            Path nextDir = current;
            for (String candidate : candidates) {
                if (candidate.isBlank() || candidate.startsWith("~")) {
                    return new CommandPolicy.ChdirResolution(current, "env -C/--chdir 目录必须在工作区内：" + candidate);
                }
                try {
                    Path resolved = paths.resolve(current.resolve(candidate).toString());
                    if (Files.exists(resolved) && !Files.isDirectory(resolved)) {
                        return new CommandPolicy.ChdirResolution(current, "env -C/--chdir 目标不是目录：" + candidate);
                    }
                    nextDir = resolved;
                } catch (RuntimeException e) {
                    return new CommandPolicy.ChdirResolution(current, "env -C/--chdir 目录必须在工作区内：" + candidate);
                }
            }
            current = nextDir;
        }
        return new CommandPolicy.ChdirResolution(current, null);
    }

    /**
     * 校验 {@code xargs} 的输入文件与解包后的内层命令：禁止向高危/变更命令传入动态 stdin，并防范路径逃逸
     */
    static String checkXargs(CommandPolicy.Unwrapped unwrapped, Path workdir, PathValidator paths,
                             List<List<String>> priorPipelineCommands) {
        if (unwrapped == null) {
            return null;
        }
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

    private static String validateXargsArgFiles(List<String> argFiles, Path workdir, PathValidator paths) {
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

    private static String validateXargsPipelineProducers(String innerLeaf, boolean hasArgFile,
                                                         List<List<String>> priorPipelineCommands,
                                                         Path workdir, PathValidator paths) {
        boolean hasTrustedProducer = hasArgFile;
        if (priorPipelineCommands != null) {
            for (List<String> prior : priorPipelineCommands) {
                if (prior == null || prior.isEmpty()) {
                    continue;
                }
                String priorLeaf = CommandPolicy.leaf(prior.getFirst());
                hasTrustedProducer |= XARGS_TRUSTED_PATH_PRODUCERS.contains(priorLeaf);
                if ("echo".equals(priorLeaf) || "printf".equals(priorLeaf)) {
                    String err = validateXargsEchoArgs(innerLeaf, prior, workdir, paths);
                    if (err != null) {
                        return err;
                    }
                }
            }
        }
        return hasTrustedProducer ? null
                : "xargs 将动态输入传给 " + innerLeaf + " 仅允许接在工作区内路径生成器（find/git/rg/grep/ls）之后";
    }

    private static String validateXargsEchoArgs(String innerLeaf, List<String> echoTokens, Path workdir,
                                                PathValidator paths) {
        int start = 1;
        String head = CommandPolicy.leaf(echoTokens.getFirst());
        while (start < echoTokens.size() && "echo".equals(head) && echoTokens.get(start).matches("-[neE]+")) {
            start++;
        }
        if ("printf".equals(head) && start < echoTokens.size() && echoTokens.get(start).contains("%")) {
            start++;
        }
        for (int i = start; i < echoTokens.size(); i++) {
            String raw = CommandRiskGuard.stripQuotes(echoTokens.get(i));
            for (String part : raw.split("[\\s\\u0000]+")) {
                if (part.isEmpty()) {
                    continue;
                }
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
        }
        return null;
    }
}
