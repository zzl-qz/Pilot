package com.pilot.server.run;

/**
 * {@code /boost} 深度推理模式解析器：显式激活多假设对照验证、对抗审查强化、高推理力度与假设-证据账本。
 *
 * <p>支持词边界、大小写不敏感、冒号（{@code /boost:} / {@code /boost：}）以及与 {@code /goal} / {@code /swarm} 组合使用。
 */
public record BoostMode(boolean active, String goal) {
    private static final String PREFIX = "/boost";

    public static BoostMode parse(String rawInput) {
        String goal = SlashPrefix.composableRest(rawInput, PREFIX);
        return goal == null ? new BoostMode(false, "") : new BoostMode(true, goal);
    }
}
