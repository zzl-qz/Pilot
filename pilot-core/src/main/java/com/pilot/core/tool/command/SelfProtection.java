package com.pilot.core.tool.command;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 命令层的自保护：不允许从工具里杀掉正在服务本次运行的进程（以及它的父进程）。
 *
 * <p>这不是权限系统，而是“不要把自己弄死”的常识护栏。真正停止后台任务应使用
 * {@code stop_command}，它只停本会话启动并记录了 taskId 的进程。
 */
final class SelfProtection {
    private static final Pattern SHELL_KILL_CALL =
        Pattern.compile("(?i)(?:^|[;&|\\s`$(])(?:kill|pkill|killall|taskkill|stop-process)\\b");
    private static final Pattern PYTHON_KILL_CALL = Pattern
        .compile("(?i)\\b(?:os\\.kill(?:pg)?|signal\\.sig(?:kill|term)|psutil\\.process|taskkill|pkill|killall)\\b");
    private static final Pattern RUBY_KILL_CALL =
        Pattern.compile("(?i)\\b(?:process\\.kill|taskkill|pkill|killall)\\b");
    private static final Pattern PHP_KILL_CALL =
        Pattern.compile("(?i)\\b(?:posix_kill|proc_terminate|taskkill|pkill|killall)\\b");
    private static final Pattern PERL_KILL_CALL = Pattern.compile(
        "(?i)\\b(?:kill\\s*\\(|kill\\s+(?:['\"]?(?:9|term|kill|int)['\"]?|-[a-z0-9]+)\\s*,|taskkill|pkill|killall)\\b");

    private SelfProtection() {
    }

    /** 返回错误文本；允许执行时返回 {@code null}。 */
    static String check(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        String executable = bare(tokens.getFirst());
        List<String> args =
            tokens.subList(1, tokens.size()).stream().map(value -> value.toLowerCase(Locale.ROOT)).toList();
        if (Set.of("kill", "taskkill", "pkill", "killall", "stop-process").contains(executable)) {
            return "不要从命令里杀进程；停止后台任务请用 stop_command（只停本会话启动的 taskId）";
        }
        if ("node".equals(executable) && args.stream().anyMatch(arg -> arg.contains("process.kill")
            || arg.contains("taskkill") || arg.contains("stop-process") || arg.contains("child_process"))) {
            return "不要在 node -e 脚本里杀进程；停止后台任务请用 stop_command，避免误杀 Pilot 自身";
        }
        if (Set.of("python", "python3").contains(executable)
            && args.stream().anyMatch(arg -> PYTHON_KILL_CALL.matcher(arg).find())) {
            return "不要在 python 脚本里杀进程；停止后台任务请用 stop_command，避免误杀 Pilot 自身";
        }
        if ("ruby".equals(executable) && args.stream().anyMatch(arg -> RUBY_KILL_CALL.matcher(arg).find())) {
            return "不要在 ruby 脚本里杀进程；停止后台任务请用 stop_command，避免误杀 Pilot 自身";
        }
        if ("php".equals(executable) && args.stream().anyMatch(arg -> PHP_KILL_CALL.matcher(arg).find())) {
            return "不要在 php 脚本里杀进程；停止后台任务请用 stop_command，避免误杀 Pilot 自身";
        }
        if ("perl".equals(executable) && args.stream().anyMatch(arg -> PERL_KILL_CALL.matcher(arg).find())) {
            return "不要在 perl 脚本里杀进程；停止后台任务请用 stop_command，避免误杀 Pilot 自身";
        }
        if (Set.of("sh", "bash", "zsh", "dash", "fish", "cmd", "powershell", "pwsh").contains(executable)
            && args.stream().anyMatch(arg -> SHELL_KILL_CALL.matcher(arg).find())) {
            return "不要在嵌套 shell 脚本里杀进程；停止后台任务请用 stop_command，避免误杀 Pilot 自身";
        }
        return null;
    }

    private static String bare(String executable) {
        String value = executable == null ? "" : executable.replace('\\', '/').toLowerCase(Locale.ROOT);
        int slash = value.lastIndexOf('/');
        value = slash >= 0 ? value.substring(slash + 1) : value;
        return value.replaceFirst("\\.(exe|cmd|bat)$", "");
    }
}
