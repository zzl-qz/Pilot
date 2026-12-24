package com.pilot.server.mobile.connection;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.pilot.core.runtime.bootstrap.BootstrapPlatform;
import com.pilot.core.runtime.bootstrap.MobileBridgeLayout;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.security.SecurityProperties;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 手机连接桥子进程启动器：负责解析依赖目录与运行时、拼装跨平台命令行、拉起子进程并等待管理地址握手。
 */
@Slf4j
class MobileBridgeLauncher {

    private static final String ADMIN_PREFIX = "PILOT_MOBILE_ADMIN "; // 子进程就绪时输出的管理地址前缀
    private static final long STARTUP_TIMEOUT_SECONDS = 30L; // 等待子进程输出管理地址的超时秒数
    private static final long DIAGNOSTIC_DRAIN_SECONDS = 1L; // 启动失败时等待错误流分类收尾的超时秒数
    private static final Pattern ADMIN_TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9_-]{43}"); // 管理令牌格式

    private final Path dataDir; // 手机连接桥运行数据目录
    private final String configuredLibraries; // 显式配置的连接桥组件目录
    private final String relay; // 自定义中继地址
    private final SecurityProperties security; // 本机安全访问令牌配置

    MobileBridgeLauncher(Path dataDir, String configuredLibraries, String relay, SecurityProperties security) {
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.configuredLibraries = configuredLibraries == null ? "" : configuredLibraries;
        this.relay = relay == null ? "" : relay;
        this.security = Checks.isNotNull(security, "security 不能为空");
    }

    /** 启动连接桥子进程并完成本地管理地址与令牌握手 */
    LaunchedBridge launch(int port, String connectionMode, MobileEnvironment environment) throws Exception {
        if (environment == null || environment.prepared() == null) {
            requirePlatform(HostOs.name(), System.getProperty("os.arch", ""));
        }
        Path libraries = resolveLibraries(environment);
        Files.createDirectories(dataDir);

        List<String> args = buildCommand(port, connectionMode, libraries, environment);
        log.info("手机连接诊断：启动连接桥，系统={} {}，Java {}，连接模式={}，已配置自定义中继={}", System.getProperty("os.name", "unknown"),
            System.getProperty("os.arch", "unknown"), System.getProperty("java.version", "unknown"), connectionMode,
            !relay.isBlank());

        // 令牌只交给子进程的环境变量，不拼到启动命令里。
        ProcessBuilder builder = new ProcessBuilder(args);
        builder.environment().put("PILOT_SECURITY_TOKEN", security.token());
        Process child = startProcess(builder);
        log.info("手机连接诊断：连接桥子进程已启动，PID={}", child.pid());

        // 一边读报错一边等管理地址，避免错误输出塞满管道卡住启动。
        BridgeStartupDiagnostics diagnostics = new BridgeStartupDiagnostics(HostOs.name());
        CompletableFuture<Void> errorsRead = drainStderr(child, diagnostics);
        CompletableFuture<URI> ready = awaitAdminAddress(child);

        try {
            URI address = ready.get(STARTUP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            // 只用子进程报出的端口，管理请求始终发往本机。
            URI admin = new URI("http", null, "127.0.0.1", address.getPort(), "/", null, null);
            return new LaunchedBridge(child, admin, address.getFragment());
        } catch (InterruptedException e) {
            child.destroyForcibly();
            throw e;
        } catch (Exception e) {
            child.destroyForcibly();
            waitDiagnostics(errorsRead);
            throw new IllegalStateException(diagnostics.message(), e);
        }
    }

    /** 校验连接桥上报的本地回环管理地址与片段令牌格式 */
    static URI validateAdmin(String value) {
        URI uri = URI.create(value);
        Checks.isTrue(
            "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()) && uri.getPort() > 0
                && uri.getUserInfo() == null && uri.getQuery() == null && "/".equals(uri.getPath())
                && uri.getFragment() != null && ADMIN_TOKEN_PATTERN.matcher(uri.getFragment()).matches(),
            () -> new IllegalArgumentException("无效的连接组件地址"));
        return uri;
    }

    /** 校验当前宿主机操作系统与架构是否受移动连接桥原生库支持 */
    static void requirePlatform(String os, String arch) {
        Checks.isTrue(BootstrapPlatform.detect(os, arch).mobileSupported(),
            () -> new IllegalStateException("当前连接组件支持 Apple Silicon、Windows x64、Linux x64/ARM64；此系统架构暂不支持"));
    }

    /** 选用准备好的 Java 运行环境，告诉连接桥要访问哪个服务、跟随哪个进程。 */
    private List<String> buildCommand(int port, String connectionMode, Path libraries, MobileEnvironment environment) {
        String executable = BootstrapPlatform.current().executable("java");
        Path javaHome = resolveJavaHome(environment);
        List<String> args = new ArrayList<>(List.of(javaHome.resolve("bin").resolve(executable).toString(),
            "--enable-native-access=ALL-UNNAMED", "-cp", MobileBridgeLayout.classpath(libraries),
            MobileBridgeLayout.MAIN_CLASS, "--pilot-port", Integer.toString(port), "--data-dir", dataDir.toString(),
            "--parent-pid", Long.toString(ProcessHandle.current().pid()), "--name", computerName()));
        if (!relay.isBlank()) {
            args.addAll(List.of("--relay", relay));
        }
        // 用户明确选了直连，就不能又让连接桥通过中继访问。
        if ("direct".equals(connectionMode)) {
            Checks.isTrue(relay.isBlank(),
                () -> new IllegalStateException("direct 模式不能同时配置中继，请清空 pilot.mobile.relay 或选择 auto"));
            args.add("--no-relay");
        }
        return args;
    }

    /** 启动手机连接进程时优先用已准备好的 Java 环境，缺失时沿用服务自身的版本。 */
    private Path resolveJavaHome(MobileEnvironment environment) {
        if (environment != null && environment.prepared() != null && environment.prepared().javaHome() != null) {
            return environment.prepared().javaHome();
        }
        return Path.of(System.getProperty("java.home"));
    }

    /** 先看环境准备结果，缺少时再按指定目录或源码布局找组件。 */
    private Path resolveLibraries(MobileEnvironment environment) {
        if (environment != null && environment.prepared() != null && environment.prepared().libraries() != null) {
            return environment.prepared().libraries();
        }
        if (configuredLibraries.isBlank()) {
            return Checks.isNotNull(SourceLayout.mobileLibraries(SourceLayout.workingDirectory()),
                () -> new IllegalStateException(
                    "未找到手机连接组件，源码运行请先执行 node scripts/mobile.mjs build-bridge；安装版请更新完整安装包"));
        }
        Path path = Path.of(configuredLibraries).toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(path),
            () -> new IllegalStateException("配置的手机连接组件目录不存在，请检查 pilot.mobile.libraries"));
        return path;
    }

    private static Process startProcess(ProcessBuilder builder) {
        try {
            return builder.start();
        } catch (IOException e) {
            throw new IllegalStateException("无法启动手机连接的 Java 子进程，请检查 Java 安装、执行权限或安全软件拦截", e);
        }
    }

    /** 单独读完错误输出，只保留能给用户提示的故障分类。 */
    private static CompletableFuture<Void> drainStderr(Process child, BridgeStartupDiagnostics diagnostics) {
        CompletableFuture<Void> finished = new CompletableFuture<>();
        Thread.startVirtualThread(() -> {
            try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(child.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    diagnostics.accept(line);
                }
            } catch (IOException e) {
                // 管道在退出时可能被关闭；未知错误保留固定提示，不输出原始异常
            } finally {
                finished.complete(null);
            }
        });
        return finished;
    }

    private static CompletableFuture<URI> awaitAdminAddress(Process child) {
        CompletableFuture<URI> ready = new CompletableFuture<>();
        Thread.startVirtualThread(() -> readAdminAddress(child, ready));
        return ready;
    }

    /** 子进程退出前还没发出管理地址时，直接告知启动失败。 */
    private static void readAdminAddress(Process child, CompletableFuture<URI> ready) {
        try (BufferedReader reader =
            new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
            scanAdminAddressLines(reader, ready);
            ready.completeExceptionally(new IllegalStateException("连接组件已退出，请检查安装包是否支持当前系统"));
        } catch (Exception e) {
            ready.completeExceptionally(e);
        }
    }

    /** 子进程启动时还会打印普通日志，只有约定前缀的那一行才提供管理地址。 */
    private static void scanAdminAddressLines(BufferedReader reader, CompletableFuture<URI> ready) throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith(ADMIN_PREFIX)) ready.complete(validateAdmin(line.substring(ADMIN_PREFIX.length())));
        }
    }

    /** 子进程结束时最后几行错误可能还没读完，稍等片刻再选提示。 */
    private static void waitDiagnostics(CompletableFuture<Void> errorsRead) {
        try {
            errorsRead.get(DIAGNOSTIC_DRAIN_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // 不能让错误诊断阻止退出，最多等待一秒读取已分类的故障
        }
    }

    private static String computerName() {
        String value = System.getenv("COMPUTERNAME");
        if (value == null || value.isBlank()) {
            value = System.getenv("HOSTNAME");
        }
        return value == null || value.isBlank() ? "我的电脑" : value.substring(0, Math.min(80, value.length()));
    }

    /** 已完成握手的连接桥子进程句柄与管理端点 */
    @Getter
    static class LaunchedBridge {

        private final Process process; // 连接桥子进程句柄
        private final URI admin; // 本地管理 HTTP 基地址
        private final String token; // 单次会话管理访问令牌

        LaunchedBridge(Process process, URI admin, String token) {
            this.process = process;
            this.admin = admin;
            this.token = token;
        }
    }
}
