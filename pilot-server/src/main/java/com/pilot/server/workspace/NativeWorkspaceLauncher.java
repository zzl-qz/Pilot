package com.pilot.server.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.HostOs;

import lombok.Getter;

/**
 * 跨平台本机外部终端与 IDE 启动协作件（Windows / macOS / Linux），统一失败诊断与替代指引。
 */
final class NativeWorkspaceLauncher {

    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+"); // 压缩错误输出连续空白

    private NativeWorkspaceLauncher() {
    }

    /** 选中的是文件时，从文件所在目录打开终端。 */
    static UniversalFilePreviewService.OpenResult openTerminal(Path target) {
        Path targetDir =
            Files.isDirectory(target) ? target : (target.getParent() == null ? target : target.getParent());
        LaunchPlan plan = terminalLaunchPlan(targetDir, HostOs.name(), System.getenv());
        if (plan == null) {
            return new UniversalFilePreviewService.OpenResult(false, "当前系统未检测到可用的终端程序。",
                "可复制目录路径后手动在终端中打开：" + targetDir.toAbsolutePath().normalize());
        }
        return runLauncher(plan.getCommand(), plan.getWorkdir(), "已在终端中打开 " + displayLabel(targetDir), "打开外部终端失败",
            "请确认本机终端程序可用，或改用工作台内「命令」面板执行命令。");
    }

    /** 把文件和行号交给本机能找到的编辑器，找不到时告诉用户还能怎么打开。 */
    static UniversalFilePreviewService.OpenResult openIde(Path target, Integer line) {
        LaunchPlan plan = ideLaunchPlan(target, line, HostOs.name(), System.getenv());
        if (plan == null) {
            return new UniversalFilePreviewService.OpenResult(false,
                "未检测到 VS Code、Cursor、Windsurf、Zed 或 IntelliJ IDEA 命令行入口。",
                "可在编辑器中执行「Install 'code' command in PATH」，或先使用「在文件夹中显示」。");
        }
        String location = line != null && line > 0 && Files.isRegularFile(target) ? displayLabel(target) + ":" + line
            : displayLabel(target);
        return runLauncher(plan.getCommand(), plan.getWorkdir(), "已在 " + plan.getLabel() + " 中打开 " + location,
            "调用 " + plan.getLabel() + " 失败", "请确认编辑器已安装且命令行入口正常。");
    }

    /** 只等启动命令报出明显错误，不一直等到用户关掉窗口。 */
    static UniversalFilePreviewService.OpenResult runLauncher(List<String> command, Path workdir, String successMessage,
        String failurePrefix, String alternative) {
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.PIPE);
            if (workdir != null && Files.isDirectory(workdir)) {
                builder.directory(workdir.toFile());
            }
            Process process = builder.start();
            // 另开线程读错误信息，避免主线程一直卡在读取上。
            var stderrTask = new FutureTask<>(() -> ProcessSupport.readBoundedBytes(process.getErrorStream(), 2048));
            Thread.startVirtualThread(stderrTask);
            // 有的命令交给现有窗口就退出，有的进程会跟着窗口一直运行。
            if (!process.waitFor(750, TimeUnit.MILLISECONDS) || process.exitValue() == 0) {
                return new UniversalFilePreviewService.OpenResult(true, successMessage, "");
            }
            int code = process.exitValue();
            String detail = readStderrDetail(stderrTask);
            String suffix = detail.isEmpty() ? "" : "：" + detail;
            return new UniversalFilePreviewService.OpenResult(false, failurePrefix + "（退出码 " + code + suffix + "）",
                alternative);
        } catch (IOException e) {
            return new UniversalFilePreviewService.OpenResult(false, failurePrefix + "：" + e.getMessage(), alternative);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new UniversalFilePreviewService.OpenResult(false, "等待外部应用启动时被中断", alternative);
        }
    }

    /** 启动失败时只短暂等一下错误信息，没拿到也要及时返回。 */
    private static String readStderrDetail(FutureTask<byte[]> stderrTask) {
        try {
            String decoded = ProcessSupport.decode(stderrTask.get(250, TimeUnit.MILLISECONDS));
            return WHITESPACE_RUN.matcher(decoded).replaceAll(" ").strip();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            stderrTask.cancel(true);
            return "";
        } catch (ExecutionException | TimeoutException | RuntimeException ignored) {
            // 仅作失败附加诊断，超时或读取异常时取消任务并返回空摘要
            stderrTask.cancel(true);
            return "";
        }
    }

    /** 跨平台终端启动方案：macOS 用 Terminal.app，Windows 优先 Windows Terminal 回退 cmd，Linux 探测常见终端并继承工作目录。 */
    static LaunchPlan terminalLaunchPlan(Path dir, String osName, Map<String, String> environment) {
        Path normalized = dir.toAbsolutePath().normalize();
        if (HostOs.isMac(osName)) {
            return new LaunchPlan("Terminal", List.of("open", "-a", "Terminal", normalized.toString()), normalized);
        }
        if (HostOs.isWindows(osName)) {
            // Windows 优先打开 Windows Terminal，没装时用系统命令提示符。
            Path wt = resolveExecutable("wt", environment, true);
            if (wt != null) {
                return new LaunchPlan("Windows Terminal", List.of(wt.toString(), "-d", normalized.toString()),
                    normalized);
            }
            return new LaunchPlan("命令提示符",
                List.of("cmd.exe", "/c", "start", "Pilot Terminal", "/D", normalized.toString(), "cmd.exe"),
                normalized);
        }
        // Linux 桌面没有统一的终端程序，按顺序找本机有的那个。
        for (String term : List.of("x-terminal-emulator", "gnome-terminal", "konsole", "xfce4-terminal", "kitty",
            "alacritty", "wezterm", "xterm")) {
            Path exe = resolveExecutable(term, environment, false);
            if (exe != null) {
                return new LaunchPlan(term, List.of(exe.toString()), normalized);
            }
        }
        return null;
    }

    /** 跨平台 IDE 启动方案：按常见编辑器顺序探测 CLI（支持 file:line 跳转），macOS 额外兜底标准 /Applications 应用包。 */
    static LaunchPlan ideLaunchPlan(Path target, Integer line, String osName, Map<String, String> environment) {
        Path normalized = target.toAbsolutePath().normalize();
        // 打开目录时不传行号，文件也只有正数行号才需要定位。
        boolean hasLine = Files.isRegularFile(normalized) && line != null && line > 0;
        boolean windows = HostOs.isWindows(osName);
        Path workdir = Files.isDirectory(normalized) ? normalized : normalized.getParent();
        String[][] cliEditors = {{"code", "VS Code", "goto"}, {"cursor", "Cursor", "goto"},
            {"windsurf", "Windsurf", "goto"}, {"code-insiders", "VS Code Insiders", "goto"}, {"zed", "Zed", "colon"},
            {"idea", "IntelliJ IDEA", "idea"}};
        for (String[] editor : cliEditors) {
            Path exe = resolveExecutable(editor[0], environment, windows);
            if (exe != null) {
                return new LaunchPlan(editor[1], ideArgs(exe.toString(), normalized, hasLine ? line : null, editor[2]),
                    workdir);
            }
        }
        // macOS 装了应用不一定把命令加进 PATH，再去应用包里找。
        if (HostOs.isMac(osName)) {
            return macBundleIdePlan(normalized, hasLine ? line : null, workdir, Path.of("/Applications"));
        }
        return null;
    }

    /** macOS 兜底：优先使用编辑器 .app 内自带 CLI（支持精确 file:line 跳转），缺失时回退 open -a。 */
    static LaunchPlan macBundleIdePlan(Path normalized, Integer line, Path workdir, Path applicationsDir) {
        String[][] macApps = {{"Visual Studio Code.app", "VS Code", "Contents/Resources/app/bin/code", "goto"},
            {"Cursor.app", "Cursor", "Contents/Resources/app/bin/cursor", "goto"},
            {"Windsurf.app", "Windsurf", "Contents/Resources/app/bin/windsurf", "goto"},
            {"Zed.app", "Zed", "Contents/MacOS/cli", "colon"},
            {"IntelliJ IDEA.app", "IntelliJ IDEA", "Contents/MacOS/idea", "idea"}};
        for (String[] app : macApps) {
            Path bundle = applicationsDir.resolve(app[0]);
            if (!Files.exists(bundle)) {
                continue;
            }
            // 优先用应用自带的命令定位到行，找不到至少能把文件打开。
            Path bundledCli = bundle.resolve(app[2]);
            if (Files.isRegularFile(bundledCli)) {
                return new LaunchPlan(app[1], ideArgs(bundledCli.toString(), normalized, line, app[3]), workdir);
            }
            return new LaunchPlan(app[1], List.of("open", "-a", bundle.toString(), "--", normalized.toString()),
                workdir);
        }
        return null;
    }

    /** 几个编辑器跳到指定行的参数各不相同，没给行号就直接打开文件。 */
    private static List<String> ideArgs(String exe, Path target, Integer line, String style) {
        String text = target.toString();
        if (line == null || line <= 0) {
            return List.of(exe, text);
        }
        return switch (style) {
            case "goto" -> List.of(exe, "--goto", text + ":" + line);
            case "colon" -> List.of(exe, text + ":" + line);
            case "idea" -> List.of(exe, "--line", String.valueOf(line), text);
            default -> List.of(exe, text);
        };
    }

    private static Path resolveExecutable(String name, Map<String, String> environment, boolean windows) {
        var directories = ExecutablePath.directories(ExecutablePath.inherited(environment), String::trim);
        return ExecutablePath.executableCandidates(directories, name, windows).filter(Files::isRegularFile).findFirst()
            .orElse(null);
    }

    static String displayLabel(Path path) {
        return path.getFileName() == null ? path.toString() : path.getFileName().toString();
    }

    @Getter
    static class LaunchPlan {
        private final String label; // 目标终端或编辑器展示名称
        private final List<String> command; // 完整启动命令参数
        private final Path workdir; // 启动工作目录

        LaunchPlan(String label, List<String> command, Path workdir) {
            this.label = label;
            this.command = command;
            this.workdir = workdir;
        }
    }
}
