package com.pilot.core.http;

import com.pilot.kit.util.Checks;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;

/**
 * 公共 HTTP(S) URL 安全校验：防止 SSRF 访问回环、内网、链路本地、云元数据及保留网段
 */
public final class PublicHttpUrls {

    private PublicHttpUrls() {
    }

    /**
     * 离线安全的静态校验：检查协议、端口、主机名及字面量 IP（不触发 DNS 查询）
     */
    public static void validateStatic(URI uri) throws IOException {
        Checks.isTrue(uri != null, () -> new IOException("URL 不能为空"));
        String scheme = uri.getScheme();
        Checks.isTrue("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme),
                () -> new IOException("仅允许 HTTP(S)"));
        Checks.isTrue(
                uri.getRawUserInfo() == null && uri.getHost() != null && uri.getPort() != 0 && uri.getPort() <= 65535,
                () -> new IOException("URL 格式不允许"));

        String host = stripBrackets(uri.getHost()).toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        Checks.isTrue(!host.isEmpty(), () -> new IOException("URL 缺少主机名"));
        Checks.isTrue(!isBlockedHostname(host), () -> new IOException("禁止访问本机或内网地址"));
        Checks.isTrue(!isObfuscatedIpv4(host), () -> new IOException("禁止使用混淆数字 IP 地址"));

        if (isIpLiteral(host)) {
            validateAddress(InetAddress.getByName(host));
        }
    }

    /**
     * 完整校验：在静态校验基础上解析 DNS，校验全部返回 IP 是否均为公网地址
     */
    public static void validate(URI uri) throws IOException {
        validateStatic(uri);
        String host = stripBrackets(uri.getHost());
        for (InetAddress address : InetAddress.getAllByName(host)) {
            validateResolvedAddress(address);
        }
    }

    /**
     * 字面量 IP 的校验：198.18.0.0/15 照旧拒绝，不放行基准测试网段
     */
    public static void validateAddress(InetAddress address) throws IOException {
        validateAddress(address, false);
    }

    /**
     * DNS 解析结果的校验：放行 198.18.0.0/15，兼容 Clash / Surge 等本地代理的 fake-ip 模式
     */
    public static void validateResolvedAddress(InetAddress address) throws IOException {
        validateAddress(address, true);
    }

    private static void validateAddress(InetAddress address, boolean allowProxyFakeIp) throws IOException {
        Checks.isTrue(
                !(address.isAnyLocalAddress()
                        || address.isLoopbackAddress()
                        || address.isLinkLocalAddress()
                        || address.isSiteLocalAddress()
                        || address.isMulticastAddress()),
                () -> new IOException("禁止访问本机或内网地址"));

        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            if (allowProxyFakeIp && isProxyFakeIp(bytes)) {
                return;
            }
            validateIpv4(bytes);
            return;
        }
        if (bytes.length == 16) {
            validateIpv6(bytes);
        }
    }

    // RFC 2544 基准测试网段 198.18.0.0/15，本地代理 fake-ip 的默认返回段
    private static boolean isProxyFakeIp(byte[] bytes) {
        return (bytes[0] & 0xFF) == 198 && (bytes[1] & 0xFE) == 18;
    }

    private static void validateIpv4(byte[] bytes) throws IOException {
        int first = bytes[0] & 0xFF;
        int second = bytes[1] & 0xFF;
        int third = bytes[2] & 0xFF;
        Checks.isTrue(first != 0 && first != 10 && first != 127 && first < 224,
                () -> new IOException("禁止访问本机或保留地址"));
        Checks.isTrue(!(first == 100 && (second & 0xC0) == 64),
                () -> new IOException("禁止访问保留或运营商内网地址"));
        Checks.isTrue(!(first == 169 && second == 254),
                () -> new IOException("禁止访问链路本地或云元数据地址"));
        Checks.isTrue(!(first == 172 && (second & 0xF0) == 16),
                () -> new IOException("禁止访问内网地址"));
        Checks.isTrue(!(first == 192 && second == 168),
                () -> new IOException("禁止访问内网地址"));
        Checks.isTrue(!(first == 198 && (second & 0xFE) == 18),
                () -> new IOException("禁止访问基准测试保留网段地址"));
        Checks.isTrue(
                !((first == 192 && second == 0 && (third == 0 || third == 2))
                        || (first == 198 && second == 51 && third == 100)
                        || (first == 203 && second == 0 && third == 113)),
                () -> new IOException("禁止访问保留网段地址"));
    }

    private static void validateIpv6(byte[] bytes) throws IOException {
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        // IPv6 ULA fc00::/7
        Checks.isTrue((b0 & 0xFE) != 0xFC, () -> new IOException("禁止访问 IPv6 ULA 内网地址"));
        // IPv6 link-local fe80::/10
        Checks.isTrue(!(b0 == 0xFE && (b1 & 0xC0) == 0x80), () -> new IOException("禁止访问 IPv6 链路本地地址"));
        // NAT64 64:ff9b::/96 & 64:ff9b:1::/48
        Checks.isTrue(!(b0 == 0x00 && b1 == 0x64 && (bytes[2] & 0xFF) == 0xFF && (bytes[3] & 0xFF) == 0x9B),
                () -> new IOException("禁止访问 NAT64 保留地址"));
        // Discard 100::/64
        Checks.isTrue(!(b0 == 0x01 && b1 == 0x00 && allZero(bytes, 2, 8)),
                () -> new IOException("禁止访问 IPv6 保留地址"));
        // IPv4-mapped IPv6 ::ffff:a.b.c.d
        if (allZero(bytes, 0, 10) && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
            validateIpv4(new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]});
        }
    }

    private static boolean isBlockedHostname(String host) {
        return host.equals("localhost")
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal")
                || host.equals("metadata.goog");
    }

    private static boolean allZero(byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static String stripBrackets(String host) {
        String trimmed = host.strip();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        int zone = trimmed.indexOf('%');
        return zone >= 0 ? trimmed.substring(0, zone) : trimmed;
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3 || !part.chars().allMatch(Character::isDigit)) {
                return false;
            }
        }
        return true;
    }

    // 拦截单整数 IP（如 2130706433）、十六进制（0x7f000001）与八进制段（0177.0.0.1）
    private static boolean isObfuscatedIpv4(String host) {
        if (host.matches("[0-9]+") || host.matches("0x[0-9a-f]+")) {
            return true;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length >= 2 && parts.length <= 4) {
            boolean allNumericLike = true;
            boolean hasWeirdSegment = parts.length < 4;
            for (String part : parts) {
                if (part.matches("0x[0-9a-f]+")) {
                    hasWeirdSegment = true;
                } else if (part.matches("0[0-7]+")) {
                    hasWeirdSegment = true;
                } else if (!part.matches("[0-9]+")) {
                    allNumericLike = false;
                    break;
                }
            }
            return allNumericLike && hasWeirdSegment;
        }
        return false;
    }
}
