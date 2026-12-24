package com.pilot.core.util;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * HTTP(S) 来源（origin）规范化与本机回环主机判定等无状态 URL 工具
 */
public final class Urls {

    private Urls() {
    }

    /**
     * 提取标准 scheme://host[:port]（省略 HTTP 80 / HTTPS 443 默认端口）；非法或非 HTTP(S) 返回 null
     */
    public static String originOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }

        // 解析 URI 并只认 http/https 协议及非空主机名，统一转小写
        try {
            URI uri = new URI(raw.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return null;
            }
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (host.isEmpty()) {
                return null;
            }

            // 省略标准默认端口（80/443），保证同一站点的 origin 字符串唯一可比
            int port = uri.getPort();
            boolean defaultPort = port < 0
                    || ("http".equals(scheme) && port == 80)
                    || ("https".equals(scheme) && port == 443);
            return scheme + "://" + host + (defaultPort ? "" : ":" + port);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /**
     * 判定主机名是否严格属于本机回环地址（localhost / *.localhost / 127.x.y.z / ::1）
     */
    public static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String normalized = host.strip().toLowerCase(Locale.ROOT);
        return normalized.equals("localhost")
                || normalized.endsWith(".localhost")
                || normalized.equals("127.0.0.1")
                || normalized.equals("[::1]")
                || normalized.equals("::1")
                || normalized.matches("127\\.\\d+\\.\\d+\\.\\d+");
    }
}
