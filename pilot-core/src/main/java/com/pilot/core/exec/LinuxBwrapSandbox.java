package com.pilot.core.exec;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Linux bubblewrap（bwrap）沙箱包装器：以只读根文件系统启动并按策略放行可写目录、
 * 遮蔽敏感凭据路径、锁定 .git/.pilot/.mcp.json 以及直通标准与 PTY 设备。
 */
final class LinuxBwrapSandbox {

    private static final List<String> ALLOWED_DEVICES = List.of("/dev/null", "/dev/zero", "/dev/urandom",
            "/dev/random", "/dev/tty", "/dev/pts", "/dev/ptmx"); // 允许直通进沙箱的标准设备与伪终端设备节点

    private LinuxBwrapSandbox() {
    }

    /** 检查宿主机 PATH 中是否安装有可用的 bwrap */
    static boolean isAvailable() {
        return findBwrap(null) != null;
    }

    /** 返回面向状态面板的一句话可用性摘要 */
    static String summary() {
        return isAvailable() ? "Linux bubblewrap 就绪" : "Linux 未检测到 bubblewrap (bwrap)";
    }

    /** 把原始命令包进 bwrap 启动参数；找不到 bwrap 时严格模式直接拒跑，否则明示裸跑 */
    static OsSandbox.Launch wrap(List<String> command, Path workspace, List<Path> writable, List<Path> locked,
            List<Path> sensitiveReads, boolean network, boolean readOnly, boolean strictMode) {
        Path bwrap = findBwrap(workspace);
        if (bwrap != null) {
            return new OsSandbox.Launch(bwrapCommand(bwrap, writable, locked, sensitiveReads, network, command),
                    OsSandbox.label("Linux bubblewrap", network, readOnly), true);
        }
        if (strictMode) return OsSandbox.refused("隔离：命令未启动（严格沙箱模式下找不到 bwrap，请先安装 bubblewrap）");
        return new OsSandbox.Launch(List.copyOf(command),
                "隔离：未启用（找不到 bwrap，命令在本机执行。安装 bubblewrap 后才会限制文件系统）", false);
    }

    /**
     * 组装 bwrap 命令行参数：先只读挂载根路径，再叠加可写目录、敏感遮蔽、受保护只读回挂、网络与设备直通
     */
    static List<String> bwrapCommand(Path bwrap, List<Path> writable, List<Path> locked, List<Path> sensitiveReads,
            boolean network, List<String> command) {
        List<String> argv = new ArrayList<>();
        argv.add(bwrap.toString());
        argv.add("--die-with-parent");
        // 隔离终端控制会话，防范 TIOCSTI 终端按键注入
        argv.add("--new-session");
        argv.add("--ro-bind");
        argv.add("/");
        argv.add("/");

        appendWritableBinds(argv, writable);
        appendSensitiveMasks(argv, sensitiveReads);
        appendLockedPaths(argv, locked);
        if (!network) {
            argv.add("--unshare-net");
        }
        appendDeviceBinds(argv);

        argv.add("--");
        argv.addAll(command);
        return argv;
    }

    /** 在 PATH 中查找系统安装的 bwrap，刻意跳过落在当前工作区里的同名文件防恶意劫持 */
    static Path findBwrap(Path workspace) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            return null;
        }
        // 顺着 PATH 逐段找可执行文件，并用真实路径过滤掉工作区内部伪造的 bwrap
        Path root = workspace == null ? null : workspace.toAbsolutePath().normalize();
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            Path candidate = Path.of(dir).resolve("bwrap");
            if (!Files.isExecutable(candidate)) {
                continue;
            }
            Path resolved = OsSandboxPolicy.real(candidate);
            if (root != null && resolved.startsWith(root)) {
                continue;
            }
            return resolved;
        }
        return null;
    }

    /** 为白名单内的工作目录、临时目录与缓存目录追加可写 bind 挂载 */
    private static void appendWritableBinds(List<String> argv, List<Path> writable) {
        for (Path root : writable) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            argv.add("--bind");
            argv.add(root.toString());
            argv.add(root.toString());
        }
    }

    /** 遮蔽敏感凭据路径：目录盖上只读空 tmpfs，单文件用 /dev/null 盖住，避免沙箱内偷读密钥 */
    private static void appendSensitiveMasks(List<String> argv, List<Path> sensitiveReads) {
        // 先盖目录，并记下已遮蔽的父目录，防止后面重复挂载其内部子路径报错
        List<Path> maskedDirs = new ArrayList<>();
        for (Path secret : sensitiveReads) {
            if (!Files.isDirectory(secret) || maskedDirs.stream().anyMatch(secret::startsWith)) continue;
            argv.add("--tmpfs");
            argv.add(secret.toString());
            argv.add("--remount-ro");
            argv.add(secret.toString());
            maskedDirs.add(secret);
        }

        // 再把未被父目录覆盖到的单个敏感文件（如 ~/.netrc）用 /dev/null 只读替换
        for (Path secret : sensitiveReads) {
            if (!Files.isRegularFile(secret) || maskedDirs.stream().anyMatch(secret::startsWith)) continue;
            argv.add("--ro-bind");
            argv.add("/dev/null");
            argv.add(secret.toString());
        }
    }

    /** 在可写工作区之上把 .git/hooks、.pilot、.mcp.json 等敏感点位重新锁成只读 */
    private static void appendLockedPaths(List<String> argv, List<Path> locked) {
        // 尚不存在的受保护配置与目录提前用只读空挂载占位，阻止沙箱内新建恶意配置或 Git hook
        for (Path path : locked) {
            if (Files.exists(path)) {
                continue;
            }
            String name = path.getFileName() == null ? "" : path.getFileName().toString();
            if (("hooks".equals(name) || "info".equals(name) || ".pilot".equals(name))
                    && path.getParent() != null && Files.isDirectory(path.getParent())) {
                argv.add("--tmpfs");
                argv.add(path.toString());
                argv.add("--remount-ro");
                argv.add(path.toString());
            } else if (("config".equals(name) || ".mcp.json".equals(name))
                    && path.getParent() != null && Files.isDirectory(path.getParent())) {
                argv.add("--ro-bind");
                argv.add("/dev/null");
                argv.add(path.toString());
            }
        }
        for (Path path : locked) {
            if (Files.exists(path)) {
                argv.add("--ro-bind");
                argv.add(path.toString());
                argv.add(path.toString());
            }
        }
    }

    /** 透传白名单里的字符/伪终端设备，跳过符号链接防止设备路径被偷换 */
    private static void appendDeviceBinds(List<String> argv) {
        // 标准设备与伪终端设备使用 --dev-bind 保留设备节点访问权限，避免 Linux 沙箱内 PTY 分配失败
        for (String device : ALLOWED_DEVICES) {
            Path devicePath = Path.of(device);
            if (Files.exists(devicePath) && !Files.isSymbolicLink(devicePath)) {
                argv.add("--dev-bind");
                argv.add(device);
                argv.add(device);
            }
        }
    }
}
