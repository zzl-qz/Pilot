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
        // 先卡死协议、userinfo 和端口，防止靠 user@host 伪装目标或走 file/gopher 等非 HTTP 协议
        Checks.isTrue(uri != null, () -> new IOException("URL 不能为空"));
        String scheme = uri.getScheme();
        Checks.isTrue("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme),
                () -> new IOException("仅允许 HTTP(S)"));
        Checks.isTrue(
                uri.getRawUserInfo() == null && uri.getHost() != null && uri.getPort() != 0 && uri.getPort() <= 65535,
                () -> new IOException("URL 格式不允许"));

        // 剥掉 IPv6 方括号和 FQDN 末尾点号，拦住本机域名和八/十六进制混淆 IP
        String host = stripBrackets(uri.getHost()).toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        Checks.isTrue(!host.isEmpty(), () -> new IOException("URL 缺少主机名"));
        Checks.isTrue(!isBlockedHostname(host), () -> new IOException("禁止访问本机或内网地址"));
        Checks.isTrue(!isObfuscatedIpv4(host), () -> new IOException("禁止使用混淆数字 IP 地址"));

        // 主机本身就是字面量 IP 时立刻做网段检查（不放行 fake-ip）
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

    /**
     * 统一校验单个 IP 地址是否为公网地址；仅 DNS 解析结果允许放行本地代理的 fake-ip 网段
     */
    private static void validateAddress(InetAddress address, boolean allowProxyFakeIp) throws IOException {
        // 先借 JDK 标准方法挡掉通配、回环、链路本地、私网和多播地址
        Checks.isTrue(
                !(address.isAnyLocalAddress()
                        || address.isLoopbackAddress()
                        || address.isLinkLocalAddress()
                        || address.isSiteLocalAddress()
                        || address.isMulticastAddress()),
                () -> new IOException("禁止访问本机或内网地址"));

        // 再按 IPv4 / IPv6 字节逐段细查 JDK 没覆盖到的云元数据、CGNAT、文档和保留网段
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

    /**
     * 拦截所有非公网 IPv4 网段：0/8、10/8、127/8、多播及以上、CGNAT、169.254 云元数据、私网和文档保留段
     */
    private static void validateIpv4(byte[] bytes) throws IOException {
        int first = bytes[0] & 0xFF;
        int second = bytes[1] & 0xFF;
        int third = bytes[2] & 0xFF;

        // 挡掉 0.x、10.x、127.x 以及 224.0.0.0 以上的多播/保留段
        Checks.isTrue(first != 0 && first != 10 && first != 127 && first < 224,
                () -> new IOException("禁止访问本机或保留地址"));
        // 挡掉运营商内网 CGNAT（100.64.0.0/10）和云厂商元数据接口（169.254.0.0/16）
        Checks.isTrue(!(first == 100 && (second & 0xC0) == 64),
                () -> new IOException("禁止访问保留或运营商内网地址"));
        Checks.isTrue(!(first == 169 && second == 254),
                () -> new IOException("禁止访问链路本地或云元数据地址"));

        // 挡掉常见内网段（172.16/12、192.168/16）以及基准测试/文档示例保留段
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

    /**
     * 拦截 IPv6 内网、链路本地、NAT64、丢弃网段，并把 IPv4 映射地址拆出低 4 字节复检防绕过
     */
    private static void validateIpv6(byte[] bytes) throws IOException {
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;

        // 依次挡掉 IPv6 内网 ULA（fc00::/7）、链路本地（fe80::/10）、NAT64（64:ff9b::/96）与丢弃网段（100::/64）
        Checks.isTrue((b0 & 0xFE) != 0xFC, () -> new IOException("禁止访问 IPv6 ULA 内网地址"));
        Checks.isTrue(!(b0 == 0xFE && (b1 & 0xC0) == 0x80), () -> new IOException("禁止访问 IPv6 链路本地地址"));
        Checks.isTrue(!(b0 == 0x00 && b1 == 0x64 && (bytes[2] & 0xFF) == 0xFF && (bytes[3] & 0xFF) == 0x9B),
                () -> new IOException("禁止访问 NAT64 保留地址"));
        Checks.isTrue(!(b0 == 0x01 && b1 == 0x00 && allZero(bytes, 2, 8)),
                () -> new IOException("禁止访问 IPv6 保留地址"));

        // 遇到 IPv4-mapped IPv6（::ffff:a.b.c.d）必须拆出内嵌 IPv4 再走一遍校验，防靠 IPv6 壳打内网
        if (allZero(bytes, 0, 10) && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
            validateIpv4(new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]});
        }
    }

    /**
     * 拦截 localhost、.local、.internal 和 GCP 元数据域名
     */
    private static boolean isBlockedHostname(String host) {
        return host.equals("localhost")
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal")
                || host.equals("metadata.goog");
    }

    /**
     * 判断字节数组 [from, to) 区间是否全为 0
     */
    private static boolean allZero(byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * 剥掉 IPv6 字面量外层的方括号以及 %zone 网卡后缀
     */
    private static String stripBrackets(String host) {
        String trimmed = host.strip();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        int zone = trimmed.indexOf('%');
        return zone >= 0 ? trimmed.substring(0, zone) : trimmed;
    }

    /**
     * 判断主机字符串是不是 IPv6（含冒号）或标准四段十进制 IPv4 字面量
     */
    private static boolean isIpLiteral(String host) {
        // 合法域名里绝不会出现冒号，带冒号的一律按 IPv6 字面量看
        if (host.indexOf(':') >= 0) {
            return true;
        }

        // 标准 IPv4 必须是 4 段 1~3 位纯数字，不接受少段或非数字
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

    /**
     * 拦截单整数 IP（如 2130706433）、十六进制（0x7f000001）、少段简写与八进制段（0177.0.0.1），防 SSRF 绕过
     */
    private static boolean isObfuscatedIpv4(String host) {
        if (host.matches("[0-9]+") || host.matches("0x[0-9a-f]+")) return true;
        String[] parts = host.split("\\.", -1);
        if (parts.length < 2 || parts.length > 4) return false;
        boolean hasWeirdSegment = parts.length < 4;
        for (String part : parts) {
            if (part.matches("0x[0-9a-f]+") || part.matches("0[0-7]+")) {
                hasWeirdSegment = true;
            } else if (!part.matches("[0-9]+")) {
                return false;
            }
        }
        return hasWeirdSegment;
    }
}
