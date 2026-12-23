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

    static boolean matchesPattern(String rawPattern, String rawHost, boolean allowWildcardAll) {
        String pattern = rawPattern == null ? "" : rawPattern.strip().toLowerCase(Locale.ROOT);
        String host = BrowserHostPolicy.normalizeHost(rawHost);
        if (pattern.isEmpty() || host.isEmpty()) {
            return false;
        }
        if ("*".equals(pattern)) {
            return allowWildcardAll;
        }
        if (pattern.startsWith("*.")) {
            String base = BrowserHostPolicy.normalizeHost(pattern.substring(2));
            return !base.isEmpty() && (host.equals(base) || host.endsWith("." + base));
        }
        if (pattern.contains("/")) {
            return matchesCidr(pattern, host, allowWildcardAll);
        }
        return pattern.endsWith(".*") ? matchesIpv4Wildcard(pattern, host, allowWildcardAll)
                : BrowserHostPolicy.normalizeHost(pattern).equals(host);
    }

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

    static boolean isPrivateLanOctets(int firstOctet, int secondOctet) {
        return firstOctet == 10 || (firstOctet == 172 && secondOctet >= 16 && secondOctet <= 31)
                || (firstOctet == 192 && secondOctet == 168);
    }

    private static boolean matchesCidr(String pattern, String host, boolean allowBroadRange) {
        int[] hostOctets = BrowserHostPolicy.parseStrictIpv4(host);
        if (hostOctets == null) {
            return false;
        }
        CidrBlock block = allowBroadRange ? parseAnyIpv4Cidr(pattern) : parsePrivateLanCidr(pattern);
        return block != null && (toUnsignedIpv4(hostOctets) & block.getMask()) == block.getNetwork();
    }

    private static boolean matchesIpv4Wildcard(String pattern, String host, boolean allowBroadRange) {
        int[] hostOctets = BrowserHostPolicy.parseStrictIpv4(host);
        if (hostOctets == null) {
            return false;
        }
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

    private static CidrBlock parsePrivateLanCidr(String token) {
        CidrBlock block = parseAnyIpv4Cidr(token);
        if (block == null || block.getPrefixLength() < 8) {
            return null;
        }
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

    private static int[] parsePrivateLanWildcard(String token) {
        int[] prefix = parseAnyIpv4Wildcard(token);
        if (prefix == null) {
            return null;
        }
        boolean valid = prefix[0] == 10 || (prefix.length >= 2 && isPrivateLanOctets(prefix[0], prefix[1]));
        return valid ? prefix : null;
    }

    private static int[] parseAnyIpv4Wildcard(String token) {
        if (token == null || !token.endsWith(".*") || token.length() <= 2) {
            return null;
        }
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

    private static long toUnsignedIpv4(int[] octets) {
        return ((long) octets[0] << 24) | ((long) octets[1] << 16) | ((long) octets[2] << 8) | octets[3];
    }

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
