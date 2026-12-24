package com.pilot.core.tool.command;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.util.HostOs;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@link CurlCommandPolicy} 的 URL 与文件路径安全校验辅助：提供回环地址校验、临时目录真实路径解析与敏感路径拦截
 */
@Slf4j
final class CurlTargetValidator {

    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");
    private static final Set<String> PROTECTED_RELATIVE_SEGMENTS = Set.of(".git", ".pilot", ".mcp.json");

    private CurlTargetValidator() {
    }

    // 收集当前系统允许的临时目录根（Unix 额外带上 /tmp 与 macOS 的 /private/tmp）
    static List<Path> allowedTempRoots() {
        Set<Path> roots = new LinkedHashSet<>();
        String tmpProp = System.getProperty("java.io.tmpdir", "");
        if (!tmpProp.isBlank()) {
            addTempRoot(roots, tmpProp);
        }
        if (!HostOs.isWindows()) {
            addTempRoot(roots, "/tmp");
            addTempRoot(roots, "/private/tmp");
        }
        return List.copyOf(roots);
    }

    private static void addTempRoot(Set<Path> roots, String raw) {
        try {
            roots.add(Path.of(raw).toAbsolutePath().normalize());
        } catch (InvalidPathException e) {
            log.debug("忽略无效临时目录配置 ({}): {}", raw, e.getMessage());
        }
    }

    /**
     * 解析路径最近已存在父目录的真实路径并拼回尾部相对段，防止经由符号链接逃出临时目录
     */
    static Path resolveNearestReal(Path path) {
        // 沿父目录一路往上找，直到遇到真实存在的目录节点，沿途把尚不存在的子路径段先攒起来
        Path normalized = path.toAbsolutePath().normalize();
        List<Path> tail = new ArrayList<>();
        Path cursor = normalized;
        while (cursor != null && !Files.exists(cursor)) {
            Path name = cursor.getFileName();
            if (name == null) {
                return normalized;
            }
            tail.add(name);
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            return normalized;
        }

        // 把已存在祖先解析成真实路径（展开所有符号链接），再把尾部子路径按原序拼回去
        Path realBase;
        try {
            realBase = cursor.toRealPath();
        } catch (IOException e) {
            return null;
        }
        Path result = realBase;
        for (int i = tail.size() - 1; i >= 0; i--) {
            result = result.resolve(tail.get(i));
        }
        return result.normalize();
    }

    /**
     * 校验 URL 仅指向本机回环地址且不访问 Pilot 受保护的控制面或调试端口
     */
    static String validateLoopbackUrl(String token, Set<Integer> protectedPorts) {
        if (hasControlOrNullChar(token)) {
            return "URL 包含非法控制字符：" + token;
        }

        // 缺省协议补 http://，拒绝带 user:pass@ 的 URL 和非 http/https 协议（防 file:// / gopher://）
        String candidate = token.contains("://") ? token : "http://" + token;
        URI uri = parseUrl(candidate);
        if (uri == null) {
            return "URL 格式不合法：" + token;
        }
        if (uri.getUserInfo() != null) {
            return "URL 不能带用户信息";
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return "只支持 http/https";
        }

        // 仅放行本机回环地址，并拦截 Pilot 自身控制面/桌面调试端口防自调用或提权
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!LOOPBACK_HOSTS.contains(host)) {
            return "只允许访问本机地址（localhost / 127.0.0.1 / [::1]），外部网页请用 web_fetch：" + token;
        }
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
        if (protectedPorts.contains(port)) {
            return "禁止访问 Pilot 控制面或桌面调试端口（" + port + "）";
        }
        return null;
    }

    // 解析 URI；若因查询串含未编码字符（如方括号）报错，仅截取 ? / # 之前的基础地址再严格解析
    private static URI parseUrl(String candidate) {
        try {
            return URI.create(candidate);
        } catch (IllegalArgumentException e) {
            // 允许查询串包含未转义方括号（如 filter[status]=ok），但 scheme/authority 仍走严格 URI 解析
            int cut = findQueryOrFragmentStart(candidate);
            if (cut <= 0) {
                return null;
            }
            try {
                return URI.create(candidate.substring(0, cut));
            } catch (IllegalArgumentException invalidBase) {
                return null;
            }
        }
    }

    private static int findQueryOrFragmentStart(String text) {
        int q = text.indexOf('?');
        int hash = text.indexOf('#');
        if (q < 0) {
            return hash;
        }
        return hash < 0 ? q : Math.min(q, hash);
    }

    static boolean isNullDevice(String value) {
        return "/dev/null".equals(value) || "nul".equalsIgnoreCase(value);
    }

    static boolean isStdoutOrNull(String value) {
        return "-".equals(value) || isNullDevice(value);
    }

    // 检查是否含 ASCII 控制字符（含 \0/\r/\n/DEL），防止响应头或路径注入
    static boolean hasControlOrNullChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                return true;
            }
        }
        return false;
    }

    // 检查路径中是否夹带 ".." 父目录段
    static boolean hasParentTraversal(String value) {
        String normalized = value.replace('\\', '/');
        for (String seg : normalized.split("/")) {
            if ("..".equals(seg)) {
                return true;
            }
        }
        return false;
    }

    // 检查相对路径是否触及 .git / .pilot / .mcp.json 等受保护工作区元数据
    static boolean hasProtectedRelativeSegment(String value) {
        String normalized = value.replace('\\', '/');
        for (String seg : normalized.split("/")) {
            if (PROTECTED_RELATIVE_SEGMENTS.contains(seg.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    // 判断是否为 Unix 绝对路径、UNC 路径或 Windows 盘符路径（如 C:\...）
    static boolean isAbsoluteOrDrivePath(String value) {
        if (value.startsWith("/") || value.startsWith("\\")) {
            return true;
        }
        return value.length() >= 2 && Character.isLetter(value.charAt(0)) && value.charAt(1) == ':';
    }

    // 综合敏感文件、敏感目录和命令行凭据规则，判断目标路径是否禁止读写
    static boolean isSensitiveTarget(String path) {
        return SensitiveFileGuard.isSensitivePath(path) || SensitiveFileGuard.isSensitiveDirectory(path)
                || CommandRiskGuard.referencesSecretOrSensitiveFile(path);
    }
}
