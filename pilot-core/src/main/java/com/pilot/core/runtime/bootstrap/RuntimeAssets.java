package com.pilot.core.runtime.bootstrap;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 私有运行时安装包下载、校验、解压与原子发布管理器
 * <p>
 * 所有产物均写入项目私有缓存目录，经 SHA-256 校验通过后原子发布，绝不修改系统全局工具链；
 * 供 JEP 458 源码直启编译，须保持零外部依赖，仅使用 JDK 与 pilot-core 基础工具。
 */
public class RuntimeAssets {

    private static final Pattern SHA256_PATTERN = Pattern.compile("[a-f0-9]{64}"); // 固定 64 位小写 SHA-256 格式
    private static final Pattern HOME_NAME_PATTERN = Pattern.compile("[A-Za-z0-9._-]+"); // 安装目录名白名单字符集
    private static final Pattern WINDOWS_DRIVE_PATTERN = Pattern.compile("^[A-Za-z]:.*"); // Windows 盘符路径前缀

    private static final long MAX_DOWNLOAD = 512L * 1024 * 1024; // 单包下载体积上限（512 MiB）
    private static final long MAX_UNPACKED = 2L * 1024 * 1024 * 1024; // 单包解压后总字节上限（2 GiB）
    private static final long MIN_FREE_SPACE = 1024L * 1024 * 1024; // 下载前要求的缓存盘最低可用空间（1 GiB）
    private static final int MAX_ZIP_ENTRIES = 100_000; // zip 条目数上限，防压缩炸弹
    private static final int STREAM_BUFFER_BYTES = 64 * 1024; // 流式读写缓冲区大小
    private static final URI NODE_DISTRIBUTION = URI.create("https://nodejs.org/dist/"); // Node 官方分发基址
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(5); // 下载单个运行时压缩包的默认超时
    private static final Duration INSTALL_LOCK_WAIT = Duration.ofMinutes(15); // 同组件并发安装锁等待上限
    private static final Duration ARCHIVE_LIST_TIMEOUT = Duration.ofSeconds(30); // 校验 tar 条目列表的超时
    private static final Duration ARCHIVE_EXTRACT_TIMEOUT = Duration.ofMinutes(3); // 解压 tar 压缩包的超时

    private final Path root; // 私有缓存根目录
    private final Properties manifest; // 运行时清单配置
    private final boolean network; // 是否允许联网下载
    private final Consumer<String> progress; // 进度消息回调
    private final HttpClient http; // 可选自定义 HTTP 客户端（测试注入用）
    private final Duration downloadTimeout; // 单次下载超时上限
    private final boolean localTests; // 是否允许本机回环 HTTP 地址（仅测试使用）

    /**
     * 清单中声明的单个固定版本运行时资产
     */
    public record Asset(String name, URI uri, String sha256, String home, URI fallback) {
        public Asset(String name, URI uri, String sha256, String home) {
            this(name, uri, sha256, home, null);
        }

        public Asset {
            if (sha256 == null || home == null
                    || !SHA256_PATTERN.matcher(sha256).matches()
                    || !HOME_NAME_PATTERN.matcher(home).matches()) {
                throw new IllegalArgumentException("运行环境清单无效");
            }
        }
    }

    public RuntimeAssets(Path root, Properties manifest, boolean network, Consumer<String> progress) {
        this(root, manifest, network, progress, null, DOWNLOAD_TIMEOUT, false);
    }

    RuntimeAssets(Path root, Properties manifest, boolean network, Consumer<String> progress, HttpClient http,
                  Duration timeout, boolean localTests) {
        this.root = root.toAbsolutePath().normalize();
        this.manifest = manifest;
        this.network = network;
        this.progress = progress;
        this.http = http;
        this.downloadTimeout = timeout;
        this.localTests = localTests;
    }

    /**
     * 读取运行时资产清单；打包态优先从类路径资源读取，JEP 458 源码直启态回退读取源码树文件
     */
    public static Properties manifest(Path project) throws IOException {
        Properties value = new Properties();
        try (InputStream embedded = RuntimeAssets.class.getResourceAsStream("/bootstrap/runtime.properties")) {
            if (embedded != null) {
                value.load(embedded);
                return value;
            }
        }
        Path sourceManifest = project.resolve("pilot-core/src/main/resources/bootstrap/runtime.properties");
        try (InputStream file = Files.newInputStream(sourceManifest)) {
            value.load(file);
        }
        return value;
    }

    /**
     * 按资产键（如 node.windows.x64、maven）解析下载地址、哈希、目标目录与备用镜像地址
     */
    public Asset asset(String name) {
        String url = manifest.getProperty(name + ".url");
        if (url == null) {
            throw new IllegalStateException("此系统架构暂没有经过验证的 " + name + " 自动安装包");
        }
        URI uri = URI.create(url);
        URI relative = NODE_DISTRIBUTION.relativize(uri);
        String fallbackBase = manifest.getProperty("node.fallback.base");
        URI fallback = name.startsWith("node.") && fallbackBase != null && !relative.isAbsolute()
                ? URI.create(fallbackBase).resolve(relative)
                : null;
        return new Asset(name, uri, manifest.getProperty(name + ".sha256", ""),
                manifest.getProperty(name + ".home", ""), fallback);
    }

    public Path install(Asset asset) throws Exception {
        return install(asset, false);
    }

    /**
     * 在组件级文件锁保护下安装并验证指定运行时资产
     */
    public Path install(Asset asset, boolean replaceInvalid) throws Exception {
        Files.createDirectories(root);
        try (BootstrapLock lock = BootstrapLock.acquire(root.resolve(asset.home() + ".lock"), INSTALL_LOCK_WAIT)) {
            return installUnlocked(asset, replaceInvalid);
        }
    }

    // 持锁后的核心安装流程：已验通且无需重装时直接复用，否则下载解压并原子切换到正式目录
    private Path installUnlocked(Asset asset, boolean replaceInvalid) throws Exception {
        Path destination = root.resolve(asset.home());
        if (!replaceInvalid && verified(destination, asset)) {
            return destination;
        }

        // 1. 确保已校验压缩包落地，并创建同盘临时解压目录
        Files.createDirectories(root);
        Path archive = download(asset);
        Path staging = Files.createTempDirectory(root, ".unpack-");

        try {
            // 2. 按扩展名选择 zip 或 tar.gz 解压，均执行防路径穿越校验
            progress.accept("正在解压 " + asset.name());
            if (asset.uri().getPath().endsWith(".zip")) {
                unzip(archive, staging);
            } else {
                unpackTarGz(archive, staging);
            }

            // 3. 剥离单层顶目录、写入校验标记后原子切换至目标目录
            Path extracted = unwrapSingleDirectory(staging);
            Files.writeString(extracted.resolve(".pilot-verified"), asset.sha256());
            if (Files.exists(destination)) {
                Files.move(destination, root.resolve(asset.home() + ".invalid-" + UUID.randomUUID()));
            }
            try {
                Files.move(extracted, destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(extracted, destination);
            }
            return destination;
        } finally {
            deleteTree(staging);
        }
    }

    // 先用 tar -tzf 扫一遍目录树做路径穿越检查，全安全后再真正解压到暂存目录
    private void unpackTarGz(Path archive, Path staging) throws Exception {
        // 压缩包虽已由固定哈希验证，仍逐条检查条目路径，防止越出私有目录
        BootstrapProcess.Execution listing = BootstrapProcess.execute(
                List.of("tar", "-tzf", archive.toString()), root, System.getenv(), ARCHIVE_LIST_TIMEOUT, false);
        if (listing.code() != 0) {
            throw new IOException("运行环境压缩包无法读取，请检查系统 tar 工具");
        }
        for (String line : listing.output().lines().toList()) {
            safeEntry(staging, line);
        }
        BootstrapProcess.run(
                List.of("tar", "-xzf", archive.toString(), "-C", staging.toString()),
                root, System.getenv(), ARCHIVE_EXTRACT_TIMEOUT);
    }

    // 官方发行包通常外面套了一层带版本号的顶目录，若解压后只有这一个目录就直接剥掉它
    private static Path unwrapSingleDirectory(Path staging) throws IOException {
        try (var files = Files.list(staging)) {
            List<Path> entries = files.toList();
            return entries.size() == 1 && Files.isDirectory(entries.getFirst()) ? entries.getFirst() : staging;
        }
    }

    /**
     * 判断目标安装目录是否带有与清单 SHA-256 一致的校验标记
     */
    public static boolean verified(Path directory, Asset asset) throws IOException {
        Path marker = directory.resolve(".pilot-verified");
        return Files.isRegularFile(marker) && Files.readString(marker).equals(asset.sha256());
    }

    /**
     * 下载并校验资产压缩包；若本地已有完整缓存则直接复用，主源失败时自动回退备用镜像源
     */
    public Path download(Asset asset) throws Exception {
        // 1. 先查本地是否已有按 SHA-256 命名的完整缓存，命中则零网络复用
        Files.createDirectories(root);
        Path cached = root.resolve(asset.sha256() + ".archive");
        if (Files.isRegularFile(cached) && digest(cached).equals(asset.sha256())) {
            return cached;
        }
        if (!network) {
            throw new IOException("离线模式缺少 " + asset.name() + "，请联网补齐或预先放入已校验的离线缓存");
        }
        if (Files.getFileStore(root).getUsableSpace() < MIN_FREE_SPACE) {
            throw new IOException("运行环境缓存目录的剩余空间不足 1 GB");
        }

        // 2. 优先走主源下载，失败且配置了备用镜像（如国内 Node 镜像）时自动回退重试
        try {
            return downloadFrom(asset, asset.uri(), cached);
        } catch (IOException first) {
            if (asset.fallback() == null) {
                throw first;
            }
            progress.accept("首选下载源未完成 " + asset.name() + "，正在使用备用源");
            try {
                return downloadFrom(asset, asset.fallback(), cached);
            } catch (IOException fallbackFailure) {
                fallbackFailure.addSuppressed(first);
                throw fallbackFailure;
            }
        }
    }

    // 先落盘到同目录 .part 临时文件并验完 SHA-256，校验通过才正式改名入缓存
    private Path downloadFrom(Asset asset, URI uri, Path cached) throws Exception {
        if (!allowed(uri)) {
            throw new IOException("运行环境下载必须使用 HTTPS");
        }
        Path partial = Files.createTempFile(root, ".download-", ".part");
        progress.accept("正在下载并校验 " + asset.name() + "，首次准备可能需要几分钟");

        try {
            // 1. 发起流式 GET 请求，校验响应状态码与重定向后的协议安全
            downloadToPartial(uri, partial);

            // 2. 校验完整文件 SHA-256，匹配后再替换进入缓存目录
            if (!digest(partial).equals(asset.sha256())) {
                throw new IOException("运行环境 SHA-256 校验失败，未安装，请检查网络或更新源码中的环境清单");
            }
            Files.move(partial, cached, StandardCopyOption.REPLACE_EXISTING);
            return cached;
        } finally {
            Files.deleteIfExists(partial);
        }
    }

    // 发起流式下载并复核重定向落地协议（防止 HTTPS 重定向降级成明文 HTTP）
    private void downloadToPartial(URI uri, Path partial) throws Exception {
        HttpClient client = http == null ? BootstrapHttp.client(System.getenv()) : http;
        HttpResponse<InputStream> response = client.send(
                HttpRequest.newBuilder(uri).timeout(downloadTimeout).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream input = response.body(); OutputStream output = Files.newOutputStream(partial)) {
            if (response.statusCode() != 200 || !allowed(response.uri())) {
                throw new IOException("官方下载失败，状态 " + response.statusCode());
            }
            copyBoundedBody(input, output);
        }
    }

    // 放到虚拟线程里带总时长与 512 MiB 上限拷贝响应体，因为 HttpClient.timeout 管不到慢速流式读体
    private void copyBoundedBody(InputStream input, OutputStream output) throws Exception {
        FutureTask<Void> copy = new FutureTask<>(() -> {
            byte[] buffer = new byte[STREAM_BUFFER_BYTES];
            long count = 0;
            int size;
            while ((size = input.read(buffer)) != -1) {
                count += size;
                if (count > MAX_DOWNLOAD) {
                    throw new IOException("运行环境下载超过大小上限");
                }
                output.write(buffer, 0, size);
            }
            return null;
        });

        // 超过总下载时长时主动关闭输入流打断阻塞 read，避免下载线程永久卡死
        Thread.startVirtualThread(copy);
        try {
            copy.get(downloadTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            input.close();
            throw new IOException("运行环境下载超时，未安装不完整文件", e);
        } catch (ExecutionException e) {
            throw new IOException("运行环境下载中断，未安装不完整文件", e.getCause());
        } finally {
            copy.cancel(true);
        }
    }

    // 生产环境只放行 HTTPS；单测模式下额外允许回环 HTTP 模拟下载服务器
    private boolean allowed(URI uri) {
        return "https".equals(uri.getScheme())
                || (localTests && "http".equals(uri.getScheme())
                        && List.of("127.0.0.1", "localhost", "[::1]").contains(uri.getHost()));
    }

    public static String digest(Path file) throws Exception {
        return Sha256.hex(file);
    }

    /**
     * 校验压缩包条目相对路径，禁止绝对路径、反斜杠、Windows 盘符及父目录穿越
     */
    static Path safeEntry(Path destination, String name) throws IOException {
        if (name.startsWith("/") || name.contains("\\") || WINDOWS_DRIVE_PATTERN.matcher(name).matches()) {
            throw new IOException("压缩包包含非法路径");
        }
        Path target = destination.resolve(name).normalize();
        if (!target.startsWith(destination)) {
            throw new IOException("压缩包条目越出安装目录");
        }
        return target;
    }

    /**
     * 带条目数与解压总大小上限校验的受控 zip 解压
     */
    static void unzip(Path archive, Path destination) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
            unzipEntries(zip, destination);
        }
    }

    // 逐条解压 zip 条目，卡住条目数和解压后总大小上限防 zip bomb
    private static void unzipEntries(ZipInputStream zip, Path destination) throws IOException {
        long total = 0;
        int entries = 0;
        byte[] buffer = new byte[STREAM_BUFFER_BYTES];
        ZipEntry entry;
        while ((entry = zip.getNextEntry()) != null) {
            if (++entries > MAX_ZIP_ENTRIES) throw new IOException("压缩包条目过多");
            total = extractZipEntry(zip, destination, entry, buffer, total);
        }
        if (entries <= 0) throw new IOException("运行环境压缩包为空或不完整");
    }

    private static long extractZipEntry(ZipInputStream zip, Path destination, ZipEntry entry,
                                        byte[] buffer, long total) throws IOException {
        Path target = safeEntry(destination, entry.getName());
        if (entry.isDirectory()) {
            Files.createDirectories(target);
            return total;
        }
        Files.createDirectories(target.getParent());
        try (OutputStream output = Files.newOutputStream(target)) {
            return copyZipStream(zip, output, buffer, total);
        }
    }

    private static long copyZipStream(ZipInputStream zip, OutputStream output,
                                      byte[] buffer, long total) throws IOException {
        int size;
        while ((size = zip.read(buffer)) != -1) {
            total += size;
            if (total > MAX_UNPACKED) throw new IOException("运行环境解压后超过大小上限");
            output.write(buffer, 0, size);
        }
        return total;
    }

    static void deleteTree(Path directory) throws IOException {
        FileTrees.deleteIfExists(directory);
    }
}
