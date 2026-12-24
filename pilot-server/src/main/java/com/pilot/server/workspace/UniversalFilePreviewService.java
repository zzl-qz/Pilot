package com.pilot.server.workspace;

import java.awt.Desktop;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.browser.BrowserRuntime;

/**
 * 内置跨平台通用文件预览引擎：负责文件类型分类、安全原始流响应、结构化文档解析委托与跨平台原生打开/定位。
 */
public final class UniversalFilePreviewService {

    static final long MAX_OFFICE_BYTES = 30L * 1024 * 1024; // Office 文档预览大小上限
    static final long MAX_ARCHIVE_BYTES = 200L * 1024 * 1024; // 压缩包预览大小上限
    static final long MAX_SQLITE_BYTES = 100L * 1024 * 1024; // SQLite 数据库预览大小上限
    static final long MAX_RAW_BYTES = 200L * 1024 * 1024; // 在线原始流预览大小上限
    static final int MAX_HEAD_BYTES = 65_536; // 有界头部字节读取上限

    private static final Set<String> INLINE_IMAGE_TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp",
        "image/bmp", "image/x-icon", "image/avif", "image/apng"); // 允许内联响应的安全位图 MIME
    private static final Set<String> DANGEROUS_OPEN_EXTENSIONS = Set.of("exe", "bat", "cmd", "com", "msi", "scr", "pif",
        "vbs", "vbe", "js", "jse", "wsf", "wsh", "ps1", "psm1", "sh", "bash", "zsh", "command", "app", "dmg", "pkg",
        "deb", "rpm", "appimage", "run", "jar", "lnk", "reg", "hta", "cpl", "msc", "desktop", "url", "webloc");
    private static final Pattern CONTROL_OR_QUOTE = Pattern.compile("[\\x00-\\x1F\\x7F\"\\\\]"); // 响应头危险字符
    private static final Pattern NON_ASCII_PRINTABLE = Pattern.compile("[^\\x20-\\x7E]"); // 非可打印 ASCII 字符
    private static final Pattern TRAILING_DOT_OR_SPACE = Pattern.compile("[. ]+$"); // Windows 文件名末尾点或空格

    private UniversalFilePreviewService() {
    }

    /** 按扩展名判定文件预览类别与 MIME 类型。 */
    public static PreviewMeta classify(Path file) {
        String ext = FileNames.extension(file);
        return switch (ext) {
            case "png" -> new PreviewMeta("image", "image/png");
            case "apng" -> new PreviewMeta("image", "image/apng");
            case "jpg", "jpeg", "jfif" -> new PreviewMeta("image", "image/jpeg");
            case "gif" -> new PreviewMeta("image", "image/gif");
            case "webp" -> new PreviewMeta("image", "image/webp");
            case "bmp" -> new PreviewMeta("image", "image/bmp");
            case "ico", "cur" -> new PreviewMeta("image", "image/x-icon");
            case "avif" -> new PreviewMeta("image", "image/avif");
            case "tif", "tiff" -> new PreviewMeta("image", "image/tiff");
            // HTML 和 SVG 按可读源码处理，别把它们当作普通图片直接渲染。
            case "html", "htm", "xhtml" -> new PreviewMeta("text", "text/html");
            case "svg" -> new PreviewMeta("text", "image/svg+xml");
            case "md", "markdown", "mdx" -> new PreviewMeta("text", "text/markdown");
            case "csv" -> new PreviewMeta("text", "text/csv");
            case "tsv" -> new PreviewMeta("text", "text/tab-separated-values");
            case "json", "jsonc", "ipynb", "geojson" -> new PreviewMeta("text", "application/json");
            case "xml", "xsd", "xsl", "plist" -> new PreviewMeta("text", "application/xml");
            case "css", "scss", "less" -> new PreviewMeta("text", "text/css");
            case "yml", "yaml" -> new PreviewMeta("text", "application/yaml");
            case "pdf" -> new PreviewMeta("pdf", "application/pdf");
            case "mp3" -> new PreviewMeta("audio", "audio/mpeg");
            case "wav" -> new PreviewMeta("audio", "audio/wav");
            case "ogg", "opus" -> new PreviewMeta("audio", "audio/ogg");
            case "weba" -> new PreviewMeta("audio", "audio/webm");
            case "m4a" -> new PreviewMeta("audio", "audio/mp4");
            case "flac" -> new PreviewMeta("audio", "audio/flac");
            case "aac" -> new PreviewMeta("audio", "audio/aac");
            case "wma" -> new PreviewMeta("audio", "audio/x-ms-wma");
            case "aiff", "aif" -> new PreviewMeta("audio", "audio/aiff");
            case "mp4", "m4v" -> new PreviewMeta("video", "video/mp4");
            case "webm" -> new PreviewMeta("video", "video/webm");
            case "mov" -> new PreviewMeta("video", "video/quicktime");
            case "ogv" -> new PreviewMeta("video", "video/ogg");
            case "mkv" -> new PreviewMeta("video", "video/x-matroska");
            case "avi" -> new PreviewMeta("video", "video/x-msvideo");
            case "woff2" -> new PreviewMeta("font", "font/woff2");
            case "woff" -> new PreviewMeta("font", "font/woff");
            case "ttf" -> new PreviewMeta("font", "font/ttf");
            case "otf" -> new PreviewMeta("font", "font/otf");
            case "docx" ->
                new PreviewMeta("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
            // 新旧 Excel 文件用同一种表格预览，但下载时仍要区分原始格式。
            case "xlsx" -> new PreviewMeta("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            case "xls" -> new PreviewMeta("xlsx", "application/vnd.ms-excel");
            case "pptx" ->
                new PreviewMeta("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation");
            // 这些扩展名底下都是 ZIP 容器，预览时可以共用文件列表。
            case "zip", "jar", "war", "ear", "epub", "apk", "aar", "whl", "vsix", "crx", "nupkg", "xpi" ->
                new PreviewMeta("archive", "application/zip");
            case "sqlite", "sqlite3", "db" -> new PreviewMeta("sqlite", "application/vnd.sqlite3");
            default -> new PreviewMeta("binary", "application/octet-stream");
        };
    }

    /** 解析 Office 文档、压缩包或 SQLite 数据库的结构化预览内容。 */
    public static StructuredPreview parseStructured(Path file, String kind, long size) {
        try {
            return switch (kind) {
                case "docx" -> UniversalFilePreviewParsers.parseDocx(file, size);
                case "xlsx" -> UniversalFilePreviewParsers.parseXlsx(file, size);
                case "pptx" -> UniversalFilePreviewParsers.parsePptx(file, size);
                case "archive" -> UniversalFilePreviewParsers.parseArchive(file, size);
                case "sqlite" -> UniversalFilePreviewParsers.parseSqlite(file, size);
                default -> null;
            };
        } catch (Exception e) {
            // 格式已识别但文件损坏时，把原因交给预览页，别只给一块空白。
            return StructuredPreview.error(kind,
                "解析文件内容失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    public static ResponseEntity<Resource> rawResponse(Path file, boolean download) {
        return rawResponse(file, download, null);
    }

    /** 构造带沙箱 CSP 与防嗅探头的原始文件流响应（支持附件下载与有界头部读取）。 */
    public static ResponseEntity<Resource> rawResponse(Path file, boolean download, Integer headBytes) {
        Checks.isTrue(Files.isRegularFile(file),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不是文件: " + file.getFileName()));
        try {
            long size = Files.size(file);
            // 只查看文件头时不必读取整份文件，大文件也可以先看开头。
            if (headBytes != null && headBytes > 0) return headSliceResponse(file, size, headBytes);
            Checks.isTrue(download || size <= MAX_RAW_BYTES,
                () -> new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "文件超过 200 MB，请改用下载或系统默认应用打开"));
            PreviewMeta meta = classify(file);
            String contentType = download ? MediaType.APPLICATION_OCTET_STREAM_VALUE : meta.mimeType();
            // 不能直接展示的类型按附件下载，避免浏览器把文件内容当页面执行。
            boolean inline = !download && isSafeInline(meta.mimeType());
            if (!download && !inline) {
                contentType = MediaType.APPLICATION_OCTET_STREAM_VALUE;
            }
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok().contentType(MediaType.parseMediaType(contentType))
                .header("X-Content-Type-Options", "nosniff").header("Cache-Control", "no-store")
                .header("Content-Security-Policy", "application/pdf".equals(contentType)
                    ? "default-src 'none'; object-src 'self'; sandbox" : "default-src 'none'; sandbox");
            if (download || !inline) {
                builder.header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(file.getFileName().toString()));
            }
            return builder.body(new FileSystemResource(file));
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取文件", e);
        }
    }

    /** 只返回开头这段字节，同时保留完整文件大小和是否截断的信息。 */
    private static ResponseEntity<Resource> headSliceResponse(Path file, long size, int headBytes) throws IOException {
        int limit = Math.min(headBytes, MAX_HEAD_BYTES);
        byte[] slice;
        try (InputStream in = Files.newInputStream(file)) {
            slice = in.readNBytes(limit);
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
            .header("X-Content-Type-Options", "nosniff").header("Cache-Control", "no-store")
            .header("Content-Security-Policy", "default-src 'none'; sandbox")
            .header("X-Pilot-Total-Size", Long.toString(size))
            .header("X-Pilot-Truncated", Boolean.toString(size > slice.length))
            .body(new ByteArrayResource(slice));
    }

    /** 给支持中文的浏览器传原文件名，老客户端还能读到纯英文备用名。 */
    static String contentDisposition(String filename) {
        String safe = CONTROL_OR_QUOTE.matcher(filename == null ? "download" : filename).replaceAll("_");
        String ascii = NON_ASCII_PRINTABLE.matcher(safe).replaceAll("_").strip();
        if (ascii.isEmpty() || ascii.replace("_", "").isEmpty()) {
            ascii = "download";
        }
        String encoded =
            URLEncoder.encode(safe, StandardCharsets.UTF_8).replace("+", "%20").replace("%21", "!").replace("%7E", "~");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    public static OpenResult openNative(Path file, String mode) {
        return openNative(file, mode, null);
    }

    /** 通过系统默认应用、文件管理器定位、外部终端或本地 IDE 打开目标路径。 */
    public static OpenResult openNative(Path file, String mode, Integer line) {
        String normalizedMode = mode == null || mode.isBlank() ? "open" : mode.strip().toLowerCase(Locale.ROOT);
        if (!Files.exists(file)) {
            return new OpenResult(false, "路径不存在：" + file.getFileName(), "请先刷新文件树。");
        }
        // 交给系统默认程序可能直接运行脚本，打开前先排除这些类型。
        if ("open".equals(normalizedMode) && isDangerousOpenFile(file)) {
            return new OpenResult(false, "出于安全原因，禁止直接通过系统应用运行可执行或脚本文件：" + file.getFileName(), "请仅在确认文件安全后使用其他方式处理。");
        }
        // 实际拉起程序的是服务所在机器，客户端有桌面还不够。
        if (!BrowserRuntime.desktopAvailable()) {
            return new OpenResult(false, "当前服务端运行在无图形桌面环境，无法直接拉起本机应用。", "可在命令面板直接执行命令，或复制路径后在本地终端/编辑器中打开。");
        }
        if ("terminal".equals(normalizedMode)) {
            return NativeWorkspaceLauncher.openTerminal(file);
        }
        if ("ide".equals(normalizedMode)) {
            return NativeWorkspaceLauncher.openIde(file, line);
        }
        return openSystemDefaultOrReveal(file, "reveal".equals(normalizedMode));
    }

    /** 能用系统桌面接口就直接打开，否则再找当前平台支持的命令。 */
    private static OpenResult openSystemDefaultOrReveal(Path file, boolean reveal) {
        String label = NativeWorkspaceLauncher.displayLabel(file);
        OpenResult opened = tryDesktopOpen(file, label, reveal);
        if (opened != null) return opened;
        List<String> command = nativeCommand(file, reveal, HostOs.name());
        if (command.isEmpty()) {
            return new OpenResult(false, "当前操作系统暂不支持该原生打开操作。", "请点击「下载」后手动打开。");
        }
        return runNativeLauncher(command, label, reveal);
    }

    /** 定位文件要交给文件管理器，普通打开文件才走 Java 的桌面接口。 */
    private static OpenResult tryDesktopOpen(Path file, String label, boolean reveal) {
        if (reveal || !Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
            return null;
        }
        try {
            Desktop.getDesktop().open(file.toFile());
            return new OpenResult(true, "已在系统默认应用中打开 " + label, "");
        } catch (IOException | UnsupportedOperationException ignored) {
            // 回落至系统命令
            return null;
        }
    }

    static OpenResult runNativeLauncher(List<String> command, String displayName, boolean reveal) {
        String success = (reveal ? "已在系统文件夹中定位 " : "已在系统默认应用中打开 ") + displayName;
        return NativeWorkspaceLauncher.runLauncher(command, null, success, "系统默认应用打开失败", "请点击「下载」保存到本机后打开。");
    }

    /** 区分打开文件和在文件管理器中找到它，后者不能执行文件。 */
    static List<String> nativeCommand(Path file, boolean reveal, String osName) {
        Path normalized = file.toAbsolutePath().normalize();
        Path parent = normalized.getParent() == null ? normalized : normalized.getParent();
        if (HostOs.isMac(osName)) {
            return reveal ? List.of("open", "-R", "--", normalized.toString())
                : List.of("open", "--", normalized.toString());
        }
        if (!HostOs.isWindows(osName)) {
            // 没有通用的选中文件参数时，就先打开文件所在目录。
            return List.of("xdg-open", reveal ? parent.toString() : normalized.toString());
        }
        if (!reveal) return List.of();
        String text = normalized.toString();
        // Windows 资源管理器用逗号分隔选中参数，路径也有逗号时只打开上层目录。
        return text.contains(",") ? List.of("explorer.exe", parent.toString())
            : List.of("explorer.exe", "/select," + text);
    }

    /** 页面只直接展示允许的媒体和文档，其他内容交给下载处理。 */
    private static boolean isSafeInline(String mime) {
        return INLINE_IMAGE_TYPES.contains(mime) || mime.startsWith("audio/") || mime.startsWith("video/")
            || mime.startsWith("font/") || "application/pdf".equals(mime);
    }

    /** 取扩展名前先处理末尾的点和空格，避免在 Windows 上误判文件类型。 */
    private static boolean isDangerousOpenFile(Path file) {
        String name = TRAILING_DOT_OR_SPACE.matcher(file.getFileName().toString()).replaceAll("");
        String ext = FileNames.extension(name);
        return !ext.isEmpty() && DANGEROUS_OPEN_EXTENSIONS.contains(ext);
    }

    public record PreviewMeta(String kind, String mimeType) {
    }

    public record OpenResult(boolean ok, String message, String alternative) {
    }

    public record DocBlock(String type, int level, String text, List<List<String>> rows) {
    }

    public record SheetData(String name, List<List<String>> rows, int totalRows, boolean truncated) {
    }

    public record SlideData(int index, String title, List<String> paragraphs, List<List<List<String>>> tables,
        String notes) {
    }

    public record ArchiveItem(String path, boolean directory, long size, long compressedSize) {
    }

    public record StructuredPreview(String kind, boolean truncated, String error, List<DocBlock> blocks,
        List<SheetData> sheets, List<SlideData> slides, List<ArchiveItem> entries) {
        static StructuredPreview error(String kind, String error) {
            return new StructuredPreview(kind, false, error, null, null, null, null);
        }
    }
}
