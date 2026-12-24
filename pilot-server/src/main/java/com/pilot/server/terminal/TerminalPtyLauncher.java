package com.pilot.server.terminal;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.NativeShellResolver;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.nativebridge.FramedPtyProcess;
import com.pilot.core.nativebridge.PilotExecClient;
import com.pilot.core.util.HostOs;
import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import com.pty4j.WinSize;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台交互式终端启动器：按 Rust 原生 pilot-exec PTY -> JetBrains pty4j -> POSIX Python 3 PTY -> 管道模式的顺序
 * 在 Windows（ConPTY/PowerShell/cmd）、macOS 与 Linux 上启动并调整终端尺寸。
 */
@Slf4j
public class TerminalPtyLauncher {

    public static final String MODE_PTY = "pty"; // 原生或桥接伪终端模式
    public static final String MODE_PIPE = "pipe"; // POSIX 标准管道降级模式
    public static final String MODE_WINDOWS_PIPE = "windows-pipe"; // Windows 管道降级模式

    private static final Duration PYTHON_PROBE_TIMEOUT = Duration.ofSeconds(3); // 探测 python3 PTY 模块超时
    private static final String PWSH_UTF8_INIT = "[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false); "
        + "[Console]::InputEncoding = [Text.UTF8Encoding]::new($false)\r\n"; // Windows PowerShell 管道模式 UTF-8 初始化语句
    private static final EnvironmentSanitizer SANITIZER = new EnvironmentSanitizer(
        Set.of("COLORTERM", "TERM_PROGRAM", "CLICOLOR", "COLUMNS", "LINES", "LC_CTYPE", "LC_MESSAGES", "ZDOTDIR")); // 子进程环境变量净化器

    private static final String PYTHON_PTY_BRIDGE =
        """
            import errno, fcntl, os, pty, select, signal, struct, sys, termios, time
            def safe(fn):
                try: return fn()
                except OSError: return None
            def winsz(fd, r, c): safe(lambda: fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", r, c, 0, 0)))
            def w_all(fd, b):
                mv = memoryview(b)
                while mv: mv = mv[os.write(fd, mv):]
            def code(st):
                return os.WEXITSTATUS(st) if os.WIFEXITED(st) else (128 + os.WTERMSIG(st) if os.WIFSIGNALED(st) else 0)
            def main():
                sh, cols, rows, rf = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4]
                mfd, sfd = pty.openpty(); winsz(mfd, rows, cols); winsz(sfd, rows, cols)
                pid = os.fork()
                if pid == 0:
                    os.close(mfd); os.setsid(); safe(lambda: fcntl.ioctl(sfd, termios.TIOCSCTTY, 0))
                    for fd in (0, 1, 2): os.dup2(sfd, fd)
                    if sfd > 2: os.close(sfd)
                    os.execvpe(sh, [sh, "-i"], os.environ); os._exit(127)
                os.close(sfd); in_fd, out_fd = sys.stdin.fileno(), sys.stdout.fileno()
                last_raw, last_t, in_open = "", 0.0, True
                for s in (signal.SIGTERM, signal.SIGHUP): signal.signal(s, lambda _a, _b: safe(lambda: os.killpg(pid, signal.SIGTERM)))
                try:
                    while True:
                        if time.monotonic() - last_t >= 0.08:
                            last_t = time.monotonic()
                            try:
                                with open(rf, "r", encoding="utf-8") as f: raw = f.read().strip()
                                if raw and raw != last_raw:
                                    last_raw = raw; p = raw.split()
                                    if len(p) >= 2:
                                        winsz(mfd, max(5, min(120, int(p[1]))), max(20, min(300, int(p[0]))))
                                        safe(lambda: os.killpg(pid, signal.SIGWINCH))
                            except (OSError, ValueError): pass
                        try: rdy, _, _ = select.select([mfd, in_fd] if in_open else [mfd], [], [], 0.1)
                        except InterruptedError: continue
                        if mfd in rdy:
                            try: c = os.read(mfd, 4096)
                            except OSError as e:
                                if e.errno == errno.EIO: break
                                raise
                            if not c or safe(lambda: (w_all(out_fd, c), True)[1]) is None: break
                        if in_open and in_fd in rdy:
                            d = safe(lambda: os.read(in_fd, 4096)) or b""
                            if not d: in_open = False; safe(lambda: os.killpg(pid, signal.SIGHUP))
                            elif safe(lambda: (w_all(mfd, d), True)[1]) is None: break
                        wpid, st = os.waitpid(pid, os.WNOHANG)
                        if wpid == pid:
                            while select.select([mfd], [], [], 0.05)[0]:
                                t = safe(lambda: os.read(mfd, 4096))
                                if not t or safe(lambda: (w_all(out_fd, t), True)[1]) is None: break
                            sys.exit(code(st))
                    try: _, st = os.waitpid(pid, 0); sys.exit(code(st))
                    except ChildProcessError: sys.exit(0)
                finally: safe(lambda: os.close(mfd)); safe(lambda: os.killpg(pid, signal.SIGTERM))
            main()
            """; // POSIX 无原生 PTY 时的 Python 3 伪终端桥接脚本

    private final AtomicReference<String> cachedPython3 = new AtomicReference<>(); // 探测缓存的可用 python3 路径
    private final AtomicLong resizeSeq = new AtomicLong(1L); // 控制文件递增版本号

    /** 启动结果：包含子进程、解析后的 shell、PTY 模式、可选 resize 控制文件与启动初始化指令 */
    public record LaunchResult(Process process, String shell, String ptyMode, Path resizeFile, String initInput) {
    }

    /** 降级模式启动命令规约 */
    @Getter
    static class CommandSpec {

        private final List<String> command; // 完整启动命令行
        private final String shell; // 目标 shell 路径
        private final String ptyMode; // 终端运行模式
        private final String initInput; // 启动后首条初始化输入

        CommandSpec(List<String> command, String shell, String ptyMode, String initInput) {
            this.command = command;
            this.shell = shell;
            this.ptyMode = ptyMode;
            this.initInput = initInput;
        }
    }

    /** 在指定工作区启动交互式终端进程，优先使用三端原生 PTY，失败时安全降级并净化环境变量 */
    public LaunchResult launch(Path workspace, int cols, int rows) throws IOException {
        Path workdir = (workspace != null && Files.isDirectory(workspace) ? workspace
            : Path.of(System.getProperty("user.dir", "."))).toAbsolutePath().normalize();
        boolean windows = HostOs.isWindows();
        String shell = windows ? resolveWindowsShell(System.getenv("PATH")) : resolvePosixShell(System.getenv("SHELL"));
        Map<String, String> cleanEnv = sanitizeEnvironment(System.getenv(), cols, rows);

        // 依次尝试 Rust 原生 pilot-exec PTY 与 JetBrains pty4j
        LaunchResult rustPty = tryLaunchPilotExecPty(workdir, windows, shell, cleanEnv, cols, rows);
        if (rustPty != null) {
            return rustPty;
        }
        LaunchResult nativePty = tryLaunchNativePty(workdir, windows, shell, cleanEnv, cols, rows);
        if (nativePty != null) {
            return nativePty;
        }

        // 原生 PTY 不可用时降级为 POSIX Python 3 桥接或标准管道模式
        String python3 = windows ? "" : resolvePython3();
        Path resizeFile = null;
        if (!windows && !python3.isEmpty()) {
            resizeFile = Files.createTempFile("pilot-pty-resize-", ".txt");
            resize(resizeFile, cols, rows);
        }
        CommandSpec spec = resolveCommandSpec(windows, shell, python3, cols, rows, resizeFile);
        try {
            ProcessBuilder builder =
                new ProcessBuilder(spec.getCommand()).directory(workdir.toFile()).redirectErrorStream(true);
            Map<String, String> env = builder.environment();
            env.clear();
            env.putAll(cleanEnv);
            return new LaunchResult(builder.start(), spec.getShell(), spec.getPtyMode(), resizeFile,
                spec.getInitInput());
        } catch (IOException | RuntimeException e) {
            cleanup(resizeFile);
            throw e;
        }
    }

    /** 用户拖动窗口后，按终端启动时选用的方式通知进程。 */
    public void resize(LaunchResult launched, int cols, int rows) {
        if (launched == null) {
            return;
        }
        if (launched.process() instanceof FramedPtyProcess framed) {
            try {
                framed.resize(cols, rows);
            } catch (IOException | RuntimeException error) {
                log.debug("更新原生 pilot-exec PTY 窗口尺寸失败：{}", error.getMessage());
            }
            return;
        }
        if (launched.process() instanceof PtyProcess pty) {
            try {
                pty.setWinSize(new WinSize(cols, rows));
            } catch (RuntimeException error) {
                log.debug("更新原生 pty4j 窗口尺寸失败：{}", error.getMessage());
            }
            return;
        }
        // 只有 Python 方式才有记录尺寸的文件。普通管道没有窗口可调。
        resize(launched.resizeFile(), cols, rows);
    }

    /** 将新的终端尺寸写入临时控制文件，由 POSIX Python PTY 桥接进程异步同步并发送 SIGWINCH */
    public void resize(Path resizeFile, int cols, int rows) {
        if (resizeFile == null) {
            return;
        }
        try {
            Files.writeString(resizeFile, cols + " " + rows + " " + resizeSeq.getAndIncrement() + "\n",
                StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("写入终端尺寸控制文件失败 {}: {}", resizeFile, e.getMessage());
        }
    }

    /** 删除临时 resize 控制文件，忽略文件已被清理的情况 */
    public void cleanup(Path resizeFile) {
        if (resizeFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(resizeFile);
        } catch (IOException e) {
            log.debug("清理终端尺寸控制文件失败 {}: {}", resizeFile, e.getMessage());
        }
    }

    /** 在 macOS 和 Linux 上显式传 -i，让 shell 按交互方式启动。 */
    static String[] nativePtyCommand(boolean windows, String shell) {
        if (windows) {
            String lower = shell.toLowerCase(Locale.ROOT);
            if (lower.endsWith("pwsh.exe") || lower.endsWith("powershell.exe")) {
                return new String[] {shell, "-NoLogo"};
            }
            return new String[] {shell};
        }
        return new String[] {shell, "-i"};
    }

    /** 原生终端起不来时，按系统选一条还能输入命令的启动方式。 */
    CommandSpec resolveCommandSpec(boolean windows, String shell, String python3, int cols, int rows, Path resizeFile) {
        if (windows) {
            // Windows 下用管道收发 UTF-8，PowerShell 启动后再设编码，cmd 启动时就设好。
            String lower = shell.toLowerCase(Locale.ROOT);
            if (lower.endsWith("pwsh.exe") || lower.endsWith("powershell.exe")) {
                return new CommandSpec(List.of(shell, "-NoLogo", "-Command", "-"), shell, MODE_WINDOWS_PIPE,
                    PWSH_UTF8_INIT);
            }
            return new CommandSpec(List.of(shell, "/K", "chcp 65001>nul"), shell, MODE_WINDOWS_PIPE, null);
        }
        // Python 还得靠临时文件接收窗口大小，缺了它就只能走普通管道。
        if (python3 != null && !python3.isEmpty() && resizeFile != null) {
            List<String> cmd = List.of(python3, "-u", "-c", PYTHON_PTY_BRIDGE, shell, Integer.toString(cols),
                Integer.toString(rows), resizeFile.toAbsolutePath().toString());
            return new CommandSpec(cmd, shell, MODE_PTY, null);
        }
        return new CommandSpec(List.of(shell, "-i"), shell, MODE_PIPE, null);
    }

    /** 告诉命令行程序窗口有多大、能显示哪些颜色。主机已选好的语言环境照旧保留。 */
    Map<String, String> sanitizeEnvironment(Map<String, String> hostEnv, int cols, int rows) {
        Map<String, String> extra = Map.of("TERM", "xterm-256color", "COLORTERM", "truecolor", "CLICOLOR", "1",
            "COLUMNS", Integer.toString(cols), "LINES", Integer.toString(rows), "PYTHONIOENCODING", "utf-8");
        Map<String, String> merged = SANITIZER.merge(hostEnv, extra);
        if (!merged.containsKey("LANG") && !merged.containsKey("LC_ALL")) {
            merged.put("LANG", "en_US.UTF-8");
        }
        return merged;
    }

    /** 优先用用户自己的 shell，路径已经失效时再找系统里可用的。 */
    String resolvePosixShell(String envShell) {
        if (envShell != null && !envShell.isBlank() && isExecutableFile(Path.of(envShell.strip()))) {
            return envShell.strip();
        }
        return NativeShellResolver.posixInteractiveCandidates().stream().filter(s -> isExecutableFile(Path.of(s)))
            .findFirst().orElse("/bin/sh");
    }

    String resolveWindowsShell(String pathEnv) {
        return NativeShellResolver.resolveWindowsPowerShell(pathEnv, System.getenv()).map(Path::toString)
            .orElseGet(() -> NativeShellResolver.resolveWindowsCmd(pathEnv, System.getenv()));
    }

    private LaunchResult tryLaunchPilotExecPty(Path workdir, boolean windows, String shell, Map<String, String> env,
        int cols, int rows) {
        try {
            List<String> cmd = List.of(nativePtyCommand(windows, shell));
            var launched = PilotExecClient.launchFramedPty(cmd, workdir, env, cols, rows);
            if (launched.isPresent()) {
                return new LaunchResult(launched.get(), shell, MODE_PTY, null, null);
            }
        } catch (IOException | RuntimeException error) {
            log.debug("原生 pilot-exec PTY 启动不可用，回退 pty4j/兼容实现（shell={}）：{}", shell, error.getMessage());
        }
        return null;
    }

    /** 本机缺少 pty4j 依赖的动态库也能继续启动，交给上层换一种方式。 */
    private LaunchResult tryLaunchNativePty(Path workdir, boolean windows, String shell, Map<String, String> env,
        int cols, int rows) {
        try {
            String[] cmd = nativePtyCommand(windows, shell);
            PtyProcess process =
                new PtyProcessBuilder(cmd).setDirectory(workdir.toString()).setEnvironment(env).setInitialColumns(cols)
                    .setInitialRows(rows).setRedirectErrorStream(true).setUseWinConPty(true).start();
            return new LaunchResult(process, shell, MODE_PTY, null, null);
        } catch (IOException | LinkageError | RuntimeException error) {
            log.debug("原生 pty4j 启动不可用，回退兼容 PTY/管道实现（shell={}）：{}", shell, error.getMessage());
            return null;
        }
    }

    /** 空串表示已检查过但不能用，只有 null 才需要重新查找。 */
    private String resolvePython3() {
        String cached = cachedPython3.get();
        if (cached != null) return cached;
        Path found = findOnPath("python3", System.getenv("PATH"));
        String detected = probePython3Pty(found);
        cachedPython3.compareAndSet(null, detected);
        return cachedPython3.get();
    }

    /** 判断这台机器能不能用 Python 启动交互式终端。 */
    private static String probePython3Pty(Path found) {
        if (found == null) return "";
        try {
            // 有些 Python 安装缺少终端模块，试着导入一次比只检查路径更稳妥。
            int exit = ProcessSupport.runDiscarded(
                new ProcessBuilder(found.toString(), "-c", "import pty,fcntl,termios,select,struct"),
                PYTHON_PROBE_TIMEOUT);
            return exit == 0 ? found.toString() : "";
        } catch (IOException | TimeoutException e) {
            log.debug("探测 python3 PTY 支持失败 {}: {}", found, e.getMessage());
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    private static Path findOnPath(String executable, String pathEnv) {
        if (pathEnv == null || pathEnv.isBlank()) return null;
        for (String segment : pathEnv.split(Pattern.quote(File.pathSeparator))) {
            if (segment == null || segment.isBlank()) continue;
            Path candidate = Path.of(segment.strip()).resolve(executable);
            if (isExecutableFile(candidate)) return candidate;
        }
        return null;
    }

    private static boolean isExecutableFile(Path path) {
        try {
            return Files.isRegularFile(path) && Files.isExecutable(path);
        } catch (RuntimeException e) {
            log.debug("检查可执行文件失败 {}: {}", path, e.getMessage());
            return false;
        }
    }
}
