package com.pilot.core.browser;

import lombok.Getter;

import java.util.Locale;

/**
 * 浏览器主机白名单/黑名单模式解析与匹配助手（精确主机、{@code *.domain}、RFC1918 CIDR 与前缀通配）
 */
final class BrowserHostPatternMatcher {

    private static final int IPV4_OCTET_COUNT = 4;
    private static final int MAX_OCTET = 255;

    private BrowserHostPatternMatcher() {
    }

    static boolean isValidPrivateLanCidr(String token) {
        return parsePrivateLanCidr(token) != null;
    }

    static boolean isValidPrivateLanWildcard(String token) {
        return parsePrivateLanWildcard(token) != null;
    }

    // 按规则形态分发匹配：裸 * -> *.domain -> CIDR 网段 -> IPv4 前缀通配 -> 精确主机相等
    static boolean matchesPattern(String rawPattern, String rawHost, boolean allowWildcardAll) {
        String pattern = rawPattern == null ? "" : rawPattern.strip().toLowerCase(Locale.ROOT);
        String host = BrowserHostPolicy.normalizeHost(rawHost);
        if (pattern.isEmpty() || host.isEmpty()) {
            return false;
        }

        // 裸 * 只在允许全匹配时生效（例如黑名单可以写 *，但私网白名单不吃裸 *）
        if ("*".equals(pattern)) {
            return allowWildcardAll;
        }
        if (pattern.startsWith("*.")) {
            String base = BrowserHostPolicy.normalizeHost(pattern.substring(2));
            return !base.isEmpty() && (host.equals(base) || host.endsWith("." + base));
        }

        // 带斜杠走 CIDR，末尾 .* 走 IPv4 前缀通配，其余按精确主机名比对
        if (pattern.contains("/")) {
            return matchesCidr(pattern, host, allowWildcardAll);
        }
        return pattern.endsWith(".*") ? matchesIpv4Wildcard(pattern, host, allowWildcardAll)
                : BrowserHostPolicy.normalizeHost(pattern).equals(host);
    }

    // 校验域名总长（<=253）及各分段是否符合 RFC 主机名字符规范
    static boolean isValidHostname(String host) {
        if (host == null || host.isEmpty() || host.length() > 253) {
            return false;
        }
        for (String label : host.split("\\.", -1)) {
            if (!isValidHostLabel(label)) {
                return false;
            }
        }
        return true;
    }

    // 严格解析非负十进制整数段：拒前导零（如 010 会被部分解析器当八进制）、非数字与越界值
    static int parseStrictDecimal(String part, int maxValue) {
        if (part == null || part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.charAt(0) == '0')) {
            return -1;
        }
        int parsed = 0;
        for (int index = 0; index < part.length(); index++) {
            char ch = part.charAt(index);
            if (ch < '0' || ch > '9') {
                return -1;
            }
            parsed = parsed * 10 + (ch - '0');
        }
        return parsed <= maxValue ? parsed : -1;
    }

    // 判断 IPv4 前两段是否落入 RFC1918 私有网段（10/8、172.16-31/12、192.168/16）
    static boolean isPrivateLanOctets(int firstOctet, int secondOctet) {
        return firstOctet == 10 || (firstOctet == 172 && secondOctet >= 16 && secondOctet <= 31)
                || (firstOctet == 192 && secondOctet == 168);
    }

    // 判断 IPv4 主机是否落入指定 CIDR 网段（白名单只认私网 CIDR，黑名单允许任意宽网段）
    private static boolean matchesCidr(String pattern, String host, boolean allowBroadRange) {
        int[] hostOctets = BrowserHostPolicy.parseStrictIpv4(host);
        if (hostOctets == null) {
            return false;
        }
        CidrBlock block = allowBroadRange ? parseAnyIpv4Cidr(pattern) : parsePrivateLanCidr(pattern);
        return block != null && (toUnsignedIpv4(hostOctets) & block.getMask()) == block.getNetwork();
    }

    // 判断 IPv4 主机前 N 段是否匹配前缀通配规则（如 192.168.1.*）
    private static boolean matchesIpv4Wildcard(String pattern, String host, boolean allowBroadRange) {
        int[] hostOctets = BrowserHostPolicy.parseStrictIpv4(host);
        if (hostOctets == null) {
            return false;
        }

        // 先按白/黑名单严格度解析合法前缀，再逐段比对前几个八位组
        int[] prefix = allowBroadRange ? parseAnyIpv4Wildcard(pattern) : parsePrivateLanWildcard(pattern);
        if (prefix == null) {
            return false;
        }
        for (int index = 0; index < prefix.length; index++) {
            if (hostOctets[index] != prefix[index]) {
                return false;
            }
        }
        return true;
    }

    // 解析并校验私网 CIDR：要求前缀长度 >=8，且整个网段起止地址完全落在同一个 RFC1918 私网段内（防 192.168.0.0/8 越界）
    private static CidrBlock parsePrivateLanCidr(String token) {
        CidrBlock block = parseAnyIpv4Cidr(token);
        if (block == null || block.getPrefixLength() < 8) {
            return null;
        }

        // 同时取出网段首地址和广播尾地址的前两段，确认首尾都在同一私网段才算安全
        int startFirst = (int) ((block.getNetwork() >>> 24) & 0xFF);
        int startSecond = (int) ((block.getNetwork() >>> 16) & 0xFF);
        int endFirst = (int) ((block.getBroadcast() >>> 24) & 0xFF);
        int endSecond = (int) ((block.getBroadcast() >>> 16) & 0xFF);
        boolean inSameRfc1918 = (startFirst == 10 && endFirst == 10)
                || (startFirst == 172 && endFirst == 172 && startSecond >= 16 && startSecond <= 31 && endSecond >= 16
                        && endSecond <= 31)
                || (startFirst == 192 && endFirst == 192 && startSecond == 168 && endSecond == 168);
        return inSameRfc1918 ? block : null;
    }

    // 解析任意合法的 IPv4 CIDR（a.b.c.d/len），算出网络号、广播地址和 32 位无符号掩码
    private static CidrBlock parseAnyIpv4Cidr(String token) {
        int slash = token == null ? -1 : token.indexOf('/');
        if (slash <= 0 || slash != token.lastIndexOf('/')) {
            return null;
        }
        int[] octets = BrowserHostPolicy.parseStrictIpv4(token.substring(0, slash));
        int prefixLength = octets == null ? -1 : parseStrictDecimal(token.substring(slash + 1), 32);
        if (prefixLength < 0) {
            return null;
        }
        long mask = prefixLength == 0 ? 0L : (0xFFFFFFFFL << (32 - prefixLength)) & 0xFFFFFFFFL;
        long network = toUnsignedIpv4(octets) & mask;
        return new CidrBlock(network, network | (~mask & 0xFFFFFFFFL), mask, prefixLength);
    }

    // 仅放行严格限定在 RFC1918 私网内的前缀通配（如 10.*、172.16.*、192.168.1.*）
    private static int[] parsePrivateLanWildcard(String token) {
        int[] prefix = parseAnyIpv4Wildcard(token);
        if (prefix == null) {
            return null;
        }
        boolean valid = prefix[0] == 10 || (prefix.length >= 2 && isPrivateLanOctets(prefix[0], prefix[1]));
        return valid ? prefix : null;
    }

    // 解析任意 1..3 段 IPv4 前缀通配（如 192.168.* -> [192, 168]）
    private static int[] parseAnyIpv4Wildcard(String token) {
        if (token == null || !token.endsWith(".*") || token.length() <= 2) {
            return null;
        }

        // 剥掉末尾 .* 后按点拆分，要求 1..3 段且每段都是 0..255 的规范十进制数
        String[] parts = token.substring(0, token.length() - 2).split("\\.", -1);
        if (parts.length < 1 || parts.length >= IPV4_OCTET_COUNT) {
            return null;
        }
        int[] prefix = new int[parts.length];
        for (int index = 0; index < parts.length; index++) {
            int parsedOctet = parseStrictDecimal(parts[index], MAX_OCTET);
            if (parsedOctet < 0) {
                return null;
            }
            prefix[index] = parsedOctet;
        }
        return prefix;
    }

    // 把 4 段 IPv4 拼成无符号 32 位整数（用 long 避免符号位干扰位运算）
    private static long toUnsignedIpv4(int[] octets) {
        return ((long) octets[0] << 24) | ((long) octets[1] << 16) | ((long) octets[2] << 8) | octets[3];
    }

    // 校验单个 DNS 标签（1..63 字符、仅小写字母/数字/连字符、首尾不能是连字符）
    private static boolean isValidHostLabel(String label) {
        if (label.isEmpty() || label.length() > 63 || label.charAt(0) == '-'
                || label.charAt(label.length() - 1) == '-') {
            return false;
        }
        for (int index = 0; index < label.length(); index++) {
            char ch = label.charAt(index);
            if (!((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '-')) {
                return false;
            }
        }
        return true;
    }

    @Getter
    private static class CidrBlock {
        private final long network;
        private final long broadcast;
        private final long mask;
        private final int prefixLength;

        CidrBlock(long network, long broadcast, long mask, int prefixLength) {
            this.network = network;
            this.broadcast = broadcast;
            this.mask = mask;
            this.prefixLength = prefixLength;
        }
    }
}
