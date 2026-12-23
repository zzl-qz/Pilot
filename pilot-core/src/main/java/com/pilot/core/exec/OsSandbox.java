package com.pilot.core.exec;

import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.RealPaths;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 操作系统级命令沙箱统一入口：按运行平台分发至 macOS Seatbelt、Linux bubblewrap 或 Windows 受限令牌，
 * 屏蔽宿主敏感凭据与受保护控制端口，并锁定工作区 .git/.pilot/.mcp.json 元数据为只读。
 */
public final class OsSandbox {

    private static volatile BooleanSupplier runtimeEnabledSupplier; // 运行时持久化沙箱开关提供者
    private static volatile Supplier<SandboxMode> runtimeModeSupplier; // 运行时沙箱模式提供者

    private OsSandbox() {
    }

    public enum Family {
        MAC,
        LINUX,
        WINDOWS;

        static Family current() {
            if (HostOs.isMac()) {
                return MAC;
            }
            if (HostOs.isWindows()) {
                return WINDOWS;
            }
            return LINUX;
        }
    }

    /**
     * 沙箱包装后的命令启动规格；enforced 表示本次启动是否实际进入系统级沙箱
     */
    public record Launch(List<String> command, String label, boolean enforced, Path profileFile, Path tempDir) {
        public Launch(List<String> command, String label, boolean enforced) {
            this(command, label, enforced, null, null);
        }

        public Launch(List<String> command, String label, boolean enforced, Path profileFile) {
            this(command, label, enforced, profileFile, null);
        }

        public void cleanup() {
            deleteProfileFile(profileFile);
        }

        public void cleanupOnExit(Process process) {
            if (profileFile == null) {
                return;
            }
            if (process == null) {
                deleteProfileFile(profileFile);
                return;
            }
            process.onExit().whenComplete((p, err) -> deleteProfileFile(profileFile));
        }

        public void cleanupOnExit(Long pid) {
            if (profileFile == null) {
                return;
            }
            if (pid == null) {
                deleteProfileFile(profileFile);
                return;
            }
            ProcessHandle.of(pid).ifPresentOrElse(
                    handle -> handle.onExit().whenComplete((ph, err) -> deleteProfileFile(profileFile)),
                    () -> deleteProfileFile(profileFile));
        }
    }

    /**
     * 绑定运行时持久化开关（如 SettingsStore 里的命令沙箱开关）；设为 null 恢复默认关闭
     */
    public static void setEnabledSupplier(BooleanSupplier supplier) {
        runtimeEnabledSupplier = supplier;
    }

    /**
     * 绑定运行时沙箱模式（只读 / 工作区可写 / 完全访问）；设为 null 恢复默认
     */
    public static void setModeSupplier(Supplier<SandboxMode> supplier) {
        runtimeModeSupplier = supplier;
    }

    /**
     * 当前生效的沙箱模式：显式系统属性与严格模式优先，其次运行时配置，最后按平台可用性回退
     */
    public static SandboxMode currentMode() {
        String explicit = System.getProperty("pilot.os.sandbox");
        if (explicit != null && !explicit.isBlank()) {
            return Boolean.parseBoolean(explicit.strip())
                    ? SandboxMode.WORKSPACE_WRITE
                    : SandboxMode.DANGER_FULL_ACCESS;
        }
        if (strictMode()) {
            return SandboxMode.WORKSPACE_WRITE;
        }
        // 旧布尔开关显式关闭时直接落到完全访问，避免被下方模式兜底重新打开
        BooleanSupplier enabled = runtimeEnabledSupplier;
        if (enabled != null && !enabled.getAsBoolean()) {
            return SandboxMode.DANGER_FULL_ACCESS;
        }
        Supplier<SandboxMode> supplier = runtimeModeSupplier;
        if (supplier != null) {
            SandboxMode mode = supplier.get();
            if (mode != null) {
                return mode;
            }
        }
        return sandboxAvailable() ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
    }

    /**
     * 当前命令沙箱是否生效：仅运行时档位显式为「完全访问」或旧开关显式关闭时返回 false
     */
    public static boolean isSandboxEnabled() {
        String explicit = System.getProperty("pilot.os.sandbox");
        if (explicit != null && !explicit.isBlank()) {
            return Boolean.parseBoolean(explicit.strip());
        }
        if (strictMode()) {
            return true;
        }
        BooleanSupplier enabled = runtimeEnabledSupplier;
        if (enabled != null && !enabled.getAsBoolean()) {
            return false;
        }
        Supplier<SandboxMode> supplier = runtimeModeSupplier;
        if (supplier == null) {
            return true;
        }
        SandboxMode mode = supplier.get();
        return mode == null || mode.sandboxed();
    }

    /**
     * 返回当前操作系统平台的沙箱能力简述，供前端设置页展示跨平台状态
     */
    public static String platformSandboxSummary() {
        return switch (Family.current()) {
            case MAC -> MacSeatbeltSandbox.summary();
            case LINUX -> LinuxBwrapSandbox.summary();
            case WINDOWS -> WindowsTokenSandbox.summary();
        };
    }

    /**
     * Windows 是否找到了受限令牌运行器；fail-closed 模式下决定命令能否启动
     */
    public static boolean windowsRunnerPresent() {
        return WindowsTokenSandbox.runnerPresent();
    }

    /**
     * 在启动受限命令前单独完成一次幂等的 Windows 工作区与缓存 NTFS ACL 预授权
     */
    public static String prepareWindowsWorkspace(Path workspace, List<Path> extraWritable, SandboxMode mode) {
        return WindowsTokenSandbox.prepareWorkspace(workspace, extraWritable, mode);
    }

    /**
     * 当前平台是否具备可用沙箱后端
     */
    public static boolean sandboxAvailable() {
        return switch (Family.current()) {
            case WINDOWS -> WindowsTokenSandbox.isAvailable();
            case MAC -> MacSeatbeltSandbox.isAvailable();
            case LINUX -> LinuxBwrapSandbox.isAvailable();
        };
    }

    /**
     * 当前平台可提供的隔离强度：Windows 受限令牌为 partial，macOS / Linux 为 full
     */
    public static String enforcement() {
        return HostOs.isWindows() ? "partial" : "full";
    }

    /**
     * 登记需禁止沙箱子进程连接的本机控制端口（如 Pilot 服务端口）
     */
    public static void protectLocalPort(int port) {
        OsSandboxPolicy.protectLocalPort(port);
    }

    public static void unprotectLocalPort(int port) {
        OsSandboxPolicy.unprotectLocalPort(port);
    }

    /**
     * 登记额外需禁止沙箱子进程读取的宿主敏感文件或目录
     */
    public static void registerSensitivePath(Path path) {
        OsSandboxPolicy.registerSensitivePath(path);
    }

    public static void unregisterSensitivePath(Path path) {
        OsSandboxPolicy.unregisterSensitivePath(path);
    }

    /**
     * 当前需拦截回环访问的本机端口集合（含服务端口与运行中桌面的 CDP/控制端口）
     */
    public static Set<Integer> protectedLocalPorts() {
        return OsSandboxPolicy.protectedLocalPorts();
    }

    public static Launch wrap(List<String> command, Path workspace) {
        return wrap(command, workspace, List.of());
    }

    public static Launch wrap(List<String> command, Path workspace, List<Path> extraWritable) {
        return wrap(command, workspace, Family.current(), networkAllowed(), extraWritable, null);
    }

    /**
     * 按会话或项目覆盖开关决定是否套用 OS 沙箱（显式系统属性与严格模式优先级更高）
     */
    public static Launch wrap(List<String> command, Path workspace, List<Path> extraWritable, Boolean enabledOverride) {
        return wrap(command, workspace, Family.current(), networkAllowed(), extraWritable, enabledOverride);
    }

    /**
     * 按沙箱模式包装命令：只读不授权工作区写入，工作区可写沿用标准边界，完全访问不套沙箱
     */
    public static Launch wrap(List<String> command, Path workspace, List<Path> extraWritable, SandboxMode mode) {
        return wrapMode(command, workspace, Family.current(), networkAllowed(), extraWritable, mode, null);
    }

    /**
     * 带显式工作目录的模式包装（Windows 运行器自行设置子进程 cwd，需显式传递 --workdir）
     */
    public static Launch wrap(List<String> command, Path workspace, List<Path> extraWritable, SandboxMode mode,
            Path workdir) {
        return wrapMode(command, workspace, Family.current(), networkAllowed(), extraWritable, mode, workdir);
    }

    /**
     * 删除单次调用生成的临时 Seatbelt 配置文件（仅限 .sb 普通文件，安全幂等）
     */
    public static void deleteProfileFile(Path file) {
        MacSeatbeltSandbox.deleteProfileFile(file);
    }

    /**
     * 清理 ~/.pilot/sandbox-profiles/ 下超过 1 小时的陈旧 .sb 配置文件
     */
    public static int pruneStaleProfiles() {
        return MacSeatbeltSandbox.pruneStaleProfiles();
    }

    static Launch wrapMode(List<String> command, Path workspace, Family family, boolean network,
            List<Path> extraWritable, SandboxMode mode, Path workdir) {
        if (mode == null) {
            return wrap(command, workspace, family, network, extraWritable, null);
        }
        if (!mode.sandboxed()) {
            return new Launch(List.copyOf(command), "隔离：已关闭（完全访问模式，命令直接在本机执行）", false);
        }
        Path root = OsSandboxPolicy.real(workspace);
        boolean writable = mode.workspaceWritable();
        List<Path> writeRoots = writable ? OsSandboxPolicy.writableRoots(root, family, extraWritable) : List.of();
        List<Path> locked = writable ? OsSandboxPolicy.protectedWrites(root, extraWritable) : List.of();
        List<Path> projectRoots = RealPaths.visible(root, extraWritable, false);
        List<Path> sensitiveReads = OsSandboxPolicy.protectedReads(projectRoots);
        Set<Integer> blockedPorts = OsSandboxPolicy.protectedLocalPorts();
        boolean readOnly = mode == SandboxMode.READ_ONLY;
        return dispatch(family, command, root, writeRoots, locked, sensitiveReads, blockedPorts, network, readOnly,
                workdir);
    }

    static Launch wrap(List<String> command, Path workspace, Family family, boolean network) {
        return wrap(command, workspace, family, network, List.of(), null);
    }

    static Launch wrap(List<String> command, Path workspace, Family family, boolean network, List<Path> extraWritable) {
        return wrap(command, workspace, family, network, extraWritable, null);
    }

    static Launch wrap(List<String> command, Path workspace, Family family, boolean network, List<Path> extraWritable,
            Boolean enabledOverride) {
        if (!enabled(enabledOverride)) {
            return new Launch(List.copyOf(command), "隔离：未启用（命令沙箱未开启，命令在本机执行，可在设置中开启）", false);
        }
        Path root = OsSandboxPolicy.real(workspace);
        List<Path> writable = OsSandboxPolicy.writableRoots(root, family, extraWritable);
        List<Path> locked = OsSandboxPolicy.protectedWrites(root, extraWritable);
        List<Path> projectRoots = RealPaths.visible(root, extraWritable, false);
        List<Path> sensitiveReads = OsSandboxPolicy.protectedReads(projectRoots);
        Set<Integer> blockedPorts = OsSandboxPolicy.protectedLocalPorts();
        return dispatch(family, command, root, writable, locked, sensitiveReads, blockedPorts, network, false, null);
    }

    static boolean networkAllowed() {
        String property = System.getProperty("pilot.execution.command-network");
        if (property != null && !property.isBlank()) {
            return Boolean.parseBoolean(property.strip());
        }
        String env = System.getenv("PILOT_EXECUTION_COMMAND_NETWORK");
        if (env != null && !env.isBlank()) {
            return Boolean.parseBoolean(env.strip());
        }
        return true;
    }

    static boolean strictMode() {
        String property = System.getProperty("pilot.sandbox.strict");
        if (property != null && !property.isBlank()) {
            return Boolean.parseBoolean(property.strip());
        }
        String env = System.getenv("PILOT_SANDBOX_STRICT");
        return env != null && Boolean.parseBoolean(env.strip());
    }

    static String label(String backend, boolean network, boolean readOnly) {
        return "隔离：已隔离，" + backend + "（" + (readOnly ? "工作区只读" : "工作区可写，构建缓存可写")
                + "，.git/.pilot 只读，敏感凭据拒读，网络" + (network ? "允许" : "关闭") + "）";
    }

    static Launch refused(String label) {
        return new Launch(List.of(), label, false);
    }

    static Launch windows(List<String> command, Path workspace, List<Path> writable) {
        return windows(command, workspace, writable, List.of(), false, null);
    }

    static Launch windows(List<String> command, Path workspace, List<Path> writable, List<Path> locked) {
        return windows(command, workspace, writable, locked, false, null);
    }

    static Launch windows(List<String> command, Path workspace, List<Path> writable, List<Path> locked,
            boolean readOnly) {
        return windows(command, workspace, writable, locked, readOnly, null);
    }

    static Launch windows(List<String> command, Path workspace, List<Path> writable, List<Path> locked,
            boolean readOnly, Path workdir) {
        return WindowsTokenSandbox.wrap(command, workspace, writable, locked, readOnly, workdir);
    }

    static Path sandboxTempDirectory(Path workspace) {
        return OsSandboxPolicy.sandboxTempDirectory(workspace);
    }

    static List<Path> windowsWriteRoots(List<Path> writable, Path workspace) {
        return WindowsTokenSandbox.writeRoots(writable, workspace);
    }

    static Path windowsRunner() {
        return WindowsTokenSandbox.runner();
    }

    static String seatbeltProfile(List<Path> writable, List<Path> locked, boolean network) {
        return MacSeatbeltSandbox.seatbeltProfile(writable, locked, OsSandboxPolicy.protectedReads(writable),
                OsSandboxPolicy.protectedLocalPorts(), network);
    }

    static String seatbeltProfile(List<Path> writable, List<Path> locked, List<Path> sensitiveReads,
            Set<Integer> blockedPorts, boolean network) {
        return MacSeatbeltSandbox.seatbeltProfile(writable, locked, sensitiveReads, blockedPorts, network);
    }

    static List<String> bwrapCommand(Path bwrap, List<Path> writable, List<Path> locked, boolean network,
            List<String> command) {
        return LinuxBwrapSandbox.bwrapCommand(bwrap, writable, locked, List.of(), network, command);
    }

    static List<String> bwrapCommand(Path bwrap, List<Path> writable, List<Path> locked, List<Path> sensitiveReads,
            boolean network, List<String> command) {
        return LinuxBwrapSandbox.bwrapCommand(bwrap, writable, locked, sensitiveReads, network, command);
    }

    static List<Path> writableRoots(Path workspace, Family family) {
        return OsSandboxPolicy.writableRoots(workspace, family, List.of());
    }

    static List<Path> writableRoots(Path workspace, Family family, List<Path> extraWritable) {
        return OsSandboxPolicy.writableRoots(workspace, family, extraWritable);
    }

    static List<Path> protectedWrites(Path workspace) {
        return OsSandboxPolicy.protectedWrites(workspace, List.of());
    }

    static List<Path> protectedWrites(Path workspace, List<Path> extraWritable) {
        return OsSandboxPolicy.protectedWrites(workspace, extraWritable);
    }

    static List<Path> protectedReads(List<Path> writable) {
        return OsSandboxPolicy.protectedReads(writable);
    }

    static Path profileDirectory() {
        return MacSeatbeltSandbox.profileDirectory();
    }

    static Path profileFile(String profile) throws IOException {
        return MacSeatbeltSandbox.profileFile(profile);
    }

    static int pruneStaleProfiles(Path dir, Instant cutoff) {
        return MacSeatbeltSandbox.pruneStaleProfiles(dir, cutoff);
    }

    static Path real(Path path) {
        return OsSandboxPolicy.real(path);
    }

    static String escapeRawPath(String raw) {
        return MacSeatbeltSandbox.escapeRawPath(raw);
    }

    private static Launch dispatch(Family family, List<String> command, Path root, List<Path> writable,
            List<Path> locked, List<Path> sensitiveReads, Set<Integer> blockedPorts, boolean network, boolean readOnly,
            Path workdir) {
        boolean strict = strictMode();
        return switch (family) {
            case MAC -> MacSeatbeltSandbox.wrap(command, root, writable, locked, sensitiveReads, blockedPorts, network,
                    readOnly, strict);
            case LINUX -> LinuxBwrapSandbox.wrap(command, root, writable, locked, sensitiveReads, network, readOnly,
                    strict);
            case WINDOWS -> WindowsTokenSandbox.wrap(command, root, writable, locked, readOnly, workdir);
        };
    }

    private static boolean enabled(Boolean enabledOverride) {
        String explicit = System.getProperty("pilot.os.sandbox");
        if (explicit != null && !explicit.isBlank()) {
            return !"false".equalsIgnoreCase(explicit.strip());
        }
        if (strictMode()) {
            return true;
        }
        if (enabledOverride != null) {
            return enabledOverride;
        }
        BooleanSupplier supplier = runtimeEnabledSupplier;
        if (supplier != null) {
            return supplier.getAsBoolean();
        }
        return WindowsTokenSandbox.hasRunnerConfigured();
    }
}
