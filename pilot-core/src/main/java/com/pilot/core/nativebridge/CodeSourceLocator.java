package com.pilot.core.nativebridge;

import com.pilot.core.util.HostOs;

import java.io.ByteArrayOutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * 跨平台解析类所在归档（JAR/WAR）或 classes 目录，兼容 Spring Boot 3.2+/4.x 嵌套 fat JAR
 * （jar:nested: / nested: / jar:file: / file:）以及 Windows 盘符与含空格路径
 * <p>
 * 避免直接调用 Path.of(url.toURI()) 在 jar:nested: 等非默认文件系统 URI 上抛出 FileSystemNotFoundException。
 */
public final class CodeSourceLocator {

    private CodeSourceLocator() {
    }

    /**
     * 解析给定类所在的归档父目录或 classes 目录；无法定位或遇到非法 URI 时安全返回 null
     */
    public static Path resolveArchiveOrClassesDir(Class<?> anchor) {
        if (anchor == null) {
            return null;
        }
        try {
            var domain = anchor.getProtectionDomain();
            if (domain == null || domain.getCodeSource() == null || domain.getCodeSource().getLocation() == null) {
                return null;
            }
            return resolveLocation(domain.getCodeSource().getLocation());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 解析 URL 对应的归档父目录或类目录
     */
    public static Path resolveLocation(URL location) {
        if (location == null) {
            return null;
        }
        return resolveLocationUri(location.toExternalForm());
    }

    /**
     * 解析 URI 字符串对应的归档父目录或类目录（按当前宿主 OS 规则）
     */
    static Path resolveLocationUri(String rawUri) {
        String pathString = extractLocalPath(rawUri, HostOs.isWindows());
        if (pathString == null || pathString.isBlank()) {
            return null;
        }

        // 目录直接返回；如果是 jar/war 归档文件就回退到它的父目录，方便找旁边的 native/ 目录
        try {
            Path path = Path.of(pathString).toAbsolutePath().normalize();
            if (Files.isDirectory(path)) {
                return path;
            }
            if (Files.isRegularFile(path) || looksLikeArchive(pathString)) {
                return path.getParent();
            }
            return path;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 纯字符串级解包 URI 并返回目标目录字符串（用于跨平台单测，在 macOS/Linux 上也可验证 Windows 盘符与含空格路径）
     */
    static String resolveDirectoryString(String rawUri, boolean windows) {
        String local = extractLocalPath(rawUri, windows);
        if (local == null || local.isBlank()) return null;
        String normalized = windows ? local.replace('/', '\\') : local;
        if (!looksLikeArchive(local)) return normalized;
        int sep = normalized.lastIndexOf(windows ? '\\' : '/');
        if (sep <= 0) return sep == 0 ? normalized.substring(0, 1) : null;
        if (windows && sep == 2 && normalized.charAt(1) == ':') return normalized.substring(0, 3);
        return normalized.substring(0, sep);
    }

    /**
     * 解包 jar:nested: / nested: / jar:file: / file: URI 为本地文件系统路径字符串
     */
    static String extractLocalPath(String rawUri, boolean windows) {
        if (rawUri == null || rawUri.isBlank()) {
            return null;
        }
        String current = rawUri.strip();
        if (startsWithIgnoreCase(current, "jar:")) {
            current = current.substring(4);
        }
        if (startsWithIgnoreCase(current, "nested:")) {
            current = current.substring(7);
        }
        current = stripNestedBangSuffix(current);
        if (startsWithIgnoreCase(current, "file:")) {
            current = stripFileScheme(current.substring(5));
        } else if (hasOtherUriScheme(current)) {
            return null;
        }

        String decoded = percentDecodeUtf8(current);
        if (decoded == null || decoded.isBlank()) {
            return null;
        }
        // Windows 盘符 URI 常带前导斜杠（如 /C:/...），需剥离后交由本地路径解析
        if (windows && decoded.length() >= 3 && decoded.charAt(0) == '/' && isAsciiLetter(decoded.charAt(1))
                && decoded.charAt(2) == ':') {
            decoded = decoded.substring(1);
        }
        return trimTrailingSlash(decoded, windows);
    }

    // 截掉 Spring Boot 嵌套 JAR 里的 /!BOOT-INF/... 或 !/... 内部条目后缀，只保留外层归档路径
    private static String stripNestedBangSuffix(String value) {
        int slashBang = value.indexOf("/!");
        int bangSlash = value.indexOf("!/");
        int cut = -1;
        if (slashBang >= 0 && bangSlash >= 0) {
            cut = Math.min(slashBang, bangSlash);
        } else if (slashBang >= 0) {
            cut = slashBang;
        } else if (bangSlash >= 0) {
            cut = bangSlash;
        }
        return cut >= 0 ? value.substring(0, cut) : value;
    }

    // 剥掉 file: 后可能带的 //localhost/ 或 /// 前缀，保留标准根路径斜杠
    private static String stripFileScheme(String rest) {
        if (startsWithIgnoreCase(rest, "//localhost/")) {
            return rest.substring("//localhost".length());
        }
        if (rest.startsWith("///")) {
            return rest.substring(2);
        }
        return rest;
    }

    // 判断是否还带着 http:/jrt: 等非本地协议前缀，避免把远程或模块化 URI 误当本地路径
    private static boolean hasOtherUriScheme(String value) {
        // 允许 Windows 盘符（如 C:/...）以及绝对路径（/...）
        if (value.startsWith("/") || (value.length() >= 2 && isAsciiLetter(value.charAt(0)) && value.charAt(1) == ':')) {
            return false;
        }
        int colon = value.indexOf(':');
        int slash = value.indexOf('/');
        return colon > 0 && (slash < 0 || colon < slash);
    }

    // 手写 UTF-8 百分号解码（不用 URLDecoder，防把路径里的 '+' 误解成空格）
    private static String percentDecodeUtf8(String input) {
        if (input.indexOf('%') < 0) return input;
        ByteArrayOutputStream out = new ByteArrayOutputStream(input.length());
        int len = input.length();

        // 合法 %XX 还原成原始字节，非转义字符原样写 UTF-8，最后整体按 UTF-8 拼回中文/空格路径
        for (int i = 0; i < len; i++) {
            int decoded = decodePercentByte(input, i);
            if (decoded >= 0) {
                out.write(decoded);
                i += 2;
                continue;
            }
            out.writeBytes(String.valueOf(input.charAt(i)).getBytes(StandardCharsets.UTF_8));
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    // 尝试解码 index 处的 %XX 十六进制字节，不合法返回 -1
    private static int decodePercentByte(String input, int index) {
        if (input.charAt(index) != '%' || index + 2 >= input.length()) return -1;
        int hi = Character.digit(input.charAt(index + 1), 16);
        int lo = Character.digit(input.charAt(index + 2), 16);
        return hi >= 0 && lo >= 0 ? (hi << 4) | lo : -1;
    }

    // 去掉路径尾部多余斜杠，但保留根路径 / 和 Windows 盘符根 C:\
    private static String trimTrailingSlash(String path, boolean windows) {
        String trimmed = path;
        while (trimmed.length() > 1 && (trimmed.endsWith("/") || (windows && trimmed.endsWith("\\")))) {
            if (windows && trimmed.length() == 3 && isAsciiLetter(trimmed.charAt(0)) && trimmed.charAt(1) == ':') {
                break;
            }
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    // 按后缀判断是否属于归档文件（.jar / .war / .zip）
    private static boolean looksLikeArchive(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".jar") || lower.endsWith(".war") || lower.endsWith(".zip");
    }

    private static boolean startsWithIgnoreCase(String value, String prefix) {
        return value.length() >= prefix.length() && value.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static boolean isAsciiLetter(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
    }
}
