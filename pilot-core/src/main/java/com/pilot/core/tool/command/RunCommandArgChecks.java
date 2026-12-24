package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.nativebridge.PilotNativeShell;
import com.pilot.core.tool.command.RunCommandSegmentValidator.SegmentCheck;
import com.pilot.core.workspace.PathValidator;

/**
 * 命令专项参数与静态边界校验工具：
 * 负责包管理器目录选择器、git 写操作路径/提交消息、直接 argv 安全红线、interactive/pty 组合及静态只读判定
 */
final class RunCommandArgChecks {

    private static final Set<String> DIRECT_ARGV_DISALLOWED_BINARIES =
        Set.of("sh", "bash", "zsh", "dash", "fish", "csh", "tcsh", "ksh", "cmd", "cmd.exe", "cmd.com", "powershell",
            "powershell.exe", "pwsh", "pwsh.exe", "env", "env.exe", "sudo", "su", "doas", "pkexec");
    private static final List<String> SHELL_CONTROL_KEYWORDS = List.of(" if ", " then ", " fi ", " for ", " while ",
        " until ", " do ", " done ", " case ", " esac ", " function ");
    private static final Set<String> NODE_PACKAGE_MANAGERS = Set.of("npm", "pnpm", "yarn", "bun");
    private static final Set<String> DIR_SELECTOR_FLAGS = Set.of("--prefix", "--dir", "--cwd", "-C");
    private static final List<String> DIR_SELECTOR_PREFIXES = List.of("--prefix=", "--dir=", "--cwd=");

    private RunCommandArgChecks() {
    }

    /**
     * 仅当单行无危险构造且仅因未加引号的括号/Windows 反斜杠导致 Bash 语法报错时，才允许回退到字面量转义的 CommandChain
     */
    static boolean canFallbackLiteralSyntaxError(String raw, PilotNativeShell.ShellInspection ast) {
        // 只要 AST 识别出任何控制流、命令替换、eval、危险转义或包含换行，一律不回退，宁可报错也不漏放
        if (!ast.parsed() || !ast.hasSyntaxError() || ast.depthExceeded() || ast.hasControlFlow() || ast.hasBackground()
            || ast.hasCommandSubstitution() || ast.hasProcessSubstitution() || ast.hasEvalOrSource()
            || ast.hasUnsafeAnsiCString() || ast.hasUnsafeDotnetCall() || ast.hasDynamicCommandName()
            || raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) {
            return false;
        }
        // 再挡一遍 shell 控制流关键字，最后确认 CommandChain 能完整按字面量解析才放行回退
        String lower = " " + raw.toLowerCase(Locale.ROOT) + " ";
        for (String kw : SHELL_CONTROL_KEYWORDS) {
            if (lower.contains(kw)) {
                return false;
            }
        }
        return CommandChain.parse(raw).error() == null;
    }

    /**
     * 仅按命令文本判断只读性；必然被策略拒绝的命令按只读放行到执行层直接报错，避免先弹窗审批再报错
     */
    static boolean staticReadOnly(PathValidator paths, String raw) {
        if (raw == null || raw.isBlank()) {
            return true;
        }
        CommandChain.Parsed parsed = CommandChain.parse(raw);
        if (parsed.error() != null) {
            return true;
        }

        // 逐段检查：任一段命中硬红线/自保护/禁止规则就直接返回 true 让执行层报错，否则所有段都只读才算只读
        boolean readOnly = true;
        for (CommandChain.Segment segment : parsed.segments()) {
            CommandPolicy.Prefix prefix = CommandPolicy.prefix(segment.tokens());
            if (prefix.error() != null || prefix.tokens().isEmpty()) {
                return true;
            }
            List<String> tokens = prefix.tokens();
            if (CommandPolicy.blocked(tokens, paths.root(), paths) != null || SelfProtection.check(tokens) != null
                || (!CommandPolicy.confirms(tokens) && CommandPolicy.forbidden(tokens) != null)
                || CommandPolicy.arguments(tokens, paths.root(), paths) != null) {
                return true;
            }
            readOnly &= CommandPolicy.readOnly(tokens);
        }
        return readOnly;
    }

    // 校验 interactive 与 pty 标志的前置组合约束（都必须配 background=true 且仅支持单条无重定向命令）
    static String validateInteractiveAndPty(RunCommandArgs args, boolean supportsTasks, boolean background,
        boolean chained, boolean redirected, String stdinText) {
        boolean interactive = Boolean.TRUE.equals(args.getInteractive());
        boolean pty = Boolean.TRUE.equals(args.getPty());
        String interactiveError = interactive
            ? validateInteractiveOptions(supportsTasks, background, chained, redirected, stdinText) : null;
        if (interactiveError != null) return interactiveError;
        if (!pty) return null;
        if (!supportsTasks) return "ERROR: 当前运行环境不支持 PTY 伪终端命令";
        if (!background || !interactive) return "ERROR: pty=true 需要同时设置 background=true 与 interactive=true";
        if (chained || redirected) return "ERROR: pty=true 只支持单条命令，不能串联、管道或重定向";
        return null;
    }

    // 校验交互式输入通道的约束：前台调用和 heredoc 均不能开启 interactive
    private static String validateInteractiveOptions(boolean supportsTasks, boolean background, boolean chained,
        boolean redirected, String stdinText) {
        if (!supportsTasks) return "ERROR: 当前运行环境不支持交互式命令";
        if (!background) return "ERROR: interactive 只能配 background=true；前台调用等不到输入";
        if (chained || redirected) return "ERROR: interactive 只支持单条命令，不能串联、管道或重定向";
        if (stdinText != null) return "ERROR: heredoc 与 interactive=true 不能混用";
        return null;
    }

    /**
     * 包管理器目录选择参数（--prefix/--dir/--cwd/-C）必须严格落在当前工作区边界内
     */
    static String checkPackageDirectory(List<String> tokens, Path workdir, PathValidator paths) {
        if (!NODE_PACKAGE_MANAGERS.contains(tokens.getFirst().toLowerCase(Locale.ROOT))) return null;
        for (int index = 1; index < tokens.size(); index++) {
            String token = tokens.get(index);
            boolean splitFlag = DIR_SELECTOR_FLAGS.contains(token);
            if (splitFlag && index + 1 >= tokens.size()) return token + " 缺少目录";
            String[] pair = splitFlag ? new String[] {token, tokens.get(++index)} : extractAttachedDirSelector(token);
            if (pair == null) continue;
            String error = validatePackageDirectoryTarget(pair[0], pair[1], workdir, paths);
            if (error != null) return error;
        }
        return null;
    }

    // 拆出 --prefix=/path、--dir=/path、--cwd=/path 这类等号紧贴形态的 [标志名, 目录值]
    private static String[] extractAttachedDirSelector(String token) {
        for (String flag : DIR_SELECTOR_PREFIXES) {
            if (token.startsWith(flag)) {
                return new String[] {flag.substring(0, flag.length() - 1), token.substring(flag.length())};
            }
        }
        return null;
    }

    // 校验目录选择器给出的路径真实存在且在工作区内
    private static String validatePackageDirectoryTarget(String selector, String value, Path workdir,
        PathValidator paths) {
        if (value.isBlank() || value.startsWith("-")) return selector + " 缺少目录";
        try {
            Path selected = paths.resolve(workdir.resolve(value).toString());
            return Files.isDirectory(selected) ? null : selector + " 不是现有工作区目录：" + value;
        } catch (RuntimeException e) {
            return selector + " 必须指向工作区内的目录：" + value;
        }
    }

    /**
     * 校验 git 写操作：commit 必须非交互指定消息，且目标路径规范化后必须落在工作区内
     */
    static String checkGitWrite(List<String> tokens, String sub, int subIndex, Path workdir, PathValidator paths) {
        // git commit 不带 -m / -F / --no-edit 等消息参数会拉起默认编辑器卡死子进程
        List<String> subArgs = tokens.subList(subIndex + 1, tokens.size());
        boolean hasMessage = subArgs.stream().anyMatch(RunCommandArgChecks::isGitCommitNonInteractiveMessageFlag);
        if ("commit".equals(sub) && !hasMessage) {
            return "git commit 必须带 -m \"提交说明\"（或 --no-edit），否则会打开编辑器并卡住";
        }

        // 跳过 -m/-F/--author 等选项值，仅对路径参数做绝对路径与 ".." 越界检查
        boolean skipNext = false;
        for (String token : subArgs) {
            if (skipNext) {
                skipNext = false;
                continue;
            }
            if (isGitValuedCommitFlag(token)) {
                skipNext = true;
                continue;
            }
            if (token.startsWith("-")) {
                continue;
            }
            boolean absolute = token.startsWith("/") || token.startsWith("\\") || token.matches("^[A-Za-z]:.*");
            if (!absolute && !token.contains("..")) continue;
            if (workdir == null || paths == null) return "git " + sub + " 只允许工作区内的相对路径: " + token;
            try {
                paths.resolveWritable(workdir.resolve(token).toString());
            } catch (RuntimeException e) {
                return "git " + sub + " 只允许工作区内的相对路径: " + token;
            }
        }
        return null;
    }

    // 校验直启 argv 通道的参数数组：禁止空字符、换行符以及直接调起 shell/env/sudo 等逃逸入口
    static String validateDirectArgv(List<String> argv) {
        if (argv == null || argv.isEmpty()) {
            return "argv 不能为空";
        }
        // 任一参数含 \0 都会截断底层 C 字符串，可执行文件名里也不允许带换行
        for (String arg : argv) {
            if (arg == null || arg.indexOf('\0') >= 0) {
                return "命令参数包含非法 NUL 字符";
            }
        }
        String first = argv.getFirst();
        if (first.isBlank() || first.indexOf('\n') >= 0 || first.indexOf('\r') >= 0) {
            return "非法可执行文件名";
        }

        // Windows 允许文件名尾部带 '.' 或空格（如 "cmd.exe."），剥干净后再对照禁用表防止绕过
        String leaf = CommandPolicy.leaf(first);
        while (leaf.endsWith(".") || leaf.endsWith(" ")) {
            leaf = leaf.substring(0, leaf.length() - 1);
        }
        if (leaf.isEmpty() || DIRECT_ARGV_DISALLOWED_BINARIES.contains(leaf)) {
            return "为防止 shell 注入，受限命令执行器禁止直接调用 shell/提权程序: " + leaf;
        }
        return null;
    }

    // 解析直启 argv 的工作目录，越界或不存在返回 null
    static Path resolveDirectWorkdir(PathValidator paths, Path workingDir) {
        try {
            Path target = workingDir == null ? paths.root() : workingDir.toAbsolutePath().normalize();
            Path resolved = paths.resolve(target.toString());
            return Files.isDirectory(resolved) ? resolved : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // 受限直启通道不弹窗审批，策略错误、出沙箱安装或需二次确认的高危命令一律直接拒绝
    static String directArgvPolicyError(SegmentCheck check) {
        if (check.getError() != null) {
            return check.getError();
        }
        if (check.getHostInstallReason() != null) {
            return "受限 E2E 命令不支持脱离沙箱的宿主机安装操作：" + check.getHostInstallReason();
        }
        if (check.getConfirmReason() != null) {
            return "受限 E2E 命令拒绝高危需确认命令：" + check.getConfirmReason();
        }
        return null;
    }

    // 判断是否为免交互提交消息选项（含 -am 这类合并短选项里的 m）
    private static boolean isGitCommitNonInteractiveMessageFlag(String token) {
        return "-m".equals(token) || "--message".equals(token) || token.startsWith("--message=") || "-F".equals(token)
            || "--file".equals(token) || token.startsWith("--file=") || "--no-edit".equals(token) || "-C".equals(token)
            || "--reuse-message".equals(token) || token.startsWith("--reuse-message=")
            || (token.startsWith("-") && !token.startsWith("--") && token.length() > 1 && token.indexOf('m', 1) > 0);
    }

    // 判断是否为下一个参数是文本值的 git commit 选项（防止把提交说明或日期当路径检查）
    private static boolean isGitValuedCommitFlag(String token) {
        return "-m".equals(token) || "--message".equals(token) || "-F".equals(token) || "--file".equals(token)
            || "-C".equals(token) || "--reuse-message".equals(token) || "--author".equals(token)
            || "--date".equals(token) || (token.startsWith("-") && !token.startsWith("--") && token.endsWith("m"));
    }
}
