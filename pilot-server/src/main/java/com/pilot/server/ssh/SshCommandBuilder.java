package com.pilot.server.ssh;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台 OpenSSH 命令构造器：负责三端 ssh/ssh.exe 探测、防选项注入参数构造、
 * POSIX 单引号安全转义以及交互式 -tt 终端命令生成。
 */
@Component
@Slf4j
public class SshCommandBuilder {

    public static final String PROBE_UNAME_MARKER = "__PILOT_UNAME__="; // 探测输出中的内核信息前缀
    public static final String PROBE_PWD_MARKER = "__PILOT_PWD__="; // 探测输出中的登录目录前缀
    public static final String PROBE_WS_MARKER = "__PILOT_WS__="; // 探测输出中的工作目录状态前缀
    public static final String LS_DIR_MARKER = "__PILOT_DIR__="; // 列目录输出中的规范绝对路径前缀
    public static final String LS_ERR_MARKER = "__PILOT_ERR__="; // 列目录输出中的错误状态前缀
    public static final String SERVER_ALIVE_INTERVAL = "30"; // OpenSSH 心跳发送周期（秒）
    public static final String SERVER_ALIVE_COUNT_MAX = "3"; // OpenSSH 允许丢失的心跳上限

    private static final List<String> POSIX_FALLBACK_PATHS = List.of("/usr/bin/ssh", "/usr/local/bin/ssh", "/bin/ssh"); // POSIX 常见 OpenSSH 安装路径
    private static final String WINDOWS_OPENSSH_SUBPATH = "System32\\OpenSSH\\ssh.exe"; // Windows 内置 OpenSSH 客户端相对路径

    /** 探测当前宿主机的 OpenSSH 客户端二进制路径（支持 Windows / macOS / Linux） */
    public Optional<String> resolveSshBinary() {
        return resolveSshBinary(HostOs.isWindows(), System.getenv("PATH"), System.getenv("SystemRoot"),
            SshCommandBuilder::isExecutableFile);
    }

    /** 可测试的纯函数版本：按目标平台与 PATH/SystemRoot 解析 ssh/ssh.exe */
    public Optional<String> resolveSshBinary(boolean windows, String pathEnv, String systemRoot,
        Predicate<Path> executableCheck) {
        String binaryName = windows ? "ssh.exe" : "ssh";
        String pathSeparator = windows ? ";" : ":";
        // 先从用户自己的 PATH 找，找不到再检查各系统的常见安装位置。
        Path onPath = findOnPath(binaryName, pathEnv, pathSeparator, executableCheck);
        if (onPath != null) {
            return Optional.of(formatResolvedPath(onPath, windows));
        }
        if (windows) return resolveWindowsFallback(systemRoot, executableCheck);
        for (String fallback : POSIX_FALLBACK_PATHS) {
            Path candidate = Path.of(fallback);
            if (executableCheck.test(candidate)) {
                return Optional.of(fallback);
            }
        }
        return Optional.empty();
    }

    /** 返回跨平台缺失 OpenSSH 客户端时的可操作安装提示 */
    public static String missingSshHint(boolean windows, boolean mac) {
        if (windows) {
            return "未检测到 OpenSSH 客户端（ssh.exe）。请在 Windows「设置 -> 系统 -> 可选功能」安装 OpenSSH 客户端，"
                + "或以管理员运行：Add-WindowsCapability -Online -Name OpenSSH.Client~~~~0.0.1.0";
        }
        if (mac) {
            return "未检测到 ssh 客户端，请确认 /usr/bin/ssh 存在或通过 Xcode Command Line Tools 恢复系统 OpenSSH。";
        }
        return "未检测到 ssh 客户端，请先安装 OpenSSH 客户端（例如 Ubuntu/Debian 执行 sudo apt install -y openssh-client，"
            + "RHEL/Rocky 执行 sudo dnf install -y openssh-clients）。";
    }

    /** 构造单次连通性探测命令（检测 OS、登录目录与工作目录是否存在） */
    public List<String> buildProbeCommand(SshHostConfig config, String sshBinary, String userHome) {
        Checks.isNotNull(config, "SSH 主机配置不能为空");
        StringBuilder script = new StringBuilder();
        script.append("printf '").append(PROBE_UNAME_MARKER).append("'; uname -a; ");
        script.append("printf '").append(PROBE_PWD_MARKER).append("'; pwd; ");
        if (!config.remoteWorkspace().isEmpty()) {
            String wsExpr = remotePathExpression(config.remoteWorkspace());
            script.append("if [ -d ").append(wsExpr).append(" ]; then printf '").append(PROBE_WS_MARKER)
                .append("EXISTS\\n'; else printf '").append(PROBE_WS_MARKER).append("MISSING\\n'; fi");
        } else {
            script.append("printf '").append(PROBE_WS_MARKER).append("UNSET\\n'");
        }
        return buildBaseArgv(config, sshBinary, userHome, true, script.toString());
    }

    /** 构造远程目录列表命令（兼容 GNU coreutils 与 BusyBox/Alpine） */
    public List<String> buildListDirectoryCommand(SshHostConfig config, String targetDir, String sshBinary,
        String userHome) {
        Checks.isNotNull(config, "SSH 主机配置不能为空");
        String cleanTarget = SshHostConfig.validateRemotePath(targetDir, "远程目录路径");
        String resolvedDir = cleanTarget.isEmpty() ? "~" : cleanTarget;
        String dirExpr = remotePathExpression(resolvedDir);
        String script = "dir=" + dirExpr + "; " + "if [ ! -d \"$dir\" ]; then printf '" + LS_ERR_MARKER
            + "NOT_DIR\\n'; exit 2; fi; " + "printf '" + LS_DIR_MARKER + "%s\\n' \"$(cd -- \"$dir\" && pwd)\"; "
            + "LC_ALL=C ls -la -- \"$dir\"";
        return buildBaseArgv(config, sshBinary, userHome, true, script);
    }

    /** 构造非交互式远程命令执行 argv（带 BatchMode=yes、-- 终止符与安全单引号工作目录切换） */
    public List<String> buildExecCommand(SshHostConfig config, String remoteCommand, String workdir, String sshBinary,
        String userHome) {
        Checks.isNotNull(config, "SSH 主机配置不能为空");
        String cleanCommand = Checks.isNotBlank(remoteCommand, "远程执行命令不能为空");
        Checks.isTrue(cleanCommand.indexOf('\0') < 0, "远程执行命令不能包含 NUL 字节");
        String cleanWorkdir = SshHostConfig.validateRemotePath(workdir, "执行目录");
        String effectiveWorkdir = cleanWorkdir.isEmpty() ? config.remoteWorkspace() : cleanWorkdir;
        String remoteScript = effectiveWorkdir.isEmpty() ? cleanCommand
            : "cd -- " + remotePathExpression(effectiveWorkdir) + " && (\n" + cleanCommand + "\n)";
        return buildBaseArgv(config, sshBinary, userHome, true, remoteScript);
    }

    /** 构造交互式 PTY 终端桥接命令（使用 -tt 分配伪终端，允许密码/密钥口令交互，并在存在工作目录时自动切入） */
    public List<String> buildInteractiveCommand(SshHostConfig config, String sshBinary, String userHome) {
        Checks.isNotNull(config, "SSH 主机配置不能为空");
        String remoteScript = null;
        if (!config.remoteWorkspace().isEmpty()) {
            String wsExpr = remotePathExpression(config.remoteWorkspace());
            remoteScript = "cd -- " + wsExpr + " && exec \"${SHELL:-/bin/sh}\" -l";
        }
        return buildBaseArgv(config, sshBinary, userHome, false, remoteScript);
    }

    /** 将 argv 格式化为可安全写入本地交互式终端的启动命令行（兼容 POSIX shell / PowerShell / cmd.exe） */
    public String formatShellLaunchLine(List<String> argv, String localShell, boolean windows) {
        Checks.isTrue(argv != null && !argv.isEmpty(), "启动命令不能为空");
        if (!windows) {
            return "exec " + argv.stream().map(SshCommandBuilder::shellQuote).collect(Collectors.joining(" ")) + "\n";
        }
        String lowerShell = localShell == null ? "" : localShell.toLowerCase(Locale.ROOT);
        if (lowerShell.endsWith("pwsh.exe") || lowerShell.endsWith("powershell.exe")) {
            return "& " + argv.stream().map(SshCommandBuilder::powerShellQuote).collect(Collectors.joining(" "))
                + "\r\n";
        }
        return argv.stream().map(SshCommandBuilder::cmdQuote).collect(Collectors.joining(" ")) + "\r\n";
    }

    /** POSIX 单引号安全转义：彻底隔绝命令替换、变量展开与元字符注入 */
    public static String shellQuote(String value) {
        String text = value == null ? "" : value;
        Checks.isTrue(text.indexOf('\0') < 0, "参数不能包含 NUL 字节");
        return "'" + text.replace("'", "'\"'\"'") + "'";
    }

    /** 构造远程 POSIX 路径表达式：仅对前缀 ~ / ~/ 展开 $HOME，其余部分严格单引号保护 */
    public static String remotePathExpression(String remotePath) {
        String clean = SshHostConfig.validateRemotePath(remotePath, "远程路径");
        if (clean.isEmpty() || "~".equals(clean)) {
            return "\"$HOME\"";
        }
        if (clean.startsWith("~/")) {
            return "\"$HOME\"/" + shellQuote(clean.substring(2));
        }
        return shellQuote(clean);
    }

    /** 结合配置的工作目录与相对路径，安全解析最终远程路径 */
    public static String resolveRemoteDirectory(String configuredWorkspace, String requestedPath) {
        String req = SshHostConfig.validateRemotePath(requestedPath, "远程目录路径");
        String base = SshHostConfig.validateRemotePath(configuredWorkspace, "远程工作目录");
        if (req.isEmpty()) {
            return base.isEmpty() ? "~" : base;
        }
        if (req.startsWith("/") || "~".equals(req) || req.startsWith("~/")) {
            return req;
        }
        if (base.isEmpty()) {
            return "~/" + req;
        }
        return base.endsWith("/") ? base + req : base + "/" + req;
    }

    /** 连接测试和命令执行不能停下来等人输密码，交互式会话则要分配终端。 */
    private List<String> buildBaseArgv(SshHostConfig config, String sshBinary, String userHome, boolean batchMode,
        String remoteCommand) {
        String binary = Checks.isNotBlank(sshBinary, "SSH 可执行路径不能为空");
        List<String> argv = new ArrayList<>();
        argv.add(binary);
        if (batchMode) {
            argv.add("-o");
            argv.add("BatchMode=yes");
        } else {
            argv.add("-tt");
        }
        argv.add("-o");
        argv.add("ConnectTimeout=" + config.connectTimeoutSec());
        argv.add("-o");
        argv.add("ServerAliveInterval=" + SERVER_ALIVE_INTERVAL);
        argv.add("-o");
        argv.add("ServerAliveCountMax=" + SERVER_ALIVE_COUNT_MAX);
        argv.add("-o");
        argv.add("StrictHostKeyChecking=" + config.strictHostKeyChecking());
        argv.add("-p");
        argv.add(Integer.toString(config.port()));

        // 指定私钥时显式开启 IdentitiesOnly，避免代理尝试过多无关密钥导致认证超限
        String identity = config.resolvedIdentityFile(userHome);
        if (!identity.isEmpty()) {
            argv.add("-i");
            argv.add(identity);
            argv.add("-o");
            argv.add("IdentitiesOnly=yes");
        }
        // 到这里本机 SSH 的选项就结束了，后面的目标和命令不能再当选项解析。
        argv.add("--");
        argv.add(config.target());
        if (remoteCommand != null && !remoteCommand.isEmpty()) {
            argv.add(remoteCommand);
        }
        return List.copyOf(argv);
    }

    /** PowerShell 单引号里的字面引号要写两次。 */
    private static String powerShellQuote(String value) {
        String text = value == null ? "" : value;
        return "'" + text.replace("'", "''") + "'";
    }

    /** 空参数也要保留一对引号，否则传给命令时会少一个参数。 */
    private static String cmdQuote(String value) {
        String text = value == null ? "" : value;
        if (text.isEmpty()) {
            return "\"\"";
        }
        String escaped = text.replace("\"", "\\\"");
        return "\"" + escaped + "\"";
    }

    /** 逐个检查 PATH 里的目录，只有确实能执行的文件才能作为启动命令。 */
    private static Path findOnPath(String executable, String pathEnv, String pathSeparator,
        Predicate<Path> executableCheck) {
        if (pathEnv == null || pathEnv.isBlank()) {
            return null;
        }
        for (String segment : pathEnv.split(Pattern.quote(pathSeparator))) {
            if (segment == null || segment.isBlank()) continue;
            Path candidate = Path.of(segment.strip()).resolve(executable);
            if (executableCheck.test(candidate)) return candidate;
        }
        return null;
    }

    /** Windows 没配 PATH 时，按实际系统目录查找随系统安装的 OpenSSH。 */
    private static Optional<String> resolveWindowsFallback(String systemRoot, Predicate<Path> executableCheck) {
        if (systemRoot == null || systemRoot.isBlank()) return Optional.empty();
        String root = systemRoot.strip();
        String joined = root.endsWith("\\") || root.endsWith("/") ? root + WINDOWS_OPENSSH_SUBPATH
            : root + "\\" + WINDOWS_OPENSSH_SUBPATH;
        return executableCheck.test(Path.of(joined)) ? Optional.of(joined) : Optional.empty();
    }

    /** 返回给终端的路径按目标系统的分隔符书写。 */
    private static String formatResolvedPath(Path path, boolean windows) {
        String raw = path.toString();
        return windows ? raw.replace('/', '\\') : raw.replace(File.separatorChar, '/');
    }

    private static boolean isExecutableFile(Path path) {
        try {
            return Files.isRegularFile(path) && Files.isExecutable(path);
        } catch (RuntimeException error) {
            log.debug("检查 SSH 可执行文件失败 {}: {}", path, error.getMessage());
            return false;
        }
    }
}
