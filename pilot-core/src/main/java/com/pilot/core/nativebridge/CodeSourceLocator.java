package com.pilot.core.nativebridge;

import java.io.ByteArrayOutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import com.pilot.core.util.HostOs;

/**
 * 跨平台解析类所在归档（JAR/WAR）或 {@code classes} 目录，安全兼容 Spring Boot 3.2+/4.x 嵌套 fat JAR
 * （{@code jar:nested:} / {@code nested:} / {@code jar:file:} / {@code file:}）以及 Windows 盘符与空格路径。
 *
 * <p>避免直接调用 {@code Path.of(url.toURI())} 在 {@code jar:nested:} 等非默认文件系统 URI 上抛出
 * {@link java.nio.file.FileSystemNotFoundException}。
 */
public final class CodeSourceLocator {
    private CodeSourceLocator() {
    }

    /**
     * 解析给定类所在的归档父目录或 {@code classes} 目录；无法定位或遇到非法 URI 时安全返回 {@code null}。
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

    /** 解析 {@link URL} 对应的归档父目录或类目录。 */
    public static Path resolveLocation(URL location) {
        if (location == null) {
            return null;
        }
        return resolveLocationUri(location.toExternalForm());
    }

    /** 解析 URI 字符串对应的归档父目录或类目录（使用当前宿主 OS 规则）。 */
    static Path resolveLocationUri(String rawUri) {
        String pathString = extractLocalPath(rawUri, HostOs.isWindows());
        if (pathString == null || pathString.isBlank()) {
            return null;
        }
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
     * 纯字符串级解包 URI 并返回目标目录字符串（用于跨平台单测，在 macOS/Linux 上也可验证 Windows 盘符与含空格路径）。
     */
    static String resolveDirectoryString(String rawUri, boolean windows) {
        String local = extractLocalPath(rawUri, windows);
        if (local == null || local.isBlank()) {
            return null;
        }
        String normalized = windows ? local.replace('/', '\\') : local;
        if (looksLikeArchive(local)) {
            int sep = normalized.lastIndexOf(windows ? '\\' : '/');
            if (sep <= 0) {
                return sep == 0 ? normalized.substring(0, 1) : null;
            }
            if (windows && sep == 2 && normalized.charAt(1) == ':') {
                return normalized.substring(0, 3);
            }
            return normalized.substring(0, sep);
        }
        return normalized;
    }

    /**
     * 解包 {@code jar:nested:} / {@code nested:} / {@code jar:file:} / {@code file:} URI 为本地文件系统路径字符串。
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
        if (windows && decoded.length() >= 3 && decoded.charAt(0) == '/' && isAsciiLetter(decoded.charAt(1))
            && decoded.charAt(2) == ':') {
            decoded = decoded.substring(1);
        }
        return trimTrailingSlash(decoded, windows);
    }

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

    private static String stripFileScheme(String rest) {
        if (startsWithIgnoreCase(rest, "//localhost/")) {
            return rest.substring("//localhost".length());
        }
        if (rest.startsWith("///")) {
            return rest.substring(2);
        }
        return rest;
    }

    private static boolean hasOtherUriScheme(String value) {
        // 允许 Windows 盘符（如 C:/...）以及绝对路径（/...）
        if (value.startsWith("/") || (value.length() >= 2 && isAsciiLetter(value.charAt(0)) && value.charAt(1) == ':')) {
            return false;
        }
        int colon = value.indexOf(':');
        int slash = value.indexOf('/');
        return colon > 0 && (slash < 0 || colon < slash);
    }

    private static String percentDecodeUtf8(String input) {
        int firstPct = input.indexOf('%');
        if (firstPct < 0) {
            return input;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(input.length());
        int len = input.length();
        for (int i = 0; i < len; i++) {
            char ch = input.charAt(i);
            if (ch == '%' && i + 2 < len) {
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] bytes = String.valueOf(ch).getBytes(StandardCharsets.UTF_8);
            out.writeBytes(bytes);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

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
