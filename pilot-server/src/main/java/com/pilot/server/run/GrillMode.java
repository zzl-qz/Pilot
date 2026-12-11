package com.pilot.server.run;

import java.util.Locale;

/**
 * `/grill-me` 开工前结构化逐题追问模式：
 * 激活期间在运行时强锁只读工具，强制通过 `ask_user` 一次一题带推荐项收敛关键决策后再解锁实施。
 */
public record GrillMode(boolean active, String topic) {
    private static final String PREFIX = "/grill-me";

    public static GrillMode parse(String rawInput, String skill) {
        if ("plan-interview".equalsIgnoreCase(skill == null ? "" : skill.strip())) {
            return new GrillMode(true, rawInput == null ? "" : rawInput.strip());
        }
        if (rawInput == null) {
            return new GrillMode(false, "");
        }
        String trimmed = rawInput.strip();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.equals(PREFIX)) {
            return new GrillMode(true, "");
        }
        if (lower.startsWith(PREFIX) && trimmed.length() > PREFIX.length()
            && Character.isWhitespace(trimmed.charAt(PREFIX.length()))) {
            return new GrillMode(true, trimmed.substring(PREFIX.length()).strip());
        }
        return new GrillMode(false, "");
    }
}
