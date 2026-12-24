package com.pilot.core.exec;

import com.pilot.core.nativebridge.CodeSourceLocator;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Windows 受限令牌沙箱包装器（fail-closed）：负责 pilot-sandbox.exe 运行器发现、
 * --probe / git 冒烟探测缓存、首次工作区 NTFS ACL 预授权（--prepare）与受限启动参数组装。
 */
final class WindowsTokenSandbox {

    private static final String RUNNER_NAME = "pilot-sandbox.exe";
    private static final int MAX_CACHED_KEYS = 256;
    private static final int PREPARE_LOCK_STRIPES = 64;
    private static final long PREPARE_TIMEOUT_SECONDS = 180L;

    private static final ConcurrentHashMap<String, Integer> PROBE_RESULTS = new ConcurrentHashMap<>(); // 运行器探活退出码缓存
    private static final Set<String> SMOKE_SUCCESSES = ConcurrentHashMap.newKeySet(); // 冒烟通过的运行器指纹
    private static final Set<String> SMOKE_FAILURES = ConcurrentHashMap.newKeySet(); // 冒烟失败的运行器指纹
    private static final Set<String> PREPARED_KEYS = ConcurrentHashMap.newKeySet(); // 已完成 ACL 预授权的工作区组合键
    private static final Object[] PREPARE_LOCK_POOL = createLockPool(PREPARE_LOCK_STRIPES); // 按配置键分段的初始化锁

    private WindowsTokenSandbox() {
    }

    static boolean isAvailable() {
        return runner() != null;
    }

    static boolean runnerPresent() {
        return HostOs.isWindows() && runner() != null;
    }

    /**
     * 只认显式配置：自动发现运行器不隐式打开默认关闭的沙箱，仍由界面开关决定
     */
    static boolean hasRunnerConfigured() {
        String prop = System.getProperty("pilot.windows.sandbox.runner");
        if (prop != null && !prop.isBlank()) {
            return true;
        }
        String env = System.getenv("PILOT_WINDOWS_SANDBOX_RUNNER");
        return env != null && !env.isBlank();
    }

    static String summary() {
        Path runner = runner();
        if (runner == null) {
            return "Windows 未找到 pilot-sandbox.exe（fail-closed：命令不会执行，可用 scripts/build-windows-sandbox.ps1 构建）";
        }
        if (SMOKE_FAILURES.contains(runnerFingerprint(runner))) {
            return "Windows 受限令牌运行器存在但冒烟未通过（当前环境限制受限令牌子进程启动，可运行 scripts/repair-windows-sandbox-acl.ps1 排查）";
        }
        return "Windows 受限令牌运行器就绪";
    }

    /**
     * 在正式启动命令前单独执行一次幂等的工作区与缓存 NTFS 权限授权（--prepare），
     * 避免大工作区首次铺 ACL 消耗命令自身的执行超时；同一 JVM 对同一配置只准备一次。
     */
    static String prepareWorkspace(Path workspace, List<Path> extraWritable, SandboxMode mode) {
        if (!HostOs.isWindows() || mode != SandboxMode.WORKSPACE_WRITE
                || !"true".equalsIgnoreCase(System.getProperty("pilot.windows.sandbox.smoke", "true"))) {
            return null;
        }
        Path runner = runner();
        if (runner == null || !Files.isRegularFile(runner)) {
            return null;
        }
        Path root = OsSandboxPolicy.real(workspace);
        List<Path> writable = OsSandboxPolicy.writableRoots(root, OsSandbox.Family.WINDOWS, extraWritable);
        List<Path> writeRoots = writeRoots(writable, root);
        List<Path> locked = OsSandboxPolicy.protectedWrites(root, extraWritable);
        Path temp = OsSandboxPolicy.sandboxTempDirectory(root);

        String key = buildPrepareKey(runner, root, temp, writeRoots, locked);
        if (PREPARED_KEYS.contains(key)) {
            return null;
        }
        Object lock = PREPARE_LOCK_POOL[(key.hashCode() & 0x7fffffff) % PREPARE_LOCK_STRIPES];
        synchronized (lock) {
            if (PREPARED_KEYS.contains(key)) {
                return null;
            }
            return executePrepare(runner, root, temp, writeRoots, locked, key);
        }
    }

    /**
     * 按 fail-closed 原则组装 Windows 受限令牌启动命令；运行器缺失、建牌失败或冒烟失败均拒绝裸跑
     */
    static OsSandbox.Launch wrap(List<String> command, Path workspace, List<Path> writable, List<Path> locked,
            boolean readOnly, Path workdir) {
        Path runner = runner();
        if (runner == null) {
            return OsSandbox.refused("隔离：命令未启动（未找到 Windows 受限令牌运行器 pilot-sandbox.exe，"
                    + "先运行 scripts/build-windows-sandbox.ps1；要让命令在本机执行请显式申请脱离沙箱）");
        }
        if (!Files.isRegularFile(runner)) {
            return OsSandbox.refused("隔离：命令未启动（Windows 写入限制运行器缺失，沙箱未能建立）");
        }
        int status;
        try {
            status = probe(runner);
        } catch (IOException e) {
            return OsSandbox.refused("隔离：命令未启动（Windows 沙箱未能建立：" + e.getMessage() + "）");
        }
        if (status != 0) {
            return OsSandbox.refused("隔离：命令未启动（Windows 受限令牌建立失败，沙箱未能建立，退出码 " + status + "）");
        }
        if (!smokePassed(runner)) {
            return OsSandbox.refused("隔离：命令未启动（Windows 受限令牌无法启动子进程，沙箱未能建立；"
                    + "运行 scripts/repair-windows-sandbox-acl.ps1 排查文件权限后重试）");
        }

        Path temp = OsSandboxPolicy.sandboxTempDirectory(workspace);
        List<String> argv = new ArrayList<>();
        argv.add(runner.toString());
        argv.add("--workspace");
        argv.add(workspace.toString());
        argv.add("--temp");
        argv.add(temp.toString());
        if (workdir != null && !OsSandboxPolicy.sameDirectory(workdir, workspace)) {
            argv.add("--workdir");
            argv.add(workdir.toString());
        }
        if (readOnly) {
            // 只读模式：不授权工作区写入，只保留私有临时目录
            argv.add("--read-only");
        } else {
            appendWritableAndDenyArgs(argv, writable, workspace, locked);
        }
        argv.add("--");
        argv.addAll(command);

        String modeText = readOnly
                ? "partial：工作区只读，只有本次私有临时目录可写，读盘和网络仍按系统原样"
                : "partial：写入已限制，工作区、构建缓存与本次私有临时目录可写，读盘和网络仍按系统原样";
        return new OsSandbox.Launch(List.copyOf(argv), "隔离：Windows 受限令牌（" + modeText + "）", true);
    }

    /**
     * 过滤交给运行器做 --write 的目录：排除工作区自身、系统临时目录根与尚不存在的缓存目录
     */
    static List<Path> writeRoots(List<Path> writable, Path workspace) {
        Path systemTemp = OsSandboxPolicy.real(Path.of(System.getProperty("java.io.tmpdir", "/tmp")));
        List<Path> roots = new ArrayList<>();
        for (Path root : writable) {
            if (OsSandboxPolicy.sameDirectory(root, workspace)
                    || OsSandboxPolicy.sameDirectory(root, systemTemp)
                    || !Files.isDirectory(root)) {
                continue;
            }
            roots.add(root);
        }
        return roots;
    }

    /**
     * 定位 pilot-sandbox.exe：显式系统属性/环境变量优先，其次按产品目录约定自动发现
     */
    static Path runner() {
        String configured = System.getProperty("pilot.windows.sandbox.runner", "");
        if (configured.isBlank()) {
            configured = System.getenv("PILOT_WINDOWS_SANDBOX_RUNNER");
        }
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        if (!autodiscoverEnabled()) {
            return null;
        }
        for (Path candidate : runnerCandidates()) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static String buildPrepareKey(Path runner, Path root, Path temp, List<Path> writeRoots, List<Path> locked) {
        StringBuilder keyBuilder = new StringBuilder(runnerFingerprint(runner))
                .append('\0').append(root)
                .append('\0').append(temp);
        for (Path writeRoot : writeRoots) {
            keyBuilder.append('\0').append(writeRoot);
        }
        for (Path deny : locked) {
            if (Files.exists(deny)) {
                keyBuilder.append('\0').append(deny);
            }
        }
        return keyBuilder.toString();
    }

    private static String executePrepare(Path runner, Path root, Path temp, List<Path> writeRoots, List<Path> locked,
            String key) {
        List<String> argv = new ArrayList<>();
        argv.add(runner.toString());
        argv.add("--prepare");
        argv.add("--workspace");
        argv.add(root.toString());
        argv.add("--temp");
        argv.add(temp.toString());
        for (Path writeRoot : writeRoots) {
            argv.add("--write");
            argv.add(writeRoot.toString());
        }
        for (Path deny : locked) {
            if (Files.exists(deny)) {
                argv.add("--deny");
                argv.add(deny.toString());
            }
        }
        try {
            Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            Thread reader = new Thread(() -> {
                try {
                    out.append(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // 子进程强制中止时流关闭，忽略读尾异常
                }
            }, "pilot-sandbox-prepare-reader");
            reader.setDaemon(true);
            reader.start();

            if (!process.waitFor(PREPARE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "隔离：命令未启动（Windows 沙箱首次授权工作区或构建缓存超时，请先在宿主机运行 scripts/repair-windows-sandbox-acl.ps1 或切换沙箱模式后重试）";
            }
            try {
                reader.join(2_000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            int exit = process.exitValue();
            if (exit == 0) {
                rememberBounded(PREPARED_KEYS, key);
                return null;
            }
            String detail = out.toString().strip();
            if (detail.contains("unknown option --prepare")) {
                rememberBounded(PREPARED_KEYS, key);
                return null;
            }
            return "隔离：命令未启动（Windows 沙箱工作区授权失败，退出码 " + exit + (detail.isBlank() ? "" : "：" + detail) + "）";
        } catch (IOException e) {
            return "隔离：命令未启动（无法运行 Windows 沙箱授权准备：" + e.getMessage() + "）";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "隔离：命令未启动（Windows 沙箱工作区权限初始化被中断）";
        }
    }

    private static boolean autodiscoverEnabled() {
        String property = System.getProperty("pilot.windows.sandbox.autodiscover");
        return property == null || !"false".equalsIgnoreCase(property.strip());
    }

    private static void appendWritableAndDenyArgs(List<String> argv, List<Path> writable, Path workspace,
            List<Path> locked) {
        for (Path root : writeRoots(writable, workspace)) {
            argv.add("--write");
            argv.add(root.toString());
        }
        for (Path deny : locked) {
            if (!Files.exists(deny)) continue;
            argv.add("--deny");
            argv.add(deny.toString());
        }
    }

    private static List<Path> runnerCandidates() {
        List<Path> candidates = new ArrayList<>();
        Path data = OsSandboxPolicy.dataDirectory();
        if (data != null) candidates.add(data.resolve("bin").resolve(RUNNER_NAME));
        Path codeDir = CodeSourceLocator.resolveArchiveOrClassesDir(OsSandbox.class);
        if (codeDir == null) return candidates;
        candidates.add(codeDir.resolve("bin").resolve(RUNNER_NAME));
        Path parent = codeDir.getParent();
        if (parent != null) candidates.add(parent.resolve("bin").resolve(RUNNER_NAME));
        // 源码态启动目录未必是仓库根，从 classes 向上探测仓库根 .pilot/bin
        Path cursor = codeDir;
        for (int depth = 0; depth < 4 && cursor != null; depth++) {
            candidates.add(cursor.resolve(".pilot").resolve("bin").resolve(RUNNER_NAME));
            cursor = cursor.getParent();
        }
        return candidates;
    }

    private static int probe(Path runner) throws IOException {
        String key = runnerFingerprint(runner);
        Integer cached = PROBE_RESULTS.get(key);
        if (cached != null) return cached;
        int status = runProbe(runner);
        if (status < 0) return status;
        if (PROBE_RESULTS.size() >= MAX_CACHED_KEYS) PROBE_RESULTS.clear();
        PROBE_RESULTS.put(key, status);
        return status;
    }

    private static int runProbe(Path runner) throws IOException {
        Process process = new ProcessBuilder(runner.toString(), "--probe").redirectErrorStream(true).start();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return -1;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return -1;
        }
        return process.exitValue();
    }

    /**
     * 实测一次 git 冒烟以暴露 NUL 权限等受限令牌环境不兼容问题，并按运行器指纹缓存结果
     */
    private static boolean smokePassed(Path runner) {
        if (!"true".equalsIgnoreCase(System.getProperty("pilot.windows.sandbox.smoke", "true"))) {
            return true;
        }
        String key = runnerFingerprint(runner);
        if (SMOKE_SUCCESSES.contains(key)) {
            return true;
        }
        if (SMOKE_FAILURES.contains(key)) {
            return false;
        }
        if (runSmoke(runner)) {
            rememberBounded(SMOKE_SUCCESSES, key);
            return true;
        }
        rememberBounded(SMOKE_FAILURES, key);
        return false;
    }

    private static boolean runSmoke(Path runner) {
        Path dir = null;
        Path temp = null;
        try {
            // 冒烟使用系统临时目录下的两个独立目录，避免数据目录 ACL 干扰判断
            dir = Files.createTempDirectory("pilot-smoke-");
            temp = Files.createTempDirectory("pilot-smoke-tmp-");
            // 用 git 而非 cmd 冒烟：git 会打开 NUL 并加载 MSYS 运行时，更能暴露受限令牌环境问题
            Process process = new ProcessBuilder(runner.toString(), "--workspace", dir.toString(), "--temp",
                    temp.toString(), "--", "cmd", "/c", "git", "--version")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (dir != null) {
                FileTrees.deleteBestEffort(dir);
            }
            if (temp != null) {
                FileTrees.deleteBestEffort(temp);
            }
        }
    }

    private static String runnerFingerprint(Path runner) {
        try {
            Path normalized = runner.toAbsolutePath().normalize();
            return normalized + "|" + Files.getLastModifiedTime(normalized).toMillis() + "|" + Files.size(normalized);
        } catch (IOException ignored) {
            return runner.toString();
        }
    }

    private static Object[] createLockPool(int count) {
        Object[] stripes = new Object[count];
        for (int i = 0; i < count; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    private static void rememberBounded(Set<String> cache, String key) {
        if (cache.size() >= MAX_CACHED_KEYS && !cache.contains(key)) {
            cache.clear();
        }
        cache.add(key);
    }
}
