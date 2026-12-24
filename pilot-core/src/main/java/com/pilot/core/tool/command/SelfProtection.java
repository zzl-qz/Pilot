package com.pilot.core.tool.command;

import com.pilot.core.util.Texts;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 命令层自保护守卫：禁止通过工具杀掉正在服务本次运行的 Pilot 进程及其祖先进程，或发送广播信号误杀整组进程，
 * 同时不误拦普通开发调试信号测试与本地子进程清理
 */
final class SelfProtection {

    private static final int MAX_ANCESTOR_DEPTH = 16; // 向上追溯受保护祖先进程的最大深度
    private static final Set<String> DIRECT_KILL_BINARIES = Set.of(
            "kill", "taskkill", "pkill", "killall", "stop-process");
    private static final Set<String> SCRIPT_RUNTIMES = Set.of("node", "python", "python3", "ruby", "php", "perl");
    private static final Set<String> SHELL_WRAPPERS = Set.of(
            "sh", "bash", "zsh", "dash", "fish", "cmd", "powershell", "pwsh");
    private static final Set<String> PROTECTED_EXACT_NAMES = Set.of(
            "java", "javaw", "pilot", "pilot-server", "pilot-desktop", "*", ".*", ".+", ".");
    private static final List<String> PILOT_IDENTITY_MARKERS = List.of(
            "pilot-server", "pilot-desktop", "com.pilot", "pilot.jar");
    private static final Set<String> KILL_VALUED_FLAGS = Set.of("-s", "-n", "--signal");
    private static final Set<String> PKILL_VALUED_FLAGS = Set.of(
            "-u", "-U", "-G", "-g", "-P", "-s", "-t", "-F", "-o", "-n", "--signal");

    private static final Pattern SHELL_KILL_INVOCATION = Pattern.compile(
            "(?i)(?:^|[;&|\\n`$(])\\s*(?:kill|pkill|killall|taskkill|stop-process)\\b[^;&|\\n]*");
    private static final Pattern SCRIPT_KILL_CALL = Pattern.compile(
            "(?i)\\b(?:process\\.kill|os\\.kill(?:pg)?|psutil\\.process|posix_kill|proc_terminate|taskkill|pkill|killall|"
                    + "stop-process)\\b|\\bkill\\s*(?:\\(|['\"]?(?:\\d+|term|kill|int|hup|quit)['\"]?\\s*,|-[a-z0-9]+\\s*,)");
    private static final Pattern PARENT_PID_REFERENCE = Pattern.compile(
            "(?i)(?:\\bprocess\\.ppid\\b|\\bos\\.getppid\\s*\\(|\\bprocess\\.ppid\\b|"
                    + "\\bposix_getppid\\s*\\(|\\bgetppid\\b|\\$\\{?ppid\\}?)");
    private static final Pattern NUMERIC_ARG = Pattern.compile("(?<![A-Za-z0-9_.])-?\\d+(?![A-Za-z0-9_.])");
    private static final Pattern BROADCAST_OR_INIT_CALL = Pattern.compile(
            "(?i)(?:(?:process\\.kill|os\\.kill(?:pg)?|posix_kill|psutil\\.process)\\s*\\(\\s*(?:-1|0|1)\\b|"
                    + "\\bkill\\s*(?:\\(\\s*[^,)]+,\\s*(?:-1|0|1)\\b|\\s+[^,;]+,\\s*(?:-1|0|1)\\b))");
    private static final Pattern WINDOWS_JAVA_OR_PILOT_TARGET = Pattern.compile(
            "(?i)(?:/im|\\-name|\\-processname)\\s*[:=]?\\s*['\"]?(?:java|javaw|pilot[^\\s'\"]*|\\*)");

    private SelfProtection() {
    }

    /**
     * 检查命令参数是否试图终止受保护进程；允许执行时返回 null
     */
    static String check(List<String> tokens) {
        return check(tokens, null);
    }

    /**
     * 检查命令参数及可选的字面量 heredoc 标准输入，防止误杀 Pilot 自身或其祖先进程
     */
    static String check(List<String> tokens, String stdinText) {
        return check(tokens, stdinText, currentProtectedPids());
    }

    // 按命令类型分派自杀防护：直接 kill 命令、嵌套 shell 脚本、以及 python/node 等脚本运行时
    static String check(List<String> tokens, String stdinText, Set<Long> protectedPids) {
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        // 1. 直接杀进程命令（kill/pkill/killall/taskkill/Stop-Process）按各自参数语法精确检查
        String executable = bare(tokens.getFirst());
        if (DIRECT_KILL_BINARIES.contains(executable)) {
            return checkDirectKill(executable, tokens.subList(1, tokens.size()), protectedPids);
        }

        // 2. 嵌套 shell 或脚本语言把参数和 heredoc 正文当载荷，扫描里面隐藏的杀进程调用
        List<String> payloads = collectPayloads(tokens, stdinText);
        if (payloads.isEmpty()) {
            return null;
        }
        if (SHELL_WRAPPERS.contains(executable)) {
            return checkShellPayloads(payloads, protectedPids);
        }
        if (SCRIPT_RUNTIMES.contains(executable)) {
            return checkScriptPayloads(executable, payloads, protectedPids);
        }
        return null;
    }

    // 收集当前进程及最多 16 层祖先 PID，防止命令把 Pilot 自身或外层启动器/IDE 一锅端
    static Set<Long> currentProtectedPids() {
        Set<Long> pids = new LinkedHashSet<>();
        ProcessHandle cursor = ProcessHandle.current();
        for (int depth = 0; cursor != null && depth < MAX_ANCESTOR_DEPTH; depth++) {
            pids.add(cursor.pid());
            cursor = cursor.parent().orElse(null);
        }
        return Set.copyOf(pids);
    }

    private static List<String> collectPayloads(List<String> tokens, String stdinText) {
        List<String> payloads = new ArrayList<>(tokens.size());
        for (int i = 1; i < tokens.size(); i++) {
            payloads.add(tokens.get(i));
        }
        if (stdinText != null && !stdinText.isBlank()) {
            payloads.add(stdinText);
        }
        return payloads;
    }

    private static String checkDirectKill(String executable, List<String> args, Set<Long> protectedPids) {
        return switch (executable) {
            case "kill" -> checkPosixKill(args, protectedPids);
            case "pkill", "killall" -> checkPatternKill(executable, args);
            case "taskkill" -> checkTaskkill(args, protectedPids);
            case "stop-process" -> checkStopProcess(args, protectedPids);
            default -> null;
        };
    }

    // 检查 POSIX kill 参数：跳过信号选项，拦截广播 PID（<=1）、$PPID/$PID 及受保护祖先 PID
    private static String checkPosixKill(List<String> args, Set<Long> protectedPids) {
        boolean afterDoubleDash = false;
        boolean sawSignal = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i).strip();
            if (arg.isEmpty()) {
                continue;
            }
            if (!afterDoubleDash && "--".equals(arg)) {
                afterDoubleDash = true;
                continue;
            }
            if (!afterDoubleDash && KILL_VALUED_FLAGS.contains(arg)) {
                sawSignal = true;
                i++;
                continue;
            }
            if (!afterDoubleDash && (arg.startsWith("--signal=") || "-l".equals(arg) || "-L".equals(arg))) {
                sawSignal = true;
                continue;
            }
            if (!afterDoubleDash && !sawSignal && arg.startsWith("-") && arg.length() > 1) {
                // 第一个 -9 / -TERM / -15 视为信号选项；仅当后无其他参数时可能是 kill -1 误用
                sawSignal = true;
                continue;
            }
            if (isParentPidToken(arg) || isProtectedNumericTarget(arg, protectedPids)) {
                return selfKillError("kill");
            }
        }
        return null;
    }

    // 检查 pkill/killall 匹配目标，拦截会误杀 java/pilot 进程名或宽泛通配符（* / .*）的写法
    private static String checkPatternKill(String executable, List<String> args) {
        boolean fullMatch = false;
        boolean afterDoubleDash = false;
        List<String> targets = new ArrayList<>();

        // 先跳过选项并记录是否带了 -f/--full（全命令行匹配），把剩下的进程名模式收进 targets
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i).strip();
            if (arg.isEmpty()) {
                continue;
            }
            if (!afterDoubleDash && "--".equals(arg)) {
                afterDoubleDash = true;
                continue;
            }
            if (!afterDoubleDash && arg.startsWith("-") && arg.length() > 1) {
                fullMatch |= isPkillFullMatchFlag(arg);
                i += PKILL_VALUED_FLAGS.contains(arg) ? 1 : 0;
                continue;
            }
            targets.add(arg);
        }
        for (String target : targets) {
            if (targetsPilotProcessName(target, fullMatch)) return selfKillError(executable);
        }
        return null;
    }

    private static boolean isPkillFullMatchFlag(String arg) {
        return "-f".equals(arg) || "--full".equals(arg)
                || (!arg.startsWith("--") && arg.indexOf('f') > 0 && !arg.startsWith("-SIG"));
    }

    // 检查 Windows taskkill 的 /PID、/IM、/FI 参数有没有指向 Pilot 自身或祖先进程
    private static String checkTaskkill(List<String> args, Set<Long> protectedPids) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i).strip();
            String lower = arg.toLowerCase(Locale.ROOT);
            boolean consumesNext = ("/pid".equals(lower) || "-pid".equals(lower) || "/im".equals(lower)
                    || "-im".equals(lower) || "/fi".equals(lower) || "-fi".equals(lower))
                    && i + 1 < args.size();
            String nextVal = consumesNext ? args.get(++i) : null;
            if (isProtectedTaskkillArg(arg, lower, nextVal, protectedPids)) return selfKillError("taskkill");
        }
        return null;
    }

    // 兼容空格分隔（/pid 123）和冒号内联（/pid:123）两种 taskkill 参数写法
    private static boolean isProtectedTaskkillArg(String arg, String lower, String nextVal, Set<Long> protectedPids) {
        // 检查按 PID 查杀
        if ("/pid".equals(lower) || "-pid".equals(lower)) {
            return nextVal != null && isProtectedNumericTarget(nextVal, protectedPids);
        }
        if (lower.startsWith("/pid:") || lower.startsWith("-pid:")) {
            return isProtectedNumericTarget(arg.substring(5), protectedPids);
        }
        // 检查按镜像名（/im java.exe）或过滤条件（/fi）查杀
        if ("/im".equals(lower) || "-im".equals(lower)) {
            return nextVal != null && targetsPilotProcessName(nextVal, false);
        }
        if (lower.startsWith("/im:") || lower.startsWith("-im:")) {
            return targetsPilotProcessName(arg.substring(4), false);
        }
        if ("/fi".equals(lower) || "-fi".equals(lower)) {
            return nextVal != null && targetsPilotFilter(nextVal, protectedPids);
        }
        return false;
    }

    // 检查 PowerShell Stop-Process 的 -Id / -Name 及位置进程名参数
    private static String checkStopProcess(List<String> args, Set<Long> protectedPids) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i).strip();
            String lower = arg.toLowerCase(Locale.ROOT);
            boolean consumesNext = ("-id".equals(lower) || "-pid".equals(lower) || "-name".equals(lower)
                    || "-processname".equals(lower)) && i + 1 < args.size();
            String nextVal = consumesNext ? args.get(++i) : null;
            if (isProtectedStopProcessArg(arg, lower, nextVal, protectedPids)) return selfKillError("Stop-Process");
        }
        return null;
    }

    // 兼容 Stop-Process 的逗号多 PID、冒号/等号内联和无开关位置参数写法
    private static boolean isProtectedStopProcessArg(String arg, String lower, String nextVal,
            Set<Long> protectedPids) {
        // 按 PID（支持 123,456 逗号列表）查杀
        if ("-id".equals(lower) || "-pid".equals(lower)) {
            return nextVal != null && targetsAnyProtectedPid(nextVal, protectedPids);
        }
        if (lower.startsWith("-id:") || lower.startsWith("-id=")) {
            return targetsAnyProtectedPid(arg.substring(4), protectedPids);
        }
        // 按进程名（显式 -Name 或位置参数）查杀
        if ("-name".equals(lower) || "-processname".equals(lower)) {
            return nextVal != null && targetsPilotProcessName(nextVal, false);
        }
        if (lower.startsWith("-name:") || lower.startsWith("-name=")) {
            return targetsPilotProcessName(arg.substring(6), false);
        }
        return !arg.startsWith("-") && targetsPilotProcessName(arg, false);
    }

    // 扫描嵌套 shell 参数/heredoc 中的 kill/pkill/taskkill 调用片段
    private static String checkShellPayloads(List<String> payloads, Set<Long> protectedPids) {
        for (String payload : payloads) {
            String err = checkSingleShellPayload(payload, protectedPids);
            if (err != null) return err;
        }
        return null;
    }

    // 从单段 shell 脚本文本里抠出所有杀进程调用，复用直接 kill 校验逻辑
    private static String checkSingleShellPayload(String payload, Set<Long> protectedPids) {
        Matcher matcher = SHELL_KILL_INVOCATION.matcher(payload);
        while (matcher.find()) {
            List<String> subTokens = Texts.splitQuotedWords(stripLeadingShellDelimiters(matcher.group().strip()));
            if (subTokens.isEmpty()) continue;
            String subExec = bare(subTokens.getFirst());
            if (!DIRECT_KILL_BINARIES.contains(subExec)) continue;
            String err = checkDirectKill(subExec, subTokens.subList(1, subTokens.size()), protectedPids);
            if (err != null) return err;
        }
        return null;
    }

    private static String stripLeadingShellDelimiters(String snippet) {
        String result = snippet;
        while (!result.isEmpty() && ";|&`$(\n\r ".indexOf(result.charAt(0)) >= 0) {
            result = result.substring(1).strip();
        }
        return result;
    }

    // 扫描 python/node/ruby/perl/php 脚本文本：出现杀进程 API 时，禁止引用父 PID、广播 PID、Pilot 标识或受保护 PID 字面量
    private static String checkScriptPayloads(String runtime, List<String> payloads, Set<Long> protectedPids) {
        for (String payload : payloads) {
            if (!SCRIPT_KILL_CALL.matcher(payload).find()) {
                continue;
            }
            // 先查脚本 API 级别的自杀特征（ppid / kill(-1) / pilot 进程名 / 硬编码受保护 PID）
            if (PARENT_PID_REFERENCE.matcher(payload).find() || BROADCAST_OR_INIT_CALL.matcher(payload).find()
                    || WINDOWS_JAVA_OR_PILOT_TARGET.matcher(payload).find() || mentionsPilotMarker(payload)
                    || containsProtectedPidLiteral(payload, protectedPids)) {
                return selfKillError(runtime);
            }
            // 再兜底查脚本里用 subprocess/exec 拼出来的 shell kill 语句
            String nestedShellErr = checkShellPayloads(List.of(payload), protectedPids);
            if (nestedShellErr != null) {
                return selfKillError(runtime);
            }
        }
        return null;
    }

    private static boolean targetsAnyProtectedPid(String rawList, Set<Long> protectedPids) {
        for (String item : rawList.split(",")) {
            String trimmed = item.strip();
            if (isParentPidToken(trimmed) || isProtectedNumericTarget(trimmed, protectedPids)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isProtectedNumericTarget(String raw, Set<Long> protectedPids) {
        String cleaned = CommandRiskGuard.stripQuotes(raw);
        try {
            long pid = Long.parseLong(cleaned);
            long absPid = Math.abs(pid);
            return pid <= 1 || protectedPids.contains(pid) || protectedPids.contains(absPid);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static boolean containsProtectedPidLiteral(String payload, Set<Long> protectedPids) {
        Matcher matcher = NUMERIC_ARG.matcher(payload);
        while (matcher.find()) {
            Long value = tryParseLong(matcher.group());
            if (value != null && (protectedPids.contains(value) || protectedPids.contains(Math.abs(value)))) {
                return true;
            }
        }
        return false;
    }

    private static Long tryParseLong(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isParentPidToken(String token) {
        String lower = CommandRiskGuard.stripQuotes(token).toLowerCase(Locale.ROOT);
        return "$ppid".equals(lower) || "${ppid}".equals(lower) || "$pid".equals(lower) || "${pid}".equals(lower);
    }

    // 判断进程名或正则模式会不会打到 java/pilot 自身（剥掉正则首尾锚点 ^ / $ 再比对）
    private static boolean targetsPilotProcessName(String rawTarget, boolean fullMatch) {
        String cleaned = CommandRiskGuard.stripQuotes(rawTarget).toLowerCase(Locale.ROOT);
        if (cleaned.isEmpty()) {
            return false;
        }
        // 剥掉正则 ^ / $ 锚点，防止用 ^java$ 绕过精确名拦截
        String unanchored = cleaned;
        while (unanchored.startsWith("^")) {
            unanchored = unanchored.substring(1);
        }
        while (unanchored.endsWith("$")) {
            unanchored = unanchored.substring(0, unanchored.length() - 1);
        }
        // 命中受保护精确进程名、Pilot 特征词，或非 -f 模式下的 java*/pilot* 通配符即拦截
        String baseName = bare(unanchored);
        if (PROTECTED_EXACT_NAMES.contains(baseName) || PROTECTED_EXACT_NAMES.contains(unanchored)) {
            return true;
        }
        if (mentionsPilotMarker(unanchored)) {
            return true;
        }
        if (!fullMatch) {
            return baseName.startsWith("java*") || baseName.startsWith("pilot*") || "*java*".equals(baseName)
                    || "*pilot*".equals(baseName);
        }
        return false;
    }

    private static boolean targetsPilotFilter(String filter, Set<Long> protectedPids) {
        String lower = filter.toLowerCase(Locale.ROOT);
        if (lower.contains("java.exe") || lower.contains("javaw.exe") || mentionsPilotMarker(lower)) {
            return true;
        }
        return containsProtectedPidLiteral(filter, protectedPids);
    }

    private static boolean mentionsPilotMarker(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String marker : PILOT_IDENTITY_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String selfKillError(String actor) {
        return "禁止通过 " + actor + " 终止 Pilot 自身、其祖先进程或广播进程组；停止受管后台任务请使用 stop_command";
    }

    private static String bare(String executable) {
        String value = executable == null ? "" : executable.replace('\\', '/').toLowerCase(Locale.ROOT);
        int slash = value.lastIndexOf('/');
        value = slash >= 0 ? value.substring(slash + 1) : value;
        return value.replaceFirst("\\.(exe|cmd|bat)$", "");
    }
}
