package com.pilot.server.ide.debug;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台调试路径与 URL 规范化工具：兼容 Windows 盘符大小写/8.3 短名、macOS 符号链接与 V8 JS urlRegex。
 */
@Slf4j
final class DebugPathSupport {

    private static final Pattern JS_REGEX_META =
        Pattern.compile("([\\\\^$.*+?()\\[\\]{}|])"); // JS 正则需转义的元字符

    private DebugPathSupport() {
    }

    /** 将本地路径解析为 realPath（若存在），消除符号链接与 Windows 短名失配 */
    static Path canonicalPath(Path path) {
        Checks.isNotNull(path, "path 不能为空");
        Path normalized = path.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) return normalized;
        try {
            return normalized.toRealPath();
        } catch (IOException e) {
            log.debug("解析真实路径失败 {}: {}", normalized, e.getMessage());
            return normalized;
        }
    }

    /** 将绝对路径转为工作区内以 / 分隔的相对路径，越出工作区时返回 null */
    static String toRelativePath(Path workspaceRoot, Path candidate) {
        if (workspaceRoot == null || candidate == null) return null;
        Path root = canonicalPath(workspaceRoot);
        Path target = canonicalPath(candidate);
        if (target.startsWith(root)) return root.relativize(target).toString().replace('\\', '/');
        // Windows 盘符大小写差异可能导致 Path.startsWith 失配，额外做大小写不敏感前缀比对
        if (!HostOs.isWindows()) return null;
        String rootText = root.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        String targetText = target.toString().replace('\\', '/');
        String prefix = rootText.endsWith("/") ? rootText : rootText + "/";
        if (!targetText.toLowerCase(Locale.ROOT).startsWith(prefix)) return null;
        return targetText.substring(prefix.length());
    }

    /** 将本地路径转为标准三斜杠 file:/// URI */
    static String toFileUrl(Path path) {
        String ascii = canonicalPath(path).toUri().toASCIIString();
        if (ascii.startsWith("file:/") && !ascii.startsWith("file:///")) {
            return "file:///" + ascii.substring("file:/".length());
        }
        return ascii;
    }

    /** 将 file:// URI 或普通本地路径解析为规范 Path，内置虚拟脚本或非法路径返回 null */
    static Path fromFileUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        String trimmed = rawUrl.strip();
        if (trimmed.regionMatches(true, 0, "file:", 0, 5)) return parseFileUri(trimmed);
        if (trimmed.contains("://") || trimmed.startsWith("node:") || trimmed.startsWith("internal/")) return null;
        try {
            return canonicalPath(Path.of(trimmed));
        } catch (InvalidPathException e) {
            log.debug("无法解析源码路径 {}: {}", trimmed, e.getMessage());
            return null;
        }
    }

    /** 不同调试器给出的 file 地址斜杠数量可能不同，交给本机文件系统前先统一。 */
    private static Path parseFileUri(String trimmed) {
        try {
            String normalized = trimmed.startsWith("file:/") && !trimmed.startsWith("file:///")
                ? "file:///" + trimmed.substring("file:/".length()) : trimmed;
            return canonicalPath(Path.of(URI.create(normalized)));
        } catch (IllegalArgumentException e) {
            log.debug("无法解析 file URL {}: {}", trimmed, e.getMessage());
            return null;
        }
    }

    /** 生成兼容 POSIX/Windows file:/// URL 与原生路径的 JS RegExp urlRegex */
    static String buildJsUrlRegex(Path canonicalFile) {
        return buildJsUrlRegexFor(toFileUrl(canonicalFile), canonicalFile.toString());
    }

    static String buildJsUrlRegexFor(String fileUrl, String rawPath) {
        return "^(?:" + escapeJsPathRegex(fileUrl) + "|" + escapeJsPathRegex(rawPath.replace('\\', '/')) + ")$";
    }

    /** 把文件路径写进脚本匹配规则时要转义特殊字符，Windows 盘符还要兼容大小写。 */
    private static String escapeJsPathRegex(String text) {
        String prefix = text.startsWith("file:///") ? "file:///" : "";
        String body = text.substring(prefix.length());
        String drive = "";
        if (body.length() >= 2 && Character.isLetter(body.charAt(0)) && body.charAt(1) == ':') {
            drive = "[" + Character.toUpperCase(body.charAt(0)) + Character.toLowerCase(body.charAt(0)) + "]:";
            body = body.substring(2);
        }
        return prefix + drive + Arrays.stream(body.split("/", -1))
            .map(seg -> JS_REGEX_META.matcher(seg).replaceAll("\\\\$1")).collect(Collectors.joining("[/\\\\]"));
    }
}
