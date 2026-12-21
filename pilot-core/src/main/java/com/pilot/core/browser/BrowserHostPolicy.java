// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.browser;

import java.util.Locale;

import com.pilot.core.util.Urls;

/**
 * 浏览器主机与 IP 安全策略：识别 RFC1918 私有局域网、硬拦截云元数据/链路本地/公网裸 IP，并统一白名单/黑名单匹配。
 */
public final class BrowserHostPolicy {
    private static final int IPV4_OCTET_COUNT = 4;
    private static final int MAX_OCTET = 255;

    private BrowserHostPolicy() {
    }

    /**
     * 规范化主机名（去空白、小写、剥离方括号与尾点）。
     *
     * <pre>{@code
     * BrowserHostPolicy.normalizeHost(" [192.168.1.130]. "); // => "192.168.1.130"
     * }</pre>
     */
    public static String normalizeHost(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String host = raw.strip().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]") && host.length() >= 2) {
            host = host.substring(1, host.length() - 1);
        }
        int end = host.length();
        while (end > 0 && host.charAt(end - 1) == '.') {
            end--;
        }
        return host.substring(0, end);
    }

    /**
     * 严格解析规范十进制 IPv4（拒绝前导零与越界八位组），非法返回 {@code null}。
     *
     * <pre>{@code
     * BrowserHostPolicy.parseStrictIpv4("192.168.1.130"); // => [192, 168, 1, 130]
     * }</pre>
     */
    public static int[] parseStrictIpv4(String raw) {
        String host = normalizeHost(raw);
        String[] parts = host.isEmpty() ? new String[0] : host.split("\\.", -1);
        if (parts.length != IPV4_OCTET_COUNT) {
            return null;
        }
        int[] octets = new int[IPV4_OCTET_COUNT];
        for (int index = 0; index < IPV4_OCTET_COUNT; index++) {
            int parsedOctet = BrowserHostPatternMatcher.parseStrictDecimal(parts[index], MAX_OCTET);
            if (parsedOctet < 0) {
                return null;
            }
            octets[index] = parsedOctet;
        }
        return octets;
    }

    /**
     * 是否为 RFC1918 私有局域网 IPv4（{@code 10/8}、{@code 172.16/12}、{@code 192.168/16}）。
     *
     * <pre>{@code
     * BrowserHostPolicy.isPrivateLanIpv4("192.168.1.130"); // => true
     * }</pre>
     */
    public static boolean isPrivateLanIpv4(String rawHost) {
        int[] octets = parseStrictIpv4(rawHost);
        return octets != null && BrowserHostPatternMatcher.isPrivateLanOctets(octets[0], octets[1]);
    }

    /**
     * 是否为必须始终硬拦截的云元数据、链路本地、未指定网段或 IPv4 映射 IPv6 地址。
     *
     * <pre>{@code
     * BrowserHostPolicy.isLinkLocalOrMetadataHost("169.254.169.254"); // => true
     * }</pre>
     */
    public static boolean isLinkLocalOrMetadataHost(String rawHost) {
        String host = stripZoneId(normalizeHost(rawHost));
        if (host.isEmpty()) {
            return false;
        }
        int[] octets = parseStrictIpv4(host);
        if (octets != null) {
            return (octets[0] == 169 && octets[1] == 254) || octets[0] == 0;
        }
        return host.contains(":") && (isIpv6LinkLocal(host) || isIpv4MappedOrTranslatedIpv6(host) || "::".equals(host));
    }

    /**
     * 是否为裸 IP 字面量（IPv4、IPv6 或八进制/十六进制/整数混淆 IP）。
     *
     * <pre>{@code
     * BrowserHostPolicy.isBareIpAddress("93.184.216.34"); // => true
     * }</pre>
     */
    public static boolean isBareIpAddress(String rawHost) {
        String host = stripZoneId(normalizeHost(rawHost));
        return !host.isEmpty() && (parseStrictIpv4(host) != null || host.contains(":") || isNumericObfuscatedIp(host));
    }

    /**
     * 是否为任何策略下均禁止放行的硬红线主机（云元数据、链路本地、公网裸 IP 或混淆 IP）。
     *
     * <pre>{@code
     * BrowserHostPolicy.isHardBlockedHost("169.254.169.254"); // => true
     * }</pre>
     */
    public static boolean isHardBlockedHost(String rawHost) {
        String host = normalizeHost(rawHost);
        return host.isEmpty() || isLinkLocalOrMetadataHost(host)
            || (isBareIpAddress(host) && !Urls.isLoopbackHost(host) && !isPrivateLanIpv4(host));
    }

    /**
     * 判断白名单条目是否为合法的 RFC1918 CIDR（整个网段必须严格落入同一私网段）。
     *
     * <pre>{@code
     * BrowserHostPolicy.isValidPrivateLanCidr("192.168.1.0/24"); // => true
     * }</pre>
     */
    public static boolean isValidPrivateLanCidr(String token) {
        return BrowserHostPatternMatcher.isValidPrivateLanCidr(token);
    }

    /**
     * 判断白名单条目是否为合法的 RFC1918 前缀通配（如 {@code 192.168.1.*}）。
     *
     * <pre>{@code
     * BrowserHostPolicy.isValidPrivateLanWildcard("192.168.1.*"); // => true
     * }</pre>
     */
    public static boolean isValidPrivateLanWildcard(String token) {
        return BrowserHostPatternMatcher.isValidPrivateLanWildcard(token);
    }

    /**
     * 校验单个放行主机清单条目是否安全合法（供 {@code BrowserSettings#normalizeAllowHosts} 复用）。
     *
     * <pre>{@code
     * BrowserHostPolicy.sanitizeAllowHostToken("192.168.1.0/24"); // => "192.168.1.0/24"
     * }</pre>
     */
    public static String sanitizeAllowHostToken(String raw) {
        String token = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (token.isEmpty()) {
            return null;
        }
        if ("*".equals(token) || isValidPrivateLanCidr(token) || isValidPrivateLanWildcard(token)) {
            return token;
        }
        if (token.startsWith("*.")) {
            String base = normalizeHost(token.substring(2));
            return !base.isEmpty() && !isBareIpAddress(base) && BrowserHostPatternMatcher.isValidHostname(base)
                ? "*." + base : null;
        }
        String host = normalizeHost(token);
        return !host.isEmpty() && !isHardBlockedHost(host) && BrowserHostPatternMatcher.isValidHostname(host) ? host
            : null;
    }

    /**
     * 判断私有局域网 IPv4 是否在显式白名单/黑名单策略下放行（deny 始终优先，裸 {@code *} 不放行私网）。
     *
     * <pre>{@code
     * BrowserHostPolicy.isPrivateLanHostAllowedByRules("192.168.1.130", "192.168.1.0/24", ""); // => true
     * }</pre>
     */
    public static boolean isPrivateLanHostAllowedByRules(String rawHost, String allowList, String denyList) {
        String host = normalizeHost(rawHost);
        return isPrivateLanIpv4(host) && !matchesAnyPattern(denyList, host, true)
            && matchesAnyPattern(allowList, host, false);
    }

    /**
     * 判断主机是否命中逗号/空白分隔的规则清单；{@code allowWildcardAll} 控制裸 {@code *} 是否生效。
     *
     * <pre>{@code
     * BrowserHostPolicy.matchesAnyPattern("*.example.com", "api.example.com", true); // => true
     * }</pre>
     */
    public static boolean matchesAnyPattern(String rawList, String rawHost, boolean allowWildcardAll) {
        String host = normalizeHost(rawHost);
        if (rawList == null || rawList.isBlank() || host.isEmpty()) {
            return false;
        }
        for (String token : rawList.split("[\\s,，]+")) {
            if (!token.isBlank() && BrowserHostPatternMatcher.matchesPattern(token, host, allowWildcardAll)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断模式列表中是否存在针对该主机的有效放行项（硬红线主机始终拒绝，私网 IP 忽略裸 {@code *}）。
     *
     * <pre>{@code
     * BrowserHostPolicy.isAllowedByPatterns(List.of("192.168.1.0/24"), "192.168.1.130"); // => true
     * }</pre>
     */
    public static boolean isAllowedByPatterns(Iterable<String> patterns, String rawHost) {
        String host = normalizeHost(rawHost);
        if (host.isEmpty() || isHardBlockedHost(host) || patterns == null) {
            return false;
        }
        boolean allowWildcardAll = !isPrivateLanIpv4(host);
        for (String pattern : patterns) {
            if (BrowserHostPatternMatcher.matchesPattern(pattern, host, allowWildcardAll)) {
                return true;
            }
        }
        return false;
    }

    private static String stripZoneId(String host) {
        int pct = host.indexOf('%');
        return pct >= 0 ? host.substring(0, pct) : host;
    }

    private static boolean isIpv6LinkLocal(String host) {
        int colon = host.indexOf(':');
        if (colon <= 0 || colon > 4) {
            return false;
        }
        int groupValue = parseHexGroup(host.substring(0, colon));
        return groupValue >= 0xFE80 && groupValue <= 0xFEBF;
    }

    private static boolean isIpv4MappedOrTranslatedIpv6(String host) {
        return host.contains(":ffff:") || host.startsWith("64:ff9b:") || host.startsWith("0064:ff9b:");
    }

    private static int parseHexGroup(String group) {
        int value = 0;
        for (int index = 0; index < group.length(); index++) {
            int digit = Character.digit(group.charAt(index), 16);
            if (digit < 0) {
                return -1;
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    private static boolean isNumericObfuscatedIp(String host) {
        String[] labels = host.split("\\.", -1);
        if (labels.length == 0 || labels.length > IPV4_OCTET_COUNT) {
            return false;
        }
        for (String label : labels) {
            if (!isNumericIpLabel(label)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isNumericIpLabel(String label) {
        if (label.isEmpty()) {
            return false;
        }
        boolean hex = label.startsWith("0x");
        int start = hex ? 2 : 0;
        int radix = hex ? 16 : 10;
        if (start >= label.length()) {
            return false;
        }
        for (int index = start; index < label.length(); index++) {
            if (Character.digit(label.charAt(index), radix) < 0) {
                return false;
            }
        }
        return true;
    }
}
