package com.pilot.server.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.runtime.bootstrap.BootstrapPlatform;
import com.pilot.core.runtime.bootstrap.RuntimeAssets;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.runtime.bootstrap.SourceEnvironment;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 内置运行时探测与安装器：负责跨平台定位、下载、解压与校验私有 Python 3.12 及 Node.js。
 */
@Slf4j
class BundledRuntimeInstaller {

    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(5); // 单次归档下载超时
    private static final Duration EXTRACT_TIMEOUT = Duration.ofMinutes(2); // 归档解压超时
    private static final String PYTHON_RELEASE = "20261026"; // python-build-standalone 发布批次
    private static final String PYTHON_VERSION = "3.12.16"; // 内置 Python 版本号

    private final boolean provision; // 是否允许联网拉取缺失运行时

    BundledRuntimeInstaller(boolean provision) {
        this.provision = provision;
    }

    /** 收集当前本机可用的内置二进制目录列表（按启动器 Node、内置 Python、内置/受管 Node 顺序） */
    List<String> collectBundledBins(Path runtimeRoot) {
        List<String> bins = new ArrayList<>();
        Path bootstrap = bootstrapNode();
        addParentDir(bins, bootstrap);
        addParentDir(bins, findBin(runtimeRoot.resolve("python"), "python3", "python.exe"));

        Path node = findBin(runtimeRoot.resolve("node"), "node", "node.exe");
        if (node == null && bootstrap == null) {
            node = managedNode(false);
        }
        addParentDir(bins, node);
        return bins;
    }

    /** 定位已就绪的本地私有 Node 可执行文件（不触发网络下载） */
    Path localNodeExecutable(Path runtimeRoot) {
        Path bootstrap = bootstrapNode();
        if (bootstrap != null) {
            return bootstrap;
        }
        Path bundled = findBin(runtimeRoot.resolve("node"), "node", "node.exe");
        if (bundled != null) {
            return bundled;
        }
        return managedNode(false);
    }

    /** 从源码启动器共享校验缓存获取或按需安装受管 Node.js */
    Path managedNode(boolean allowDownload) {
        Path current = SourceLayout.workingDirectory();
        Path source = SourceLayout.serverRoot(current);
        Path root = source == null ? current : source;
        try {
            Path cache = SourceEnvironment.cache(root);
            RuntimeAssets assets = new RuntimeAssets(cache, RuntimeAssets.manifest(root), !RuntimeEnvironment.offline(),
                message -> log.info("{}", message));
            // 按当前系统和架构选择安装包，不能混用另一台机器留下的运行环境。
            BootstrapPlatform platform = BootstrapPlatform.current();
            var asset = assets.asset("node." + platform.key());
            Path installed = cache.resolve(asset.home());
            // 仅检查本机时也要求缓存通过校验，目录存在不代表安装完成。
            if (allowDownload && provision) {
                installed = assets.install(asset);
            } else if (!RuntimeAssets.verified(installed, asset)) {
                return null;
            }
            return nodeExecutable(installed, platform);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            if (allowDownload && provision) {
                log.warn("未能准备内置 Node.js，将使用系统环境：{}", e.getMessage());
            }
            return null;
        }
    }

    /** 确保目标目录下存在内置 Python；缺失时依次尝试镜像源与官方源下载解压 */
    void ensurePython(Path dest) {
        ensureArchive(dest, pythonArchive(), "python3", "python.exe");
    }

    /** 在指定运行时根目录下查找 Unix 或 Windows 命名的可执行文件（兼容 bin/ 与扁平布局） */
    static Path findBin(Path root, String unixName, String windowsName) {
        if (root == null || Files.notExists(root)) {
            return null;
        }
        // 有的压缩包把程序放在 bin 里，有的直接放在顶层，两种布局都找。
        for (String name : List.of(unixName, windowsName)) {
            Path nested = root.resolve("bin").resolve(name);
            if (Files.isRegularFile(nested)) {
                return nested;
            }
            Path flat = root.resolve(name);
            if (Files.isRegularFile(flat)) {
                return flat;
            }
        }
        return null;
    }

    /** 构造 tar 解压命令，优先使用相对路径规避 Windows 盘符冒号被 tar 误判为远程主机 */
    static List<String> tarExtractCommand(Path parent, Path tar, Path unpack) {
        String archiveArg = tar.startsWith(parent) ? parent.relativize(tar).toString() : tar.getFileName().toString();
        String unpackArg =
            unpack.startsWith(parent) ? parent.relativize(unpack).toString() : unpack.getFileName().toString();
        return List.of("tar", "-xf", archiveArg, "-C", unpackArg);
    }

    /** 本地已有程序就直接用，缺少时先在临时目录确认能解出要找的程序。 */
    private void ensureArchive(Path dest, Archive archive, String unixName, String windowsName) {
        if (findBin(dest, unixName, windowsName) != null) {
            return;
        }
        log.info("第一次使用，正在下载 {} 到 {}", archive.getName(), dest);
        Path parent = dest.getParent();
        try {
            Files.createDirectories(parent);
        } catch (IOException e) {
            log.warn("创建运行目录失败：{}", e.toString());
            return;
        }

        // 按镜像优先顺序尝试下载归档
        Path tar = parent.resolve(dest.getFileName() + ".download");
        if (!downloadArchive(parent, tar, archive)) {
            log.warn("没能下载 {}。技能脚本会退回系统里的 {}。", archive.getName(), unixName);
            return;
        }

        // 解压到隔离目录后再整树原子迁入目标位置
        Path unpack = parent.resolve(dest.getFileName() + "-unpack");
        FileTrees.deleteBestEffort(unpack);
        try {
            Files.createDirectories(unpack);
        } catch (IOException e) {
            log.warn("解压目录创建失败：{}", e.toString());
            return;
        }
        List<String> extractCmd = tarExtractCommand(parent, tar, unpack);
        if (runCommand(parent, EXTRACT_TIMEOUT, extractCmd.toArray(String[]::new)) != 0) {
            log.warn("解压 {} 失败", archive.getName());
            return;
        }

        Path extracted = findTree(unpack, unixName, windowsName);
        if (extracted == null) {
            log.warn("压缩包里没有 {}：{}", unixName, unpack);
            return;
        }
        FileTrees.deleteBestEffort(dest);
        try {
            Files.move(extracted, dest);
        } catch (IOException e) {
            log.warn("放好 {} 失败：{}", archive.getName(), e.toString());
            return;
        }

        FileTrees.deleteBestEffort(unpack);
        try {
            Files.deleteIfExists(tar);
        } catch (IOException ignored) {
            // 残留临时压缩包不影响运行时正常使用
        }
        linkPython(dest);
    }

    /** 当前地址下载失败后还可以试下一个，命令成功也得有文件留下来。 */
    private boolean downloadArchive(Path parent, Path tar, Archive archive) {
        for (String url : archive.getUrls()) {
            if (runCommand(parent, DOWNLOAD_TIMEOUT, "curl", "-fL", "--retry", "2", "--max-time", "180", "-o",
                tar.toString(), url) == 0 && Files.isRegularFile(tar)) {
                return true;
            }
            log.info("下载失败，换下一个地址：{}", url);
        }
        return false;
    }

    /** 启动脚本可能已经选好 Node，目录或失效路径不能当成程序。 */
    private static Path bootstrapNode() {
        String value = System.getenv(RuntimeEnvironment.BOOTSTRAP_NODE);
        if (value == null || value.isBlank()) {
            return null;
        }
        Path candidate = Path.of(value);
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    /** Windows 和其他系统的安装目录结构不同，校验后还得找到入口文件。 */
    private static Path nodeExecutable(Path installed, BootstrapPlatform platform) {
        Path node = platform.windows() ? installed.resolve("node.exe") : installed.resolve("bin/node");
        if (Files.isRegularFile(node)) {
            return node;
        }
        log.warn("已校验的 Node.js 安装目录缺少可执行文件：{}", installed);
        return null;
    }

    private static void addParentDir(List<String> bins, Path executable) {
        if (executable != null && executable.getParent() != null) {
            bins.add(executable.getParent().toString());
        }
    }

    /** 有的归档解压后多包了一层版本目录，没在顶层找到时再往下看一层。 */
    private static Path findTree(Path unpack, String unixName, String windowsName) {
        if (findBin(unpack, unixName, windowsName) != null) return unpack;
        List<Path> entries;
        try (Stream<Path> children = Files.list(unpack)) {
            entries = children.toList();
        } catch (IOException e) {
            return null;
        }
        for (Path child : entries) {
            if (Files.isDirectory(child) && findBin(child, unixName, windowsName) != null) return child;
        }
        return null;
    }

    /** 兼容仍在调用 python 的脚本，已有同名程序就不覆盖。 */
    private static void linkPython(Path dest) {
        if (HostOs.isWindows()) return;
        Path python3 = dest.resolve("bin").resolve("python3");
        Path python = dest.resolve("bin").resolve("python");
        if (!Files.isRegularFile(python3) || !Files.notExists(python)) return;
        try {
            Files.createSymbolicLink(python, Path.of("python3"));
        } catch (IOException ignored) {
            // 缺少 python 软链时，python3 仍可直接调用
        }
    }

    /** 镜像地址把版本号里的加号编码，保留原始发布地址供下载失败时重试。 */
    private static Archive pythonArchive() {
        String triple = pythonTriple();
        String file = "cpython-" + PYTHON_VERSION + "+" + PYTHON_RELEASE + "-" + triple + "-install_only.tar.gz";
        String encoded = file.replace("+", "%2B");
        String mirror = "https://registry.npmmirror.com/-/binary/python-build-standalone/" + PYTHON_RELEASE + "/" + encoded;
        String origin =
            "https://github.com/astral-sh/python-build-standalone/releases/download/" + PYTHON_RELEASE + "/" + file;
        return new Archive("Python " + PYTHON_VERSION, List.of(mirror, origin));
    }

    /** 同一系统会提供不同处理器的包，按操作系统和处理器一起选。 */
    private static String pythonTriple() {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean arm = arch.contains("aarch64") || arch.contains("arm64");
        if (HostOs.isWindows()) {
            return arm ? "aarch64-pc-windows-msvc" : "x86_64-pc-windows-msvc";
        }
        if (HostOs.isMac()) {
            return arm ? "aarch64-apple-darwin" : "x86_64-apple-darwin";
        }
        return arm ? "aarch64-unknown-linux-gnu" : "x86_64-unknown-linux-gnu";
    }

    /** 下载或解压超时按失败交给上层处理，中断信号还要传回调用方。 */
    private static int runCommand(Path directory, Duration timeout, String... command) {
        try {
            return ProcessSupport.runDiscarded(new ProcessBuilder(command).directory(directory.toFile()), timeout);
        } catch (IOException | TimeoutException e) {
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    @Getter
    private static class Archive {

        private final String name; // 运行时展示名称
        private final List<String> urls; // 按优先级排列的候选下载地址

        private Archive(String name, List<String> urls) {
            this.name = name;
            this.urls = urls;
        }
    }
}
