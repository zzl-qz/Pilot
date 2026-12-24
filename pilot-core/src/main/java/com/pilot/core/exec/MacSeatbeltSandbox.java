package com.pilot.core.exec;

import com.pilot.core.nativebridge.PilotExecClient;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * macOS Seatbelt 沙箱包装器：优先通过原生 pilot-exec 建立沙箱，缺失时回退 /usr/bin/sandbox-exec，
 * 并负责 SBPL 规则生成、私有配置文件落盘与过期清理。
 */
@Slf4j
final class MacSeatbeltSandbox {

    private static final Path SANDBOX_EXEC = Path.of("/usr/bin/sandbox-exec"); // macOS 系统自带的 Seatbelt 启动器
    private static final Duration STALE_PROFILE_AGE = Duration.ofHours(1); // 临时 SBPL 规则文件超过 1 小时视为过期可清理
    private static final long PRUNE_INTERVAL_MS = TimeUnit.MINUTES.toMillis(5); // 懒清理过期规则文件的最小时间间隔
    private static final AtomicLong PROFILE_SEQ = new AtomicLong(); // 进程内递增序号，避免同毫秒并发落盘重名
    private static final AtomicLong LAST_PROFILE_PRUNE_MS = new AtomicLong(); // 上一次执行过期清理的时间戳
    private static final List<String> DENIED_MAC_MACH_SERVICES = List.of("com.apple.coreservices.appleevents",
            "com.apple.appleevents", "com.apple.pasteboard.1", "com.apple.SecurityServer.authorization"); // 禁止沙箱内调用的高危 Mach 服务（防控制桌面应用/剪贴板/授权弹窗）
    private static final List<String> ALLOWED_DEVICES = List.of("/dev/null", "/dev/zero", "/dev/urandom",
            "/dev/random", "/dev/tty", "/dev/ptmx", "/dev/dtracehelper"); // 允许读写的基础字符与伪终端设备

    private MacSeatbeltSandbox() {
    }

    /** 检查原生 pilot-exec 是否支持 macOS Seatbelt 沙箱 */
    static boolean hasNativeExecSandbox() {
        return PilotExecClient.probe()
                .filter(info -> info.sandboxAvailable() && "macos".equalsIgnoreCase(info.os()))
                .isPresent();
    }

    /** 只要原生 pilot-exec 或系统 sandbox-exec 任一可用即视为就绪 */
    static boolean isAvailable() {
        return hasNativeExecSandbox() || Files.isExecutable(SANDBOX_EXEC);
    }

    /** 返回面向状态面板的一句话可用性摘要 */
    static String summary() {
        if (hasNativeExecSandbox()) {
            return "macOS 原生 Seatbelt（pilot-exec）就绪";
        }
        return Files.isExecutable(SANDBOX_EXEC)
                ? "macOS Seatbelt 就绪"
                : "macOS 未检测到原生沙箱（pilot-exec / sandbox-exec）";
    }

    /** 用 macOS Seatbelt 包装命令：优先走原生 pilot-exec，缺失时回退 /usr/bin/sandbox-exec */
    static OsSandbox.Launch wrap(List<String> command, Path workspace, List<Path> writable, List<Path> locked,
            List<Path> sensitiveReads, Set<Integer> blockedPorts, boolean network, boolean readOnly,
            boolean strictMode) {
        Path readOnlyTemp = readOnly ? OsSandboxPolicy.ensureSandboxTempDirectory(workspace) : null;

        // 1. 优先使用原生 pilot-exec Seatbelt 能力
        OsSandbox.Launch nativeLaunch = tryWrapNative(command, workspace, readOnlyTemp, writable, locked,
                sensitiveReads, blockedPorts, network, readOnly);
        if (nativeLaunch != null) return nativeLaunch;

        // 2. 回退系统 /usr/bin/sandbox-exec 并写出本次调用专属的 SBPL 规则文件
        if (!Files.isExecutable(SANDBOX_EXEC)) {
            String reason = "隔离：未启用（找不到 /usr/bin/sandbox-exec"
                    + (strictMode ? "，严格沙箱模式下拒绝在本机裸跑）" : "，命令在本机执行）");
            return strictMode ? OsSandbox.refused(reason) : new OsSandbox.Launch(List.copyOf(command), reason, false);
        }
        List<Path> effectiveWritable = readOnly && readOnlyTemp != null
                ? readOnlyWritableRoots(workspace, readOnlyTemp)
                : writable;
        String profile = seatbeltProfile(effectiveWritable, locked, sensitiveReads, blockedPorts, network);
        Path file;
        try {
            file = profileFile(profile);
        } catch (IOException e) {
            String reason = "隔离：未启用（Seatbelt 配置写不出去：" + e.getMessage()
                    + (strictMode ? "，严格沙箱模式下拒绝在本机裸跑）" : "，命令在本机执行）");
            return strictMode ? OsSandbox.refused(reason) : new OsSandbox.Launch(List.copyOf(command), reason, false);
        }

        List<String> argv = new ArrayList<>();
        argv.add(SANDBOX_EXEC.toString());
        argv.add("-f");
        argv.add(file.toString());
        argv.add("--");
        argv.addAll(command);
        return new OsSandbox.Launch(List.copyOf(argv), OsSandbox.label("macOS Seatbelt", network, readOnly), true, file,
                readOnlyTemp);
    }

    /**
     * 生成 macOS Seatbelt（SBPL）规则文本：默认拒绝，按顺序放行读写根与 PTY 设备，再覆写敏感拒读、只读锁定与端口拦截
     */
    static String seatbeltProfile(List<Path> writable, List<Path> locked, List<Path> sensitiveReads,
            Set<Integer> blockedPorts, boolean network) {
        Path profileDir = profileDirectory();
        StringBuilder profile = new StringBuilder();
        profile.append("(version 1)\n(deny default)\n");
        profile.append("(allow file-read*)\n(allow file-read-metadata)\n");
        for (Path secret : sensitiveReads) {
            profile.append("(deny file-read* (subpath \"").append(escape(secret)).append("\"))\n");
        }
        for (Path root : writable) {
            profile.append("(allow file-write* (subpath \"").append(escape(root)).append("\"))\n");
        }

        profile.append("(allow process*)\n(allow signal)\n(allow sysctl-read)\n");
        profile.append("(allow mach*)\n");
        for (String service : DENIED_MAC_MACH_SERVICES) {
            profile.append("(deny mach-lookup (global-name \"").append(service).append("\"))\n");
        }
        profile.append("(allow ipc-posix*)\n");
        profile.append("(allow file-ioctl)\n(allow file-map-executable)\n(allow system-socket)\n");

        // git、编译器与交互式 PTY 命令需要读写基础和伪终端设备，否则 git status 或 openpty() 会报权限不足
        for (String device : ALLOWED_DEVICES) {
            profile.append("(allow file-read* (literal \"").append(device).append("\"))\n");
            profile.append("(allow file-write* (literal \"").append(device).append("\"))\n");
        }
        profile.append("(allow pseudo-tty)\n");
        profile.append("(allow file-read* (regex #\"^/dev/ttys[0-9]+$\"))\n");
        profile.append("(allow file-write* (regex #\"^/dev/ttys[0-9]+$\"))\n");

        for (Path path : locked) {
            profile.append("(deny file-write* (subpath \"").append(escape(path)).append("\"))\n");
        }
        profile.append("(deny file-write* (subpath \"").append(escape(profileDir)).append("\"))\n");
        if (network) {
            profile.append("(allow network*)\n");
            for (int port : blockedPorts) {
                profile.append("(deny network-outbound (remote ip \"localhost:").append(port).append("\"))\n");
            }
        } else {
            profile.append("(deny network*)\n");
        }
        return profile.toString();
    }

    /** 计算临时 SBPL 规则文件的存放目录（优先放到当前用户私有的 ~/.pilot/sandbox-profiles） */
    static Path profileDirectory() {
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            return OsSandboxPolicy.real(Path.of(home)).resolve(".pilot").resolve("sandbox-profiles");
        }
        String user = System.getProperty("user.name", "pilot");
        return OsSandboxPolicy.real(PilotTemp.directory("sandbox-profiles-" + Integer.toUnsignedString(user.hashCode())));
    }

    /** 把 SBPL 规则原子写入仅当前用户可读写的私有目录，并顺手触发过期文件懒清理 */
    static Path profileFile(String profile) throws IOException {
        // 1. 建目录、懒清理过期残留，并把目录权限收紧成 700 防止同机其他用户窥探或篡改
        Path dir = profileDirectory();
        Files.createDirectories(dir);
        pruneStaleProfilesLazily(dir);
        var privateDirectory = PosixFilePermissions.fromString("rwx------");
        var privateFile = PosixFilePermissions.fromString("rw-------");
        try {
            Files.setPosixFilePermissions(dir, privateDirectory);
        } catch (UnsupportedOperationException e) {
            log.debug("当前文件系统不支持 POSIX 权限设置 ({}): {}", dir, e.getMessage());
        }

        // 2. 用规则哈希 + 递增序号 + 随机串拼出唯一文件名，原子落盘后收紧成 600 权限
        String unique = Long.toHexString(PROFILE_SEQ.incrementAndGet()) + "-"
                + UUID.randomUUID().toString().substring(0, 8);
        Path file = dir.resolve("pilot-seatbelt-" + profileHash(profile) + "-" + unique + ".sb");
        FileTrees.writeAtomic(file, profile);
        try {
            Files.setPosixFilePermissions(file, privateFile);
        } catch (UnsupportedOperationException e) {
            log.debug("当前文件系统不支持设置沙箱配置文件权限 ({}): {}", file, e.getMessage());
        }
        return file;
    }

    /** 命令结束后删除本次生成的 .sb 临时规则文件，只删 .sb 后缀防误删 */
    static void deleteProfileFile(Path file) {
        if (file == null || file.getFileName() == null || !file.getFileName().toString().endsWith(".sb")) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("清理临时 Seatbelt 配置文件失败 ({}): {}", file, e.getMessage());
        }
    }

    /** 清理默认配置目录里超过 1 小时未删掉的残留 .sb 文件 */
    static int pruneStaleProfiles() {
        return pruneStaleProfiles(profileDirectory(), Instant.now().minus(STALE_PROFILE_AGE));
    }

    /** 删除指定目录下修改时间早于截止点的 .sb 规则文件并返回清理数量 */
    static int pruneStaleProfiles(Path dir, Instant cutoff) {
        if (dir == null || cutoff == null || !Files.isDirectory(dir)) return 0;
        int removed = 0;
        for (Path candidate : listProfileFiles(dir)) {
            if (deleteIfStale(candidate, cutoff)) removed++;
        }
        return removed;
    }

    /** 尝试通过原生 pilot-exec 生成沙箱启动命令，不可用时返回 null 交由 sandbox-exec 回退 */
    private static OsSandbox.Launch tryWrapNative(List<String> command, Path workspace, Path readOnlyTemp,
            List<Path> writable, List<Path> locked, List<Path> sensitiveReads, Set<Integer> blockedPorts,
            boolean network, boolean readOnly) {
        if (!hasNativeExecSandbox()) return null;
        var spec = new PilotExecClient.SandboxSpec(readOnly ? null : workspace, null, readOnlyTemp, writable,
                locked, sensitiveReads, blockedPorts, network, readOnly, command);
        var nativeCmd = PilotExecClient.buildSandboxCommand(spec);
        if (nativeCmd.isEmpty()) return null;
        return new OsSandbox.Launch(nativeCmd.get(),
                OsSandbox.label("macOS Seatbelt (pilot-exec)", network, readOnly), true, null, readOnlyTemp);
    }

    /** 列出配置目录下的全部 .sb 规则文件，扫描异常时返回空列表 */
    private static List<Path> listProfileFiles(Path dir) {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName() != null && p.getFileName().toString().endsWith(".sb"))
                    .toList();
        } catch (IOException e) {
            log.debug("扫描 Seatbelt 配置目录失败 ({}): {}", dir, e.getMessage());
            return List.of();
        }
    }

    /** 仅当文件最后修改时间早于阈值时执行删除，单文件失败不影响其余文件清理 */
    private static boolean deleteIfStale(Path candidate, Instant cutoff) {
        try {
            return Files.getLastModifiedTime(candidate).toInstant().isBefore(cutoff)
                    && Files.deleteIfExists(candidate);
        } catch (IOException e) {
            log.debug("删除陈旧 Seatbelt 配置文件失败 ({}): {}", candidate, e.getMessage());
            return false;
        }
    }

    /** 转义写入 SBPL 字符串字面量的路径，遇到换行等控制字符直接拒签防规则注入 */
    static String escapeRawPath(String raw) {
        StringBuilder out = new StringBuilder(raw.length() + 8);
        // 逐字符扫描：控制字符会截断或注入 SBPL 语句必须硬拦，反斜杠与双引号按字面量转义
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException("Seatbelt 路径包含非法控制字符，拒绝生成沙箱配置");
            }
            if (ch == '\\' || ch == '"') {
                out.append('\\').append(ch);
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    /** 只读模式下把临时目录的规范路径和符号链接原始路径一并放行，避免 macOS /var -> /private/var 写失败 */
    private static List<Path> readOnlyWritableRoots(Path workspace, Path canonicalTemp) {
        Set<Path> roots = new LinkedHashSet<>();
        roots.add(canonicalTemp);
        Path rawTemp = OsSandboxPolicy.sandboxTempDirectory(workspace);
        if (rawTemp != null) {
            roots.add(rawTemp);
        }
        return List.copyOf(roots);
    }

    /** 节流触发过期 .sb 清理，每 5 分钟最多扫一次目录避免高频命令每次都遍历磁盘 */
    private static void pruneStaleProfilesLazily(Path dir) {
        long now = System.currentTimeMillis();
        long last = LAST_PROFILE_PRUNE_MS.get();
        if (last != 0L && now - last < PRUNE_INTERVAL_MS) {
            return;
        }
        if (LAST_PROFILE_PRUNE_MS.compareAndSet(last, now)) {
            pruneStaleProfiles(dir, Instant.now().minus(STALE_PROFILE_AGE));
        }
    }

    private static String profileHash(String profile) {
        return Sha256.hex(profile).substring(0, 16);
    }

    private static String escape(Path path) {
        return escapeRawPath(path.toString());
    }
}
