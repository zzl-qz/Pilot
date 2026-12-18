package com.pilot.core.exec;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import com.pilot.core.util.HostOs;

/**
 * 跨平台原生 Shell 解析器（对齐 Codex CLI 与 Claude Code 生产实践）：
 * <ul>
 *   <li>macOS / Linux：优先真实原生 {@code bash}（避免 Ubuntu/Debian 下 {@code /bin/sh} 指向 {@code dash}
 *       导致 {@code pipefail} / {@code [[ ... ]]} 等语法报错），极简容器无 bash 时安全回退 {@code /bin/sh}；</li>
 *   <li>Windows：优先 {@code pwsh.exe}（PowerShell 7+）→ {@code powershell.exe}（5.1），即使宿主机
 *       {@code PATH} 被精简也能回退标准安装目录，并附带 UTF-8 控制台编码初始化避免中文乱码；</li>
 *   <li>Windows Git Bash：自动识别真实 Git Bash（排除 {@code System32\bash.exe} 的 WSL 占位壳）。</li>
 * </ul>
 */
public final class NativeShellResolver {
    /** Windows PowerShell 统一强制 UTF-8（无 BOM），防止中文 Windows（CP936/GBK）输出乱码。 */
    public static final String PWSH_UTF8_PREAMBLE =
        "[Console]::InputEncoding = [Console]::OutputEncoding = $OutputEncoding = [System.Text.UTF8Encoding]::new($false); ";

    private static final List<String> POSIX_BASH_CANDIDATES =
        List.of("/bin/bash", "/usr/bin/bash", "/opt/homebrew/bin/bash", "/usr/local/bin/bash");
    private static final List<String> POSIX_INTERACTIVE_SHELLS =
        List.of("/bin/zsh", "/usr/bin/zsh", "/opt/homebrew/bin/zsh", "/usr/local/bin/zsh", "/bin/bash", "/usr/bin/bash",
            "/opt/homebrew/bin/bash", "/usr/local/bin/bash", "/bin/sh");

    private NativeShellResolver() {
    }

    /** 解析 macOS / Linux 下用于命令链执行的原生 bash，缺失时回退 {@code /bin/sh}。 */
    public static String resolvePosixBash() {
        return resolvePosixBash(System.getenv("PATH"), POSIX_BASH_CANDIDATES);
    }

    static String resolvePosixBash(String pathEnv, List<String> fixedCandidates) {
        if (fixedCandidates != null) {
            for (String candidate : fixedCandidates) {
                Path p = safePath(candidate);
                if (isExecutable(p, false)) {
                    return p.toString();
                }
            }
        }
        Path onPath = findOnPath("bash", pathEnv, false);
        if (onPath != null) {
            return onPath.toString();
        }
        return "/bin/sh";
    }

    /** 供交互式终端按优先级解析 POSIX 登录壳列表。 */
    public static List<String> posixInteractiveCandidates() {
        return POSIX_INTERACTIVE_SHELLS;
    }

    /** 解析 Windows PowerShell（优先 pwsh.exe 7+，再 powershell.exe 5.1，含标准系统目录兜底）。 */
    public static Optional<Path> resolveWindowsPowerShell() {
        return resolveWindowsPowerShell(System.getenv("PATH"), System.getenv());
    }

    public static Optional<Path> resolveWindowsPowerShell(String pathEnv, Map<String, String> env) {
        Path pwsh = findOnPath("pwsh.exe", pathEnv, true);
        if (pwsh != null) {
            return Optional.of(pwsh);
        }
        for (Path fixed : windowsPwshFixedCandidates(env)) {
            if (isExecutable(fixed, true)) {
                return Optional.of(fixed.toAbsolutePath().normalize());
            }
        }
        Path ps = findOnPath("powershell.exe", pathEnv, true);
        if (ps != null) {
            return Optional.of(ps);
        }
        Path systemPs = windowsSystemPowerShell(env);
        if (isExecutable(systemPs, true)) {
            return Optional.of(systemPs.toAbsolutePath().normalize());
        }
        return Optional.empty();
    }

    /** 解析 Windows 下的真实 Git Bash，自动排除 System32 下的 WSL 占位 {@code bash.exe}。 */
    public static Optional<Path> resolveWindowsGitBash() {
        return resolveWindowsGitBash(System.getenv("PATH"), System.getenv());
    }

    public static Optional<Path> resolveWindowsGitBash(String pathEnv, Map<String, String> env) {
        for (Path fixed : windowsGitBashCandidates(env)) {
            if (isExecutable(fixed, true) && !isWindowsSystem32Bash(fixed)) {
                return Optional.of(fixed.toAbsolutePath().normalize());
            }
        }
        Path onPath = findOnPath("bash.exe", pathEnv, true);
        if (onPath != null && !isWindowsSystem32Bash(onPath)) {
            return Optional.of(onPath);
        }
        return Optional.empty();
    }

    /** 解析 Windows cmd.exe（PATH 优先，回退 %SystemRoot%\System32\cmd.exe）。 */
    public static String resolveWindowsCmd(String pathEnv, Map<String, String> env) {
        Path onPath = findOnPath("cmd.exe", pathEnv, true);
        if (onPath != null) {
            return onPath.toString();
        }
        String root = envIgnoreCase(env, "SystemRoot");
        if (!root.isBlank()) {
            Path fixed = safePath(root);
            if (fixed != null) {
                Path cmd = fixed.resolve("System32").resolve("cmd.exe");
                if (isExecutable(cmd, true)) {
                    return cmd.toAbsolutePath().normalize().toString();
                }
            }
        }
        return "cmd.exe";
    }

    private static List<Path> windowsPwshFixedCandidates(Map<String, String> env) {
        List<Path> out = new ArrayList<>();
        String programFiles = envIgnoreCase(env, "ProgramFiles");
        if (!programFiles.isBlank()) {
            Path pf = safePath(programFiles);
            if (pf != null) {
                out.add(pf.resolve("PowerShell").resolve("7").resolve("pwsh.exe"));
                out.add(pf.resolve("PowerShell").resolve("7-preview").resolve("pwsh.exe"));
            }
        }
        String localApp = envIgnoreCase(env, "LOCALAPPDATA");
        if (!localApp.isBlank()) {
            Path local = safePath(localApp);
            if (local != null) {
                out.add(local.resolve("Microsoft").resolve("WindowsApps").resolve("pwsh.exe"));
            }
        }
        return out;
    }

    private static Path windowsSystemPowerShell(Map<String, String> env) {
        String root = envIgnoreCase(env, "SystemRoot");
        if (root.isBlank()) {
            root = envIgnoreCase(env, "WINDIR");
        }
        if (root.isBlank()) {
            return null;
        }
        Path base = safePath(root);
        return base == null ? null
            : base.resolve("System32").resolve("WindowsPowerShell").resolve("v1.0").resolve("powershell.exe");
    }

    private static List<Path> windowsGitBashCandidates(Map<String, String> env) {
        List<Path> out = new ArrayList<>();
        for (String key : List.of("ProgramFiles", "ProgramFiles(x86)")) {
            String dir = envIgnoreCase(env, key);
            if (!dir.isBlank()) {
                Path pf = safePath(dir);
                if (pf != null) {
                    out.add(pf.resolve("Git").resolve("bin").resolve("bash.exe"));
                    out.add(pf.resolve("Git").resolve("usr").resolve("bin").resolve("bash.exe"));
                }
            }
        }
        String localApp = envIgnoreCase(env, "LOCALAPPDATA");
        if (!localApp.isBlank()) {
            Path local = safePath(localApp);
            if (local != null) {
                out.add(local.resolve("Programs").resolve("Git").resolve("bin").resolve("bash.exe"));
            }
        }
        return out;
    }

    private static boolean isWindowsSystem32Bash(Path path) {
        String norm = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return norm.endsWith("/system32/bash.exe") || norm.endsWith("/syswow64/bash.exe");
    }

    private static Path findOnPath(String executable, String pathEnv, boolean windows) {
        if (pathEnv == null || pathEnv.isBlank()) {
            return null;
        }
        String sep = windows && !HostOs.isWindows() && pathEnv.contains(";") ? ";" : File.pathSeparator;
        for (String entry : pathEnv.split(Pattern.quote(sep))) {
            String trimmed = entry.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                trimmed = trimmed.substring(1, trimmed.length() - 1).strip();
            }
            Path dir = safePath(trimmed);
            if (dir == null) {
                continue;
            }
            Path candidate = dir.resolve(executable);
            if (isExecutable(candidate, windows)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private static boolean isExecutable(Path path, boolean windows) {
        if (path == null || !Files.isRegularFile(path)) {
            return false;
        }
        return windows || Files.isExecutable(path);
    }

    private static Path safePath(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Path.of(raw);
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    private static String envIgnoreCase(Map<String, String> env, String target) {
        if (env == null || env.isEmpty()) {
            return "";
        }
        String direct = env.get(target);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(target) && entry.getValue() != null) {
                return entry.getValue();
            }
        }
        return "";
    }
}
