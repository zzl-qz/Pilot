package com.pilot.core.tool.command;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 命令层的自保护：仅禁止从工具里杀掉正在服务本次运行的 Pilot 进程及其祖先进程，或发广播信号误杀整组用户进程。
 *
 * <p>不对 Node {@code child_process}、Python {@code signal}/{@code os.kill}、普通 {@code kill <dev-pid>} 或
 * {@code pkill -f <app>} 做一刀切封禁，确保开发调试、信号单测与本地进程清理正常工作。
 */
final class SelfProtection {
    private static final int MAX_ANCESTOR_DEPTH = 16;
    private static final Set<String> DIRECT_KILL_BINARIES = Set.of("kill", "taskkill", "pkill", "killall",
        "stop-process");
    private static final Set<String> SCRIPT_RUNTIMES = Set.of("node", "python", "python3", "ruby", "php", "perl");
    private static final Set<String> SHELL_WRAPPERS =
        Set.of("sh", "bash", "zsh", "dash", "fish", "cmd", "powershell", "pwsh");
    private static final Set<String> PROTECTED_EXACT_NAMES =
        Set.of("java", "javaw", "pilot", "pilot-server", "pilot-desktop", "*", ".*", ".+", ".");
    private static final List<String> PILOT_IDENTITY_MARKERS =
        List.of("pilot-server", "pilot-desktop", "com.pilot", "pilot.jar");
    private static final Set<String> KILL_VALUED_FLAGS = Set.of("-s", "-n", "--signal");
    private static final Set<String> PKILL_VALUED_FLAGS = Set.of("-u", "-U", "-G", "-g", "-P", "-s", "-t", "-F", "-o",
        "-n", "--signal");

    private static final Pattern SHELL_KILL_INVOCATION =
        Pattern.compile("(?i)(?:^|[;&|\\n`$(])\\s*(?:kill|pkill|killall|taskkill|stop-process)\\b[^;&|\\n]*");
    private static final Pattern SCRIPT_KILL_CALL = Pattern.compile(
        "(?i)\\b(?:process\\.kill|os\\.kill(?:pg)?|psutil\\.process|posix_kill|proc_terminate|taskkill|pkill|killall|"
            + "stop-process)\\b|\\bkill\\s*(?:\\(|['\"]?(?:\\d+|term|kill|int|hup|quit)['\"]?\\s*,|-[a-z0-9]+\\s*,)");
    private static final Pattern PARENT_PID_REFERENCE =
        Pattern.compile("(?i)(?:\\bprocess\\.ppid\\b|\\bos\\.getppid\\s*\\(|\\bprocess\\.ppid\\b|"
            + "\\bposix_getppid\\s*\\(|\\bgetppid\\b|\\$\\{?ppid\\}?)");
    private static final Pattern NUMERIC_ARG = Pattern.compile("(?<![A-Za-z0-9_.])-?\\d+(?![A-Za-z0-9_.])");
    private static final Pattern BROADCAST_OR_INIT_CALL = Pattern.compile(
        "(?i)(?:(?:process\\.kill|os\\.kill(?:pg)?|posix_kill|psutil\\.process)\\s*\\(\\s*(?:-1|0|1)\\b|"
            + "\\bkill\\s*(?:\\(\\s*[^,)]+,\\s*(?:-1|0|1)\\b|\\s+[^,;]+,\\s*(?:-1|0|1)\\b))");
    private static final Pattern WINDOWS_JAVA_OR_PILOT_TARGET =
        Pattern.compile("(?i)(?:/im|\\-name|\\-processname)\\s*[:=]?\\s*['\"]?(?:java|javaw|pilot[^\\s'\"]*|\\*)");

    private SelfProtection() {
    }

    /** 返回错误文本；允许执行时返回 {@code null}。 */
    static String check(List<String> tokens) {
        return check(tokens, null);
    }

    /** 检查命令参数及可选的字面量 heredoc 标准输入，防止误杀 Pilot 自身或其祖先进程。 */
    static String check(List<String> tokens, String stdinText) {
        return check(tokens, stdinText, currentProtectedPids());
    }

    static String check(List<String> tokens, String stdinText, Set<Long> protectedPids) {
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        String executable = bare(tokens.getFirst());
        if (DIRECT_KILL_BINARIES.contains(executable)) {
            return checkDirectKill(executable, tokens.subList(1, tokens.size()), protectedPids);
        }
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
                // 第一个 -9 / -TERM / -15 视为信号选项；仅当后无其他参数时可能是 kill -1 误用。
                sawSignal = true;
                continue;
            }
            if (isParentPidToken(arg) || isProtectedNumericTarget(arg, protectedPids)) {
                return selfKillError("kill");
            }
        }
        return null;
    }

    private static String checkPatternKill(String executable, List<String> args) {
        boolean fullMatch = false;
        boolean afterDoubleDash = false;
        List<String> targets = new ArrayList<>();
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
                if ("-f".equals(arg) || "--full".equals(arg)
                    || (!arg.startsWith("--") && arg.indexOf('f') > 0 && !arg.startsWith("-SIG"))) {
                    fullMatch = true;
                }
                if (PKILL_VALUED_FLAGS.contains(arg)) {
                    i++;
                }
                continue;
            }
            targets.add(arg);
        }
        for (String target : targets) {
            if (targetsPilotProcessName(target, fullMatch)) {
                return selfKillError(executable);
            }
        }
        return null;
    }

    private static String checkTaskkill(List<String> args, Set<Long> protectedPids) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i).strip();
            String lower = arg.toLowerCase(Locale.ROOT);
            if ("/pid".equals(lower) || "-pid".equals(lower)) {
                if (i + 1 < args.size() && isProtectedNumericTarget(args.get(++i), protectedPids)) {
                    return selfKillError("taskkill");
                }
            } else if (lower.startsWith("/pid:") || lower.startsWith("-pid:")) {
                if (isProtectedNumericTarget(arg.substring(5), protectedPids)) {
                    return selfKillError("taskkill");
                }
            } else if ("/im".equals(lower) || "-im".equals(lower)) {
                if (i + 1 < args.size() && targetsPilotProcessName(args.get(++i), false)) {
                    return selfKillError("taskkill");
                }
            } else if (lower.startsWith("/im:") || lower.startsWith("-im:")) {
                if (targetsPilotProcessName(arg.substring(4), false)) {
                    return selfKillError("taskkill");
                }
            } else if ("/fi".equals(lower) || "-fi".equals(lower)) {
                if (i + 1 < args.size() && targetsPilotFilter(args.get(++i), protectedPids)) {
                    return selfKillError("taskkill");
                }
            }
        }
        return null;
    }

    private static String checkStopProcess(List<String> args, Set<Long> protectedPids) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i).strip();
            String lower = arg.toLowerCase(Locale.ROOT);
            if ("-id".equals(lower) || "-pid".equals(lower)) {
                if (i + 1 < args.size() && targetsAnyProtectedPid(args.get(++i), protectedPids)) {
                    return selfKillError("Stop-Process");
                }
            } else if (lower.startsWith("-id:") || lower.startsWith("-id=")) {
                if (targetsAnyProtectedPid(arg.substring(4), protectedPids)) {
                    return selfKillError("Stop-Process");
                }
            } else if ("-name".equals(lower) || "-processname".equals(lower)) {
                if (i + 1 < args.size() && targetsPilotProcessName(args.get(++i), false)) {
                    return selfKillError("Stop-Process");
                }
            } else if (lower.startsWith("-name:") || lower.startsWith("-name=")) {
                if (targetsPilotProcessName(arg.substring(6), false)) {
                    return selfKillError("Stop-Process");
                }
            } else if (!arg.startsWith("-") && targetsPilotProcessName(arg, false)) {
                return selfKillError("Stop-Process");
            }
        }
        return null;
    }

    private static String checkShellPayloads(List<String> payloads, Set<Long> protectedPids) {
        for (String payload : payloads) {
            Matcher matcher = SHELL_KILL_INVOCATION.matcher(payload);
            while (matcher.find()) {
                String snippet = matcher.group().strip();
                while (!snippet.isEmpty() && ";|&`$(\n\r ".indexOf(snippet.charAt(0)) >= 0) {
                    snippet = snippet.substring(1).strip();
                }
                List<String> subTokens = splitSimpleWords(snippet);
                if (subTokens.isEmpty()) {
                    continue;
                }
                String subExec = bare(subTokens.getFirst());
                if (DIRECT_KILL_BINARIES.contains(subExec)) {
                    String err = checkDirectKill(subExec, subTokens.subList(1, subTokens.size()), protectedPids);
                    if (err != null) {
                        return err;
                    }
                }
            }
        }
        return null;
    }

    private static String checkScriptPayloads(String runtime, List<String> payloads, Set<Long> protectedPids) {
        for (String payload : payloads) {
            if (!SCRIPT_KILL_CALL.matcher(payload).find()) {
                continue;
            }
            if (PARENT_PID_REFERENCE.matcher(payload).find() || BROADCAST_OR_INIT_CALL.matcher(payload).find()
                || WINDOWS_JAVA_OR_PILOT_TARGET.matcher(payload).find()
                || mentionsPilotMarker(payload)
                || containsProtectedPidLiteral(payload, protectedPids)) {
                return selfKillError(runtime);
            }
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
        String cleaned = stripQuotes(raw);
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
            try {
                long value = Long.parseLong(matcher.group());
                long abs = Math.abs(value);
                if (protectedPids.contains(value) || protectedPids.contains(abs)) {
                    return true;
                }
            } catch (NumberFormatException ignored) {
                // Ignore numbers outside long range.
            }
        }
        return false;
    }

    private static boolean isParentPidToken(String token) {
        String lower = stripQuotes(token).toLowerCase(Locale.ROOT);
        return "$ppid".equals(lower) || "${ppid}".equals(lower) || "$pid".equals(lower) || "${pid}".equals(lower);
    }

    private static boolean targetsPilotProcessName(String rawTarget, boolean fullMatch) {
        String cleaned = stripQuotes(rawTarget).toLowerCase(Locale.ROOT);
        if (cleaned.isEmpty()) {
            return false;
        }
        String unanchored = cleaned;
        while (unanchored.startsWith("^")) {
            unanchored = unanchored.substring(1);
        }
        while (unanchored.endsWith("$")) {
            unanchored = unanchored.substring(0, unanchored.length() - 1);
        }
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

    private static List<String> splitSimpleWords(String text) {
        List<String> words = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (Character.isWhitespace(ch)) {
                if (!current.isEmpty()) {
                    words.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(ch);
            }
        }
        if (!current.isEmpty()) {
            words.add(current.toString());
        }
        return words;
    }

    private static String selfKillError(String actor) {
        return "禁止通过 " + actor + " 终止 Pilot 自身、其祖先进程或广播进程组；停止受管后台任务请使用 stop_command";
    }

    private static String stripQuotes(String value) {
        String s = value == null ? "" : value.strip();
        boolean quoted =
            s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")));
        return quoted ? s.substring(1, s.length() - 1).strip() : s;
    }

    private static String bare(String executable) {
        String value = executable == null ? "" : executable.replace('\\', '/').toLowerCase(Locale.ROOT);
        int slash = value.lastIndexOf('/');
        value = slash >= 0 ? value.substring(slash + 1) : value;
        return value.replaceFirst("\\.(exe|cmd|bat)$", "");
    }
}
