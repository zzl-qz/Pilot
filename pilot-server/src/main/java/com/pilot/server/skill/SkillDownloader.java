package com.pilot.server.skill;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import com.pilot.core.http.BoundedHttp;
import com.pilot.core.http.PublicHttpUrls;
import com.pilot.kit.util.Checks;

/**
 * GitHub 公共技能仓库归档下载器：优先走有界 ZIP 下载解包，网络或鉴权失败时回退本机 Git 克隆。
 */
class SkillDownloader implements SkillInstallService.Cloner {

    static final int MAX_BYTES = 64 * 1024 * 1024; // 归档下载与解包后的总体积上限

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10); // HTTP 连接超时
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(60); // 单个归档请求总超时
    private static final Duration IDLE_TIMEOUT = Duration.ofSeconds(20); // 响应流空闲断连超时
    private static final int MAX_REDIRECT_HOPS = 6; // 最大重定向跳转次数
    private static final int MAX_ZIP_ENTRIES = 20000; // 归档目录项上限
    private static final int MAX_EXTRACTED_FILES = 2000; // 解包落盘文件数上限
    private static final int IO_BUFFER_SIZE = 8192; // 流式解包缓冲区大小

    private final SkillInstallService.Cloner git; // 归档下载失败时的 Git 回退克隆器
    private final ArchiveDownload download; // 归档下载函数（测试可替换）

    interface ArchiveDownload {
        void fetch(URI url, Path target) throws Exception;
    }

    SkillDownloader(SkillInstallService.Cloner git) {
        this(git, SkillDownloader::fetch);
    }

    SkillDownloader(SkillInstallService.Cloner git, ArchiveDownload download) {
        this.git = Checks.isNotNull(git, "git 克隆器不能为空");
        this.download = Checks.isNotNull(download, "归档下载器不能为空");
    }

    @Override
    public void clone(String url, Path target) throws Exception {
        clone(url, target, null, "");
    }

    @Override
    public void clone(String url, Path target, String ref, String path) throws Exception {
        URI source = URI.create(url);
        if (!"github.com".equalsIgnoreCase(source.getHost())) {
            git.clone(url, target, ref, path);
            return;
        }
        String repo = stripGitSuffix(source.getPath());
        String version = URLEncoder.encode(ref == null ? "HEAD" : ref, StandardCharsets.UTF_8).replace("+", "%20");
        Path archive = target.getParent().resolve("download.zip");
        try {
            try {
                download.fetch(URI.create("https://codeload.github.com" + repo + "/zip/" + version), archive);
            } catch (BoundedHttp.ResponseLimitException failure) {
                throw new SkillInstallService.InstallException("技能归档下载超过 64MB 上限，请使用更小的来源");
            } catch (IOException failure) {
                Checks.isTrue(!Thread.currentThread().isInterrupted(), () -> new InterruptedException("技能下载已取消"));
                git.clone(url, target, ref, path);
                return;
            }
            extract(archive, target, path);
        } finally {
            Files.deleteIfExists(archive);
        }
    }

    /** 校验并解包 GitHub 仓库归档，防御路径穿越、多根目录、重复目标与解压炸弹。 */
    static void extract(Path archive, Path target, String selectedPath) throws IOException {
        Checks.isTrue(Files.size(archive) <= MAX_BYTES, () -> new IOException("技能归档超过 64MB 上限"));
        Files.createDirectories(target);
        int files;
        try (var zip = new ZipFile(archive.toFile())) {
            files = extractZipEntries(zip, target, selectedPath);
        }
        Checks.isTrue(files > 0, () -> new IOException("归档里没有找到指定技能目录"));
    }

    private static int extractZipEntries(ZipFile zip, Path target, String selectedPath) throws IOException {
        long bytes = 0;
        int entries = 0;
        int files = 0;
        String prefix = null;
        Set<Path> written = new HashSet<>();
        var iterator = zip.entries();
        while (iterator.hasMoreElements()) {
            Checks.isTrue(!Thread.currentThread().isInterrupted(), () -> new IOException("技能解包已取消"));
            ZipEntry item = iterator.nextElement();
            Checks.isTrue(++entries <= MAX_ZIP_ENTRIES, () -> new IOException("归档目录项过多"));
            String name = item.getName();
            Checks.isTrue(!(name.contains("\\") || name.startsWith("/") || name.contains(":")
                || Arrays.asList(name.split("/")).contains("..")), () -> new IOException("归档包含非法路径"));

            int slash = name.indexOf('/');
            Checks.isTrue(slash >= 1, () -> new IOException("归档缺少仓库根目录"));
            String root = name.substring(0, slash);
            if (prefix == null) prefix = root;
            Checks.isTrue(prefix.equals(root), () -> new IOException("归档包含多个根目录"));

            String relative = name.substring(slash + 1);
            if (relative.isEmpty() || item.isDirectory()) continue;
            if (!selectedPath.isEmpty() && !relative.startsWith(selectedPath + "/")) continue;

            Path file = target.resolve(relative).normalize();
            Checks.isTrue(file.startsWith(target) && written.add(file), () -> new IOException("归档包含越界或重复路径"));
            Checks.isTrue(++files <= MAX_EXTRACTED_FILES, () -> new IOException("技能文件数超过 2000 上限"));
            Files.createDirectories(file.getParent());
            bytes = copyZipEntry(zip, item, file, bytes);
        }
        return files;
    }

    private static long copyZipEntry(ZipFile zip, ZipEntry item, Path file, long currentBytes) throws IOException {
        long total = currentBytes;
        try (var input = zip.getInputStream(item); var output = Files.newOutputStream(file)) {
            byte[] buffer = new byte[IO_BUFFER_SIZE];
            int count;
            while ((count = input.read(buffer)) != -1) {
                total += count;
                long updated = total;
                Checks.isTrue(updated <= MAX_BYTES, () -> new IOException("技能解包体积超过 64MB 上限"));
                output.write(buffer, 0, count);
            }
        }
        return total;
    }

    private static void fetch(URI url, Path target) throws Exception {
        try (var http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(CONNECT_TIMEOUT).build()) {
            followRedirects(http, url, target);
        }
    }

    private static void followRedirects(HttpClient http, URI url, Path target) throws Exception {
        URI current = url;
        for (int hop = 0; hop < MAX_REDIRECT_HOPS; hop++) {
            current = fetchHop(http, current, target);
            if (current == null) return;
        }
        throw new IOException("技能归档重定向次数过多");
    }

    private static URI fetchHop(HttpClient http, URI current, Path target) throws Exception {
        PublicHttpUrls.validate(current);
        var request = HttpRequest.newBuilder(current).timeout(DOWNLOAD_TIMEOUT)
            .header("User-Agent", "Pilot-Skill-Installer").GET().build();
        try (var response = BoundedHttp.open(http, request, IDLE_TIMEOUT, MAX_BYTES)) {
            int status = response.statusCode();
            if (isRedirect(status)) {
                String location = response.headers().firstValue("Location").orElse("");
                Checks.isTrue(!location.isBlank(), () -> new IOException("技能归档重定向缺少 Location"));
                return current.resolve(location);
            }
            Checks.isTrue(status == 200, () -> new IOException("技能归档 HTTP " + status));
            Files.copy(response.body(), target);
            return null;
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static String stripGitSuffix(String rawPath) {
        return rawPath.endsWith(".git") ? rawPath.substring(0, rawPath.length() - 4) : rawPath;
    }
}
