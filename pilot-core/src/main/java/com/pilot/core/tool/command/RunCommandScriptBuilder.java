package com.pilot.core.tool.command;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.exec.NativeShellResolver;
import com.pilot.core.tool.command.RunCommandSegmentValidator.SegmentCheck;
import com.pilot.core.util.HostOs;

/**
 * 跨平台命令包装与脚本构造工具：
 * 负责构建 wrapper/PATH 可执行文件解析、PowerShell 5.1/7 链式退出码脚本、POSIX 单引号脚本与 shell 标识生成
 */
final class RunCommandScriptBuilder {

    static final boolean WINDOWS = HostOs.isWindows(); // 当前宿主是否为 Windows
    static final int WINDOWS_ENCODED_COMMAND_LIMIT = 28 * 1024; // 超过 28 KiB 改写沙箱临时 .ps1 并用 -File 执行
    static final String WINDOWS_TEMP_SCRIPT_PLACEHOLDER = "__PILOT_TEMP_PS1__"; // 超长 PowerShell 脚本临时文件占位符

    // Windows PowerShell 5.1 链式脚本退出码捕获：先置 null $global:LASTEXITCODE，再区分原生退出码与启动失败
    private static final String EXIT_CODE_CAPTURE =
        "; $script:pilotCode = if ($null -ne $global:LASTEXITCODE) { $global:LASTEXITCODE }"
            + " elseif ($?) { 0 } else { 1 }";
    private static final Set<String> POWERSHELL_BUILTINS = Set.of("mkdir", "md", "rmdir", "rd", "del", "erase", "copy",
        "move", "ren", "rename", "echo", "type", "set", "cd", "chdir", "cls", "dir", "new-item", "remove-item",
        "copy-item", "move-item", "get-childitem", "test-path"); // Windows 上没有独立 exe 的 PowerShell 内置/别名命令

    private RunCommandScriptBuilder() {
    }

    /**
     * 优先使用工作区构建 wrapper；否则在工作区工具链与 PATH 中解析真实可执行文件（Windows 自动包装 .cmd/.bat 与 PowerShell 内置）
     */
    static List<String> withWrapper(Path workspace, List<String> tokens, String pathEnv, Path workdir) {
        if (isEnvironmentAssignment(tokens) || (!tokens.isEmpty() && "cd".equals(tokens.get(0)))) {
            return tokens;
        }
        if (WINDOWS && isPowerShellBuiltin(tokens.get(0))) {
            return withPowershell(tokens);
        }

        String head = tokens.get(0).toLowerCase(Locale.ROOT);
        List<String> command = new ArrayList<>();
        Path wrapper = null;
        String fallbackTool = null;

        // mvn/mvnw、gradle/gradlew 优先映射工作区 wrapper；若缺失配套 wrapper jar 且系统 PATH 有可用命令则自动回退
        if ("mvn".equals(head) || "mvnw".equals(head)) {
            wrapper = resolveBuildWrapper(workspace, head, "mvn", "mvnw", pathEnv, workdir);
            fallbackTool = "mvn";
        } else if ("gradle".equals(head) || "gradlew".equals(head)) {
            wrapper = resolveBuildWrapper(workspace, head, "gradle", "gradlew", pathEnv, workdir);
            fallbackTool = "gradle";
        }

        if (wrapper != null) {
            // Git 检出或打包可能丢失执行位；只为已识别的构建 wrapper 补 /bin/sh 解释器，不执行 shell -c
            if (!HostOs.isWindows() && !Files.isExecutable(wrapper)) {
                command.add("/bin/sh");
            }
            command.add(wrapper.toAbsolutePath().toString());
        } else {
            Path resolved = CommandRuntimeEnvironment.resolveOnPath(tokens.get(0), pathEnv, workspace, workdir, WINDOWS);
            if (resolved == null && fallbackTool != null && !fallbackTool.equals(head)) {
                resolved = CommandRuntimeEnvironment.resolveOnPath(fallbackTool, pathEnv, workspace, workdir, WINDOWS);
            }
            command.add(resolved == null ? tokens.get(0) : resolved.toAbsolutePath().toString());
        }
        command.addAll(tokens.subList(1, tokens.size()));
        return needsShell(command.get(0)) ? withShell(command) : command;
    }

    static List<List<String>> withWrapperSegments(Path workspace, List<List<String>> checked,
        List<Path> segmentWorkdirs) {
        String pathEnv = System.getenv("PATH");
        List<List<String>> wrapped = new ArrayList<>(checked.size());
        for (int i = 0; i < checked.size(); i++) {
            wrapped.add(withWrapper(workspace, checked.get(i), pathEnv, segmentWorkdirs.get(i)));
        }
        return wrapped;
    }

    /**
     * 把多段命令拼成 POSIX 脚本，每段使用单引号转义避免 shell 二次解释
     */
    static String script(List<List<String>> resolved, List<SegmentCheck> checks, List<String> operators,
        List<CommandChain.Segment> segments) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < resolved.size(); i++) {
            if (i > 0) {
                out.append(' ').append(operators.get(i - 1)).append(' ');
            }
            out.append(segmentScript(resolved.get(i), checks.get(i), segments.get(i)));
        }
        return out.toString();
    }

    /**
     * 将多段命令拼成 PowerShell 5.1/7 通用左结合链式脚本，用 $pilotCode 精确保留原生退出码
     */
    static String chainScript(List<List<String>> resolved, List<SegmentCheck> checks, List<String> operators,
        List<CommandChain.Segment> segments) {
        List<String> units = new ArrayList<>();
        List<String> gates = new ArrayList<>();
        // 先把用 | 连接的相邻段揉成同一个管道单元，&& / || / ; 作为单元之间的门控连接符
        StringBuilder unit = new StringBuilder(segmentScript(resolved.get(0), checks.get(0), segments.get(0)));
        for (int i = 1; i < resolved.size(); i++) {
            String operator = operators.get(i - 1);
            String text = segmentScript(resolved.get(i), checks.get(i), segments.get(i));
            if ("|".equals(operator)) {
                unit.append(" | ").append(text);
                continue;
            }
            units.add(unit.toString());
            gates.add(operator);
            unit = new StringBuilder(text);
        }
        units.add(unit.toString());
        return chainScript(units, gates);
    }

    /**
     * 把已转义的管道单元列表拼成 PowerShell 5.1/7 通用 UTF-8 链式脚本；gates.get(k-1) 为第 k 段前的连接符
     */
    static String chainScript(List<String> units, List<String> gates) {
        StringBuilder out = new StringBuilder(NativeShellResolver.PWSH_UTF8_PREAMBLE).append("$pilotCode = 0; ");
        for (int i = 0; i < units.size(); i++) {
            String gate = i == 0 ? null : gates.get(i - 1);
            boolean gated = "&&".equals(gate) || "||".equals(gate);
            if (gated) {
                out.append("if ($pilotCode ").append("&&".equals(gate) ? "-eq" : "-ne").append(" 0) { ");
            }
            // 退出码捕获放在管道单元外层，避免块内 $? 恒为 True 或管道并发段互相覆盖
            out.append("& { $global:LASTEXITCODE = $null; ").append(units.get(i)).append(EXIT_CODE_CAPTURE)
                .append(" }");
            if (gated) {
                out.append(" }");
            }
            out.append("; ");
        }
        return out.append("exit $pilotCode").toString();
    }

    /**
     * 判断是否为 PowerShell / POSIX 独立环境变量赋值段（不能当可执行文件名解析）
     */
    static boolean isEnvironmentAssignment(List<String> tokens) {
        if (tokens == null || tokens.size() != 1) {
            return false;
        }
        String token = tokens.getFirst();
        int equals = token.indexOf('=');
        if (equals <= 0) {
            return false;
        }
        String name = token.substring(0, equals);
        return name.matches("\\$env:[A-Za-z_][A-Za-z0-9_]*") || name.matches("[A-Za-z_][A-Za-z0-9_]*");
    }

    /**
     * 判断重定向目标是否为跨平台丢弃输出空设备（/dev/null、NUL、$null）
     */
    static boolean isNullDeviceRedirect(String target) {
        if (target == null) {
            return false;
        }
        String normalized = target.strip();
        return "/dev/null".equals(normalized) || "nul".equalsIgnoreCase(normalized)
            || "$null".equalsIgnoreCase(normalized);
    }

    static boolean isLegacyWindowsPowerShell(Path shell) {
        return shell != null && "powershell.exe".equalsIgnoreCase(shell.getFileName().toString());
    }

    static List<String> segmentsDisplay(List<List<String>> segments, List<String> operators) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) {
                parts.add(operators.get(i - 1));
            }
            parts.add(String.join(" ", segments.get(i)));
        }
        return parts;
    }

    /**
     * 取命令可执行文件的叶子名（去掉目录路径与 .exe 后缀）
     */
    static String executableName(String token) {
        int slash = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        String name = slash >= 0 ? token.substring(slash + 1) : token;
        return name.endsWith(".exe") ? name.substring(0, name.length() - 4) : name;
    }

    /**
     * 生成结果尾部展示的 shell 标识，明确区分直接执行、cmd、PowerShell 与 /bin/sh
     */
    static String shellLabel(List<String> command) {
        if (command.isEmpty()) {
            return "直接执行";
        }
        String head = executableName(command.get(0)).toLowerCase(Locale.ROOT);
        return switch (head) {
            case "cmd" -> "cmd";
            case "pwsh", "powershell" -> HostOs.isWindows() ? "PowerShell" : "pwsh";
            case "sh", "bash", "zsh", "dash" -> "/bin/sh";
            default -> "直接执行";
        };
    }

    /**
     * PowerShell 单引号字面量转义（内部单引号翻倍）
     */
    static String psQuote(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    private static Path resolveBuildWrapper(Path workspace, String head, String tool, String wrapperName,
        String pathEnv, Path workdir) {
        Path wrapper = CommandRuntimeEnvironment.findWrapper(workspace, wrapperName, WINDOWS);
        if (tool.equals(head) && CommandRuntimeEnvironment.isWrapperMissingJar(workspace, wrapper, wrapperName)
            && CommandRuntimeEnvironment.resolveOnPath(tool, pathEnv, workspace, workdir, WINDOWS) != null) {
            return null;
        }
        return wrapper;
    }

    private static boolean needsShell(String executable) {
        String lower = executable.toLowerCase(Locale.ROOT);
        return lower.endsWith(".cmd") || lower.endsWith(".bat");
    }

    private static boolean isPowerShellBuiltin(String executable) {
        return POWERSHELL_BUILTINS.contains(executableName(executable).toLowerCase(Locale.ROOT));
    }

    // 把 Windows 下没有独立 exe 的内置命令（如 mkdir/copy/Remove-Item）包进 pwsh/powershell -Command 执行
    private static List<String> withPowershell(List<String> tokens) {
        // 优先找 pwsh 7，找不到回退系统自带 powershell 5.1
        Path shell = CommandRuntimeEnvironment.resolveOnPath("pwsh", System.getenv("PATH"), true);
        if (shell == null) {
            shell = CommandRuntimeEnvironment.resolveOnPath("powershell", System.getenv("PATH"), true);
        }
        if (shell == null) {
            return tokens;
        }
        // 非选项参数统一单引号转义，防止路径里的空格或 $ 被 PowerShell 二次解析
        StringBuilder script = new StringBuilder(tokens.get(0));
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            script.append(' ').append(token.startsWith("-") ? token : psQuote(token));
        }
        List<String> command = new ArrayList<>();
        command.add(shell.toString());
        command.add("-NoProfile");
        command.add("-NonInteractive");
        command.add("-Command");
        command.add(script.toString());
        return command;
    }

    private static List<String> withShell(List<String> command) {
        List<String> wrapped = new ArrayList<>(command.size() + 2);
        wrapped.add("cmd.exe");
        wrapped.add("/c");
        wrapped.addAll(command);
        return wrapped;
    }

    // 生成独立环境变量赋值段的平台脚本（Windows 转成 $env:K='V'，POSIX 用单引号赋值）
    private static String environmentAssignmentScript(String token, SegmentCheck check) {
        int equals = token.indexOf('=');
        String name = token.substring(0, equals);
        String value = token.substring(equals + 1);
        StringBuilder out = new StringBuilder();
        // 按操作系统分别拼接当前赋值与该段携带的额外环境变量前缀
        if (WINDOWS) {
            String psName = name.startsWith("$env:") ? name : "$env:" + name;
            out.append(psName).append('=').append(psQuote(value)).append("; ");
            check.getEnv().forEach(
                (key, envValue) -> out.append("$env:").append(key).append('=').append(psQuote(envValue)).append("; "));
        } else {
            out.append(name).append('=').append(CommandChain.quote(value)).append(' ');
            check.getEnv().forEach(
                (key, envValue) -> out.append(key).append('=').append(CommandChain.quote(envValue)).append(' '));
        }
        return out.toString().stripTrailing();
    }

    // 把单条已校验命令段拼成目标平台的可执行脚本片段（处理内联 cd、前缀 env、heredoc 喂入和单引号转义）
    private static String segmentScript(List<String> tokens, SegmentCheck check, CommandChain.Segment segment) {
        if (check.getCdTarget() != null) {
            return WINDOWS ? "Set-Location -LiteralPath " + psQuote(check.getCdTarget().toString())
                : "cd " + CommandChain.quote(check.getCdTarget().toString());
        }
        if (isEnvironmentAssignment(tokens)) {
            return environmentAssignmentScript(tokens.get(0), check);
        }
        StringBuilder out = new StringBuilder();
        boolean inlineHeredoc = segment.stdinText() != null;
        if (WINDOWS) {
            // PowerShell 把这段命令放进脚本块，先设置环境变量，再把输入接到命令前面。
            out.append("& { ");
            check.getEnv().forEach(
                (name, value) -> out.append("$env:").append(name).append('=').append(psQuote(value)).append("; "));
            if (inlineHeredoc) {
                // 正文可能带引号、换行或变量名，先编码再交给 PowerShell 解码，避免把内容当脚本执行。
                String encodedBody =
                    Base64.getEncoder().encodeToString(segment.stdinText().getBytes(StandardCharsets.UTF_8));
                out.append("[System.Text.Encoding]::UTF8.GetString([System.Convert]::FromBase64String('")
                    .append(encodedBody).append("')) | ");
            } else if (check.getInputRedirect() != null) {
                out.append("Get-Content -Raw -LiteralPath ").append(psQuote(check.getInputRedirect().toString()))
                    .append(" | ");
            } else if (isNullDeviceRedirect(segment.redirectFrom())) {
                out.append("$null | ");
            }
            out.append("& ").append(psQuote(tokens.get(0)));
        } else {
            if (inlineHeredoc) {
                // 把正文作为 printf 的参数传入，里面的百分号就不会被当成格式符。
                out.append("{ printf '%s' ").append(CommandChain.quote(segment.stdinText())).append(" | ");
            }
            check.getEnv()
                .forEach((name, value) -> out.append(name).append('=').append(CommandChain.quote(value)).append(' '));
            out.append(CommandChain.quote(tokens.get(0)));
        }

        for (int j = 1; j < tokens.size(); j++) {
            out.append(' ').append(WINDOWS ? psQuote(tokens.get(j)) : CommandChain.quote(tokens.get(j)));
        }
        appendRedirects(out, check, segment, inlineHeredoc);

        if (WINDOWS) {
            out.append(" }");
        } else if (inlineHeredoc) {
            out.append("; }");
        }
        return out.toString();
    }

    // 按平台语法把已校验的 stdin/stdout/stderr 重定向拼到单段脚本末尾
    private static void appendRedirects(StringBuilder out, SegmentCheck check, CommandChain.Segment segment,
        boolean inlineHeredoc) {
        // 先拼 POSIX 输入重定向，再拼 stdout 覆盖/追加或空设备丢弃
        appendPosixInputRedirect(out, check, segment, inlineHeredoc);
        if (check.getRedirect() != null) {
            out.append(check.isAppend() ? " >> " : " > ");
            out.append(
                WINDOWS ? psQuote(check.getRedirect().toString()) : CommandChain.quote(check.getRedirect().toString()));
        } else if (isNullDeviceRedirect(segment.redirectTo())) {
            out.append(WINDOWS ? " > $null" : " > /dev/null");
        }
        // 最后拼 stderr 合并(2>&1)、丢弃或写文件
        if (segment.mergeStderr()) {
            out.append(" 2>&1");
        } else if (segment.discardStderr()) {
            out.append(WINDOWS ? " 2>$null" : " 2>/dev/null");
        } else if (check.getStderrRedirect() != null) {
            out.append(check.isStderrAppend() ? " 2>> " : " 2> ");
            out.append(WINDOWS ? psQuote(check.getStderrRedirect().toString())
                : CommandChain.quote(check.getStderrRedirect().toString()));
        }
    }

    private static void appendPosixInputRedirect(StringBuilder out, SegmentCheck check, CommandChain.Segment segment,
        boolean inlineHeredoc) {
        if (WINDOWS || inlineHeredoc) return;
        if (check.getInputRedirect() != null) {
            out.append(" < ").append(CommandChain.quote(check.getInputRedirect().toString()));
        } else if (isNullDeviceRedirect(segment.redirectFrom())) {
            out.append(" < /dev/null");
        }
    }
}
