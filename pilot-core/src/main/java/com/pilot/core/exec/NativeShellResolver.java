package com.pilot.core.exec;

import com.pilot.core.util.HostOs;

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

/**
 * 跨平台原生 Shell 解析器：
 * macOS / Linux 优先原生 bash（缺失时回退 /bin/sh）；
 * Windows 优先 pwsh.exe 7+ 再回退 powershell.exe 5.1 与标准系统目录，同时自动排除 System32 下的 WSL 占位 bash.exe。
 */
public final class NativeShellResolver {

    /**
     * Windows PowerShell 统一强制 UTF-8（无 BOM），防止中文 Windows（CP936/GBK）输出乱码
     */
    public static final String PWSH_UTF8_PREAMBLE =
            "[Console]::InputEncoding = [Console]::OutputEncoding = $OutputEncoding = [System.Text.UTF8Encoding]::new($false); ";

    private static final List<String> POSIX_BASH_CANDIDATES = List.of("/bin/bash", "/usr/bin/bash",
            "/opt/homebrew/bin/bash", "/usr/local/bin/bash"); // macOS/Linux 上优先尝试的固定 bash 路径
    private static final List<String> POSIX_INTERACTIVE_SHELLS = List.of("/bin/zsh", "/usr/bin/zsh",
            "/opt/homebrew/bin/zsh", "/usr/local/bin/zsh", "/bin/bash", "/usr/bin/bash", "/opt/homebrew/bin/bash",
            "/usr/local/bin/bash", "/bin/sh"); // 交互式终端按优先级排列的 POSIX 登录壳候选

    private NativeShellResolver() {
    }

    /**
     * 解析 macOS / Linux 下用于命令链执行的原生 bash，缺失时回退 /bin/sh
     */
    public static String resolvePosixBash() {
        return resolvePosixBash(System.getenv("PATH"), POSIX_BASH_CANDIDATES);
    }

    /** 先查固定系统路径，再扫 PATH 里的 bash，最后兜底 /bin/sh */
    static String resolvePosixBash(String pathEnv, List<String> fixedCandidates) {
        String fixed = firstExecutable(fixedCandidates);
        if (fixed != null) return fixed;
        Path onPath = findOnPath("bash", pathEnv, false);
        return onPath != null ? onPath.toString() : "/bin/sh";
    }

    /** 按顺序返回候选列表里第一个真实存在且可执行的文件路径 */
    private static String firstExecutable(List<String> candidates) {
        if (candidates == null) return null;
        for (String candidate : candidates) {
            Path p = safePath(candidate);
            if (isExecutable(p, false)) return p.toString();
        }
        return null;
    }

    /**
     * 返回交互式终端按优先级排列的 POSIX 登录壳候选列表
     */
    public static List<String> posixInteractiveCandidates() {
        return POSIX_INTERACTIVE_SHELLS;
    }

    /**
     * 解析 Windows PowerShell（优先 pwsh.exe 7+，再 powershell.exe 5.1，含标准安装目录兜底）
     */
    public static Optional<Path> resolveWindowsPowerShell() {
        return resolveWindowsPowerShell(System.getenv("PATH"), System.getenv());
    }

    /** 按 PATH 中的 pwsh > 固定目录 pwsh 7 > PATH 中的 powershell 5.1 > 系统目录 powershell 顺序查找 */
    public static Optional<Path> resolveWindowsPowerShell(String pathEnv, Map<String, String> env) {
        // 1. 优先用现代跨平台版 PowerShell 7（pwsh.exe）
        Path pwsh = findOnPath("pwsh.exe", pathEnv, true);
        if (pwsh != null) {
            return Optional.of(pwsh);
        }
        for (Path fixed : windowsPwshFixedCandidates(env)) {
            if (isExecutable(fixed, true)) {
                return Optional.of(fixed.toAbsolutePath().normalize());
            }
        }

        // 2. 找不到 pwsh 时回退到系统内置的 Windows PowerShell 5.1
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

    /**
     * 解析 Windows 下的真实 Git Bash，自动排除 System32/SysWOW64 下的 WSL 占位 bash.exe
     */
    public static Optional<Path> resolveWindowsGitBash() {
        return resolveWindowsGitBash(System.getenv("PATH"), System.getenv());
    }

    /** 先查常见 Git 安装目录再扫 PATH，全程过滤 System32/SysWOW64 下的 WSL 占位 bash.exe */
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

    /**
     * 解析 Windows cmd.exe（PATH 优先，回退 %SystemRoot%\System32\cmd.exe）
     */
    public static String resolveWindowsCmd(String pathEnv, Map<String, String> env) {
        Path onPath = findOnPath("cmd.exe", pathEnv, true);
        if (onPath != null) return onPath.toString();
        Path fixed = safePath(envIgnoreCase(env, "SystemRoot"));
        if (fixed == null) return "cmd.exe";
        Path cmd = fixed.resolve("System32").resolve("cmd.exe");
        return isExecutable(cmd, true) ? cmd.toAbsolutePath().normalize().toString() : "cmd.exe";
    }

    /** 枚举 Windows 上 PowerShell 7 的标准安装路径（ProgramFiles 与 Microsoft Store 别名目录） */
    private static List<Path> windowsPwshFixedCandidates(Map<String, String> env) {
        List<Path> out = new ArrayList<>();
        Path pf = safePath(envIgnoreCase(env, "ProgramFiles"));
        if (pf != null) {
            out.add(pf.resolve("PowerShell").resolve("7").resolve("pwsh.exe"));
            out.add(pf.resolve("PowerShell").resolve("7-preview").resolve("pwsh.exe"));
        }
        Path local = safePath(envIgnoreCase(env, "LOCALAPPDATA"));
        if (local == null) return out;
        out.add(local.resolve("Microsoft").resolve("WindowsApps").resolve("pwsh.exe"));
        return out;
    }

    /** 定位 %SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe 兜底路径 */
    private static Path windowsSystemPowerShell(Map<String, String> env) {
        String root = envIgnoreCase(env, "SystemRoot");
        if (root.isBlank()) {
            root = envIgnoreCase(env, "WINDIR");
        }
        if (root.isBlank()) {
            return null;
        }
        Path base = safePath(root);
        return base == null
                ? null
                : base.resolve("System32").resolve("WindowsPowerShell").resolve("v1.0").resolve("powershell.exe");
    }

    /** 枚举 Git for Windows 在 64 位、32 位及当前用户安装目录下的 bash.exe 候选路径 */
    private static List<Path> windowsGitBashCandidates(Map<String, String> env) {
        List<Path> out = new ArrayList<>();
        for (String key : List.of("ProgramFiles", "ProgramFiles(x86)")) {
            Path pf = safePath(envIgnoreCase(env, key));
            if (pf == null) continue;
            out.add(pf.resolve("Git").resolve("bin").resolve("bash.exe"));
            out.add(pf.resolve("Git").resolve("usr").resolve("bin").resolve("bash.exe"));
        }
        Path local = safePath(envIgnoreCase(env, "LOCALAPPDATA"));
        if (local == null) return out;
        out.add(local.resolve("Programs").resolve("Git").resolve("bin").resolve("bash.exe"));
        return out;
    }

    /** 识别 Windows System32/SysWOW64 下的 WSL 占位 bash.exe，避免误调用跑进 WSL */
    private static boolean isWindowsSystem32Bash(Path path) {
        String norm = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return norm.endsWith("/system32/bash.exe") || norm.endsWith("/syswow64/bash.exe");
    }

    /** 沿 PATH 逐目录查找可执行文件，兼容 Windows PATH 里可能带双引号的目录段 */
    private static Path findOnPath(String executable, String pathEnv, boolean windows) {
        if (pathEnv == null || pathEnv.isBlank()) {
            return null;
        }
        // 在非 Windows 主机跑单测时允许按分号切分模拟的 Windows PATH
        String sep = windows && !HostOs.isWindows() && pathEnv.contains(";") ? ";" : File.pathSeparator;
        for (String entry : pathEnv.split(Pattern.quote(sep))) {
            String trimmed = entry.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            // 剥掉 Windows PATH 中常见的首尾双引号再拼路径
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

    /** 判断文件是否存在且可执行（Windows 上不依赖 POSIX x 权限位，是普通文件即可） */
    private static boolean isExecutable(Path path, boolean windows) {
        if (path == null || !Files.isRegularFile(path)) {
            return false;
        }
        return windows || Files.isExecutable(path);
    }

    /** 容错解析原始路径字符串，遇到非法字符返回 null 而不中断探测 */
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

    /** 忽略大小写读取环境变量，兼容 Windows 下 Path/PATH、SystemRoot/SYSTEMROOT 混用 */
    private static String envIgnoreCase(Map<String, String> env, String target) {
        if (env == null || env.isEmpty()) {
            return "";
        }
        // 先走一次 O(1) 精确命中，未命中再做忽略大小写遍历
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
