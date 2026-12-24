package com.pilot.core.runtime.bootstrap;

import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.Sha256;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 源码启动器与后台服务共用的环境准备入口
 * <p>
 * 负责探测/准备 Node 22+、校验手机连接桥原生环境、编排前后端构建与服务启动；
 * 作为 JEP 458 多文件源码直启入口，须保持零外部依赖，仅使用 JDK 与 pilot-core 源码树。
 */
public class SourceEnvironment {

    private static final String PLEXUS_LAUNCHER_CLASS =
            "org.codehaus.plexus.classworlds.launcher.Launcher"; // Maven Classworlds 启动主类
    private static final Pattern OS_ARCH_PATTERN = Pattern.compile("os\\.arch\\s*=\\s*(\\S+)"); // JVM os.arch 属性提取
    private static final Pattern JAVA_SPEC_VERSION_PATTERN =
            Pattern.compile("java\\.specification\\.version\\s*=\\s*(2[5-9]|[3-9][0-9])\\s"); // Java 25+ 规范版本匹配
    private static final Pattern NODE_RUNTIME_PATTERN =
            Pattern.compile("(?m)^PILOT_NODE_RUNTIME (\\d+)\\.(\\d+)\\.\\d+ (\\S+)\\s*$"); // Node 版本与架构探测输出匹配

    private static final Duration BRIDGE_CHECK_TIMEOUT = Duration.ofSeconds(45); // 试跑手机连接桥探测本机库超时
    private static final Duration VC_RUNTIME_INSTALL_TIMEOUT = Duration.ofMinutes(8); // Windows 静默安装 VC++ 运行库超时
    private static final Duration VERSION_PROBE_TIMEOUT = Duration.ofSeconds(8); // 版本号探测等短命令超时
    private static final Duration SYSCTL_TIMEOUT = Duration.ofSeconds(5); // macOS Apple Silicon 宿主探测超时
    private static final Duration PREPARE_LOCK_WAIT = Duration.ofMinutes(20); // 环境准备锁等待上限
    private static final Duration BUILD_LOCK_WAIT = Duration.ofMinutes(35); // 项目构建锁等待上限
    private static final Duration FRONTEND_DEPS_TIMEOUT = Duration.ofMinutes(15); // 前端依赖检查/安装超时
    private static final Duration BUILD_TIMEOUT = Duration.ofMinutes(30); // Maven 构建超时
    private static final Duration SERVER_RUN_LIMIT = Duration.ofDays(365); // 常驻服务端进程的占位超时上限

    private final Path root; // 项目根目录
    private final Path cache; // 启动引导私有缓存目录
    private final BootstrapPlatform platform; // 当前 JVM 平台标识
    private final BootstrapPlatform bridgePlatform; // 手机连接桥目标兼容平台
    private final RuntimeAssets assets; // 私有运行时下载与安装器
    private final Consumer<String> progress; // 进度输出回调
    private final Map<String, String> environment; // 已补齐依赖缓存路径的环境变量
    private final boolean offline; // 是否处于离线模式

    /**
     * 手机连接桥原生环境准备结果
     */
    public record Mobile(Path libraries, Path javaHome, boolean ready, String message) {
    }

    /**
     * 子进程执行结果对外快照
     */
    public record Execution(int code, String output) {
    }

    public SourceEnvironment(Path root, Path cache, boolean network, Consumer<String> progress) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        this.cache = cache.toAbsolutePath().normalize();
        this.platform = BootstrapPlatform.current();
        this.bridgePlatform = platform.bridgeCandidate(appleSiliconHost());
        this.progress = progress;
        this.offline = !network;
        this.environment = DependencyCaches.environment(this.root, System.getenv());
        this.assets = new RuntimeAssets(this.cache, RuntimeAssets.manifest(this.root), network, progress);
    }

    /**
     * JEP 458 源码直启主入口：支持 launch / prepare / build 三种模式
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 2 || !List.of("launch", "prepare", "build").contains(args[0])) {
            throw new IllegalArgumentException("用法：SourceEnvironment.java launch|prepare|build 项目根目录 [后台参数]");
        }
        Path root = Path.of(args[1]).toAbsolutePath().normalize();
        Path cache = cache(root);
        boolean network = !RuntimeEnvironment.offline();
        SourceEnvironment bootstrap =
                new SourceEnvironment(root, cache, network, message -> System.out.println("Pilot: " + message));

        // 1. 在准备锁保护下确保可用的 Node 22+ 运行时
        Path node;
        try (BootstrapLock lock = bootstrap.lock()) {
            node = bootstrap.ensureNode();
        }
        if ("prepare".equals(args[0])) {
            return;
        }

        // 2. 构建并按需拉起服务端进程
        bootstrap.launch(node, Arrays.copyOfRange(args, 2, args.length), "launch".equals(args[0]));
    }

    /**
     * 解析启动引导私有缓存目录（优先使用 PILOT_BOOTSTRAP_DIR，否则落于数据目录下的 bootstrap）
     */
    public static Path cache(Path root) {
        String configured = System.getenv(RuntimeEnvironment.BOOTSTRAP_DIR);
        String data = System.getenv("PILOT_DATA_DIR");
        Path base = data == null || data.isBlank() ? root.resolve(".pilot") : Path.of(data);
        return configured == null || configured.isBlank()
                ? base.resolve("bootstrap")
                : Path.of(configured).toAbsolutePath().normalize();
    }

    /**
     * 在准备锁保护下检查并按需补齐手机连接桥的原生运行环境
     */
    public Mobile prepareMobile(Path libraries) throws Exception {
        try (BootstrapLock lock = lock()) {
            return prepareMobileUnlocked(libraries);
        }
    }

    public static void run(List<String> command, Path directory, Map<String, String> env, Duration timeout)
            throws Exception {
        BootstrapProcess.run(command, directory, env, timeout);
    }

    public static Execution execute(List<String> command, Path directory, Map<String, String> env, Duration timeout,
                                    boolean inherit) throws Exception {
        BootstrapProcess.Execution result = BootstrapProcess.execute(command, directory, env, timeout, inherit);
        return new Execution(result.code(), result.output());
    }

    // 持锁检查手机连接桥依赖和原生自检，Windows 缺运行库时自动引导修复
    private Mobile prepareMobileUnlocked(Path configured) throws Exception {
        Path libraries = configured != null
                ? configured.toAbsolutePath().normalize()
                : MobileBridgeLayout.libraries(root);
        if (!Files.isRegularFile(libraries.resolve("bridge.jar"))) {
            return mobileResult(new Mobile(libraries, null, false,
                    "手机连接组件尚未打包，请单独构建组件或使用完整安装包；电脑功能可正常使用"));
        }
        if (!bridgePlatform.mobileSupported()) {
            return mobileResult(new Mobile(null, null, false,
                    "当前架构暂没有可用的手机连接原生库，电脑上的其他功能仍可使用：" + platform.key()));
        }

        // 1. 优先用当前或兼容架构的 Java 25 试跑连接桥自检
        Path javaHome = bridgePlatform.equals(platform) ? currentJavaHome() : managedBridgeJava();
        progress.accept("正在验证手机连接原生库与二维码能力");
        int probe = probe(javaHome, libraries);
        if (probe == 0) {
            return mobileResult(new Mobile(libraries, javaHome, true, "手机连接环境已就绪"));
        }

        // 2. Windows 探测失败时先切换私有 Temurin（通常自带 VC 运行库），返回码 12 再引导补齐 VC++ 运行库
        if (platform.windows()) {
            javaHome = managedBridgeJava();
            probe = probeWindowsBridge(javaHome, libraries);
        }
        if (probe != 0) {
            return mobileResult(new Mobile(libraries, javaHome, false,
                    "手机连接原生能力验证未通过，请查看环境检查状态；代码 " + probe));
        }
        return mobileResult(new Mobile(libraries, javaHome, true, "手机连接环境已就绪"));
    }

    // Windows 复测：退出码 12 表示缺 VC++ 运行库，拉起安装脚本后再复测一次
    private int probeWindowsBridge(Path javaHome, Path libraries) throws Exception {
        int probe = probe(javaHome, libraries);
        if (probe != 12) return probe;
        progress.accept("正在补齐微软 VC++ 运行库，系统可能请求管理员授权");
        installWindowsRuntime();
        return probe(javaHome, libraries);
    }

    private Mobile mobileResult(Mobile result) {
        progress.accept(result.message());
        return result;
    }

    private int probe(Path home, Path libraries) throws Exception {
        return BootstrapProcess.execute(
                List.of(java(home), "--enable-native-access=ALL-UNNAMED", "-cp",
                        MobileBridgeLayout.classpath(libraries), MobileBridgeLayout.MAIN_CLASS, "--check-runtime"),
                root, childEnvironment(home, null), BRIDGE_CHECK_TIMEOUT, false).code();
    }

    // 下载并静默安装微软 VC++ 运行库（0/3010/1638 均视为已就绪或无需重复安装）
    private void installWindowsRuntime() throws Exception {
        // 1. 取出已验哈希的 vc_redist.x64.exe 和随包 PowerShell 安装脚本落到缓存目录
        Path archive = assets.download(assets.asset("vcredist"));
        Path installer = cache.resolve("vc_redist.x64.exe");
        Files.copy(archive, installer, StandardCopyOption.REPLACE_EXISTING);

        Path script = cache.resolve("install-vcredist.ps1");
        try (InputStream input = SourceEnvironment.class.getResourceAsStream("/bootstrap/install-vcredist.ps1")) {
            if (input != null) {
                Files.copy(input, script, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.copy(root.resolve("pilot-core/src/main/resources/bootstrap/install-vcredist.ps1"),
                        script, StandardCopyOption.REPLACE_EXISTING);
            }
        }

        // 2. 调 PowerShell 提权安装；3010 表示需重启但库已就位，1638 表示系统已有更新版本
        BootstrapProcess.Execution result = BootstrapProcess.execute(
                List.of("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                        "-File", script.toString(), "-Installer", installer.toString()),
                root, environment, VC_RUNTIME_INSTALL_TIMEOUT, true);
        if (!List.of(0, 3010, 1638).contains(result.code())) {
            throw new IOException("VC++ 自动安装未完成，可能需要管理员授权；手机连接暂不可用，其他功能可继续使用");
        }
    }

    // 准备与连接桥目标架构匹配的私有 JDK 25；若本地缓存验跑不通过则强制重装一次
    private Path managedBridgeJava() throws Exception {
        RuntimeAssets.Asset asset = assets.asset("jdk25." + bridgePlatform.key());
        boolean cached = Files.exists(cache.resolve(asset.home()).resolve(".pilot-verified"));
        Path home = javaHome(assets.install(asset));
        if (!usableBridgeJava(home) && cached) {
            home = javaHome(assets.install(asset, true));
        }
        if (!usableBridgeJava(home)) {
            throw new IOException("私有 Java 25 无法在当前系统运行，请检查系统版本与架构");
        }
        return home;
    }

    // 实跑 java -XshowSettings:properties 核实版本号 >= 25 且架构精确匹配 bridgePlatform
    private boolean usableBridgeJava(Path home) {
        if (!Files.isRegularFile(home.resolve("bin").resolve(platform.executable("javac")))) {
            return false;
        }
        try {
            // 光看目录名不够，必须真起进程查 os.arch 与规范版本，防损坏解压或架构错配
            BootstrapProcess.Execution result = BootstrapProcess.execute(
                    List.of(java(home), "-XshowSettings:properties", "-version"),
                    root, environment, VERSION_PROBE_TIMEOUT, false);
            Matcher arch = OS_ARCH_PATTERN.matcher(result.output());
            return result.code() == 0
                    && JAVA_SPEC_VERSION_PATTERN.matcher(result.output()).find()
                    && arch.find()
                    && BootstrapPlatform.detect(platform.os(), arch.group(1)).arch().equals(bridgePlatform.arch());
        } catch (Exception e) {
            return false;
        }
    }

    // 检测当前 x64 macOS 进程是否实际跑在 Apple Silicon Rosetta 翻译层下
    private boolean appleSiliconHost() {
        if (!"mac".equals(platform.os()) || !"x64".equals(platform.arch())) {
            return false;
        }
        try {
            BootstrapProcess.Execution result = BootstrapProcess.execute(
                    List.of("/usr/sbin/sysctl", "-n", "hw.optional.arm64"),
                    root, System.getenv(), SYSCTL_TIMEOUT, false);
            return result.code() == 0 && "1".equals(result.output().trim());
        } catch (Exception e) {
            return false;
        }
    }

    // 优先复用系统 PATH 中达标的 Node 22.13+，找不到再自动安装项目私有 Node
    private Path ensureNode() throws Exception {
        // 1. 优先复用系统 PATH 中已满足版本与架构要求的 Node
        for (Path candidate : pathExecutables(platform.executable("node"))) {
            if (usableNode(candidate)) {
                return candidate;
            }
        }

        // 2. 系统无可用 Node 时自动安装或修复项目私有 Node 运行时
        RuntimeAssets.Asset asset = assets.asset("node." + platform.key());
        boolean cached = Files.exists(cache.resolve(asset.home()).resolve(".pilot-verified"));
        Path executable = nodeExecutable(assets.install(asset));
        if (!usableNode(executable) && cached) {
            executable = nodeExecutable(assets.install(asset, true));
        }
        if (!usableNode(executable)) {
            throw new IOException("已下载的 Node 无法运行，请检查系统版本、架构及 Linux glibc 兼容性");
        }
        return executable;
    }

    private Path nodeExecutable(Path home) {
        return platform.windows() ? home.resolve("node.exe") : home.resolve("bin/node");
    }

    // 实跑 node 与配套 npm --version，确认版本、架构和 npm 链条全都完好可用
    private boolean usableNode(Path node) {
        try {
            Path npm = npmCli(node);
            if (npm == null) {
                return false;
            }
            // 先查 Node 自身版本与架构，再连带验证 npm-cli.js 能正常跑起来，防阉割版 Node
            BootstrapProcess.Execution result = BootstrapProcess.execute(
                    List.of(node.toString(), "-p", "'PILOT_NODE_RUNTIME '+process.versions.node+' '+process.arch"),
                    root, environment, VERSION_PROBE_TIMEOUT, false);
            return result.code() == 0
                    && nodeVersionMatches(result.output(), platform)
                    && BootstrapProcess.execute(
                            List.of(node.toString(), npm.toString(), "--version"),
                            root, environment, VERSION_PROBE_TIMEOUT, false).code() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 校验 Node 探测输出是否满足前端最低版本要求（>= 22.13）且架构与当前平台一致
     */
    static boolean nodeVersionMatches(String output, BootstrapPlatform platform) {
        Matcher match = NODE_RUNTIME_PATTERN.matcher(output);
        if (!match.find()) {
            return false;
        }
        int major = Integer.parseInt(match.group(1));
        int minor = Integer.parseInt(match.group(2));
        return (major > 22 || (major == 22 && minor >= 13))
                && BootstrapPlatform.detect(platform.os(), match.group(3)).arch().equals(platform.arch());
    }

    // 定位与当前 node 二进制配套的 npm-cli.js（优先解析同目录软链指向的真实脚本）
    private static Path npmCli(Path node) {
        List<Path> candidates = new ArrayList<>(List.of(
                node.getParent().resolve("node_modules/npm/bin/npm-cli.js"),
                node.getParent().resolve("../lib/node_modules/npm/bin/npm-cli.js").normalize(),
                Path.of("/usr/share/nodejs/npm/bin/npm-cli.js")));
        prependResolvedNpmCli(candidates, node.getParent().resolve("npm"));
        return candidates.stream().filter(Files::isRegularFile).findFirst().orElse(null);
    }

    private static void prependResolvedNpmCli(List<Path> candidates, Path sibling) {
        if (!Files.exists(sibling)) return;
        try {
            Path resolved = sibling.toRealPath();
            if ("npm-cli.js".equals(resolved.getFileName().toString())) candidates.addFirst(resolved);
        } catch (IOException e) {
            // 不完整的系统 Node 会退回自带 npm 的私有运行时
        }
    }

    private List<Path> pathExecutables(String executable) {
        var directories = ExecutablePath.directories(ExecutablePath.inherited(environment));
        return ExecutablePath.executableCandidates(directories, executable, platform.windows())
                .filter(Files::isRegularFile)
                .toList();
    }

    // 在项目级构建锁下执行前后端构建，launch 模式下构建完顺势拉起服务端 jar
    private void launch(Path node, String[] args, boolean startServer) throws Exception {
        Map<String, String> env = childEnvironment(currentJavaHome(), node);
        env.put(RuntimeEnvironment.BOOTSTRAP_NODE, node.toString());

        // 1. 按项目隔离构建锁，依次完成前端依赖检查与 Maven 打包
        try (BootstrapLock lock = BootstrapLock.acquire(cache.resolve("build-" + projectKey() + ".lock"),
                BUILD_LOCK_WAIT)) {
            build(node, env);
        }
        if (!startServer) {
            return;
        }

        // 2. 启动编译产出的 Spring Boot 服务 jar
        List<String> server = new ArrayList<>(List.of(
                java(currentJavaHome()),
                "--enable-native-access=ALL-UNNAMED",
                "-jar",
                root.resolve("pilot-server/target/pilot-server-0.0.1-SNAPSHOT.jar").toString()));
        server.addAll(List.of(args));
        BootstrapProcess.run(server, root, env, SERVER_RUN_LIMIT);
    }

    // 先核对安装前端依赖，再用项目私有 Maven Classworlds 启动器构建 pilot-server
    private void build(Path node, Map<String, String> env) throws Exception {
        Path npm = npmCli(node);
        if (npm == null) {
            throw new IOException("Node 安装缺少 npm，请重新准备运行环境");
        }

        // 1. 检查并按需安装前端依赖
        BootstrapProcess.run(
                List.of(node.toString(), root.resolve("tools/ask-frontend-deps.mjs").toString(), npm.toString()),
                root, env, FRONTEND_DEPS_TIMEOUT);

        // 2. 使用私有 Maven 的 Classworlds 启动器执行 pilot-server 模块构建
        Path maven = assets.install(assets.asset("maven"));
        Path boot;
        try (var jars = Files.list(maven.resolve("boot"))) {
            boot = jars.filter(path -> path.getFileName().toString().startsWith("plexus-classworlds-"))
                    .findFirst()
                    .orElseThrow(() -> new IOException("Maven 安装包缺少启动组件"));
        }
        List<String> build = new ArrayList<>(List.of(
                java(currentJavaHome()),
                "--enable-native-access=ALL-UNNAMED",
                "-Dmaven.home=" + maven,
                "-Dmaven.conf=" + maven.resolve("conf"),
                "-Dmaven.repo.local=" + env.get("PILOT_MAVEN_REPOSITORY"),
                "-Dclassworlds.conf=" + maven.resolve("bin/m2.conf"),
                "-Dmaven.multiModuleProjectDirectory=" + root,
                "-classpath", boot.toString(), PLEXUS_LAUNCHER_CLASS,
                "-B", "-ntp", "-pl", "pilot-server", "-am", "install"));
        if (offline) {
            build.add("-o");
        }
        BootstrapProcess.run(build, root, env, BUILD_TIMEOUT);
    }

    // 拼装子进程环境变量：把私有 Node/Java 置顶进 PATH，离线模式顺手关掉所有联网拉取开关
    private Map<String, String> childEnvironment(Path javaHome, Path node) {
        Map<String, String> env = new HashMap<>(environment);
        String key = ExecutablePath.key(env);
        String prefix = javaHome.resolve("bin") + File.pathSeparator;
        if (node != null) {
            prefix = node.getParent() + File.pathSeparator + prefix;
        }
        env.put(key, prefix + env.getOrDefault(key, ""));
        env.put("JAVA_HOME", javaHome.toString());
        env.put(RuntimeEnvironment.BOOTSTRAP_DIR, cache.toString());

        // 离线启动时把 npm、桌面、浏览器、本地搜索等联网制备全关死，但保留手机桥复用本地缓存的机会
        if (!offline) return env;
        env.put("NPM_CONFIG_OFFLINE", "true");
        env.put("PILOT_RUNTIME_PROVISION", "false");
        env.put("PILOT_DESKTOP_PROVISION", "false");
        env.put("PILOT_BROWSER_PROVISION", "false");
        env.put("PILOT_BROWSER_DOWNLOAD_CHROMIUM", "false");
        env.put("PILOT_WEB_SEARCH_LOCAL", "false");
        env.putIfAbsent("PILOT_MOBILE_PROVISION", "true");
        return env;
    }

    private BootstrapLock lock() throws Exception {
        progress.accept("正在检查本机依赖；若已有启动进程正在准备，将复用其结果");
        return BootstrapLock.acquire(cache.resolve("prepare.lock"), PREPARE_LOCK_WAIT);
    }

    private String projectKey() throws Exception {
        return Sha256.hex(root.toRealPath().toString()).substring(0, 16);
    }

    private String java(Path home) {
        return home.resolve("bin").resolve(platform.executable("java")).toString();
    }

    private static Path currentJavaHome() {
        return Path.of(System.getProperty("java.home"));
    }

    private static Path javaHome(Path extracted) {
        Path macHome = extracted.resolve("Contents/Home");
        return Files.isDirectory(macHome) ? macHome : extracted;
    }
}
