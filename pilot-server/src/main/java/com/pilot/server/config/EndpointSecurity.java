package com.pilot.server.config;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * 出站端点同源校验与云元数据地址防护工具，供模型、MCP、搜索等外部集成复用。
 */
public final class EndpointSecurity {

    private static final Set<String> METADATA_HOSTS = Set.of("169.254.169.254", "169.254.170.2", "fd00:ec2::254",
        "metadata.google.internal", "metadata.goog", "metadata"); // 常见云厂商实例元数据主机集合

    private EndpointSecurity() {
    }

    /** 判断主机名或 IP 是否属于云厂商实例元数据地址 */
    public static boolean isCloudMetadataHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        // 同一个地址可能带方括号，域名末尾也能带点，先统一写法再比对。
        String normalized = host.strip().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        int end = normalized.length();
        while (end > 0 && normalized.charAt(end - 1) == '.') {
            end--;
        }
        if (end != normalized.length()) {
            normalized = normalized.substring(0, end);
        }
        return METADATA_HOSTS.contains(normalized) || normalized.startsWith("169.254.");
    }

    /** 判断原始 URL 的目标主机是否指向云元数据地址 */
    public static boolean isCloudMetadataUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            return isCloudMetadataHost(URI.create(rawUrl.strip()).getHost());
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    /** 判断两个 URL 是否同源（协议、主机与有效端口一致） */
    public static boolean sameOrigin(String left, String right) {
        if (left == null || right == null || left.isBlank() || right.isBlank()) {
            return false;
        }
        try {
            URI a = URI.create(left.strip());
            URI b = URI.create(right.strip());
            return a.getScheme() != null && b.getScheme() != null && a.getHost() != null && b.getHost() != null
                && a.getScheme().equalsIgnoreCase(b.getScheme()) && a.getHost().equalsIgnoreCase(b.getHost())
                && port(a) == port(b);
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    /** 判断两个 URL 是否同源或同时为空白 */
    public static boolean sameOriginOrBothBlank(String left, String right) {
        boolean leftBlank = left == null || left.isBlank();
        boolean rightBlank = right == null || right.isBlank();
        if (leftBlank && rightBlank) {
            return true;
        }
        return !leftBlank && !rightBlank && sameOrigin(left, right);
    }

    /** 地址没写端口时按协议补齐，这样省略默认端口也能比到一起。 */
    private static int port(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        if ("https".equalsIgnoreCase(uri.getScheme())) {
            return 443;
        }
        return "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
    }
}
