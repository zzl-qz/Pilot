package com.pilot.server.run;

import java.util.Locale;

/**
 * `/boost` 深度推理模式解析器：显式激活多假设对照验证、对抗审查强化、高推理力度与假设-证据账本。
 */
public record BoostMode(boolean active, String goal) {
    private static final String PREFIX = "/boost";

    public static BoostMode parse(String rawInput) {
        if (rawInput == null) {
            return new BoostMode(false, "");
        }
        String trimmed = rawInput.strip();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.equals(PREFIX)) {
            return new BoostMode(true, "");
        }
        if (lower.startsWith(PREFIX) && trimmed.length() > PREFIX.length()
            && Character.isWhitespace(trimmed.charAt(PREFIX.length()))) {
            return new BoostMode(true, trimmed.substring(PREFIX.length()).strip());
        }
        return new BoostMode(false, "");
    }
}
