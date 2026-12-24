package com.pilot.server.run;

/**
 * 消息开头的 {@code /boost} 开启深度推理，可以和其他模式连用，例如 {@code /goal /boost}。
 */
public record BoostMode(boolean active, String goal) {

    private static final String PREFIX = "/boost"; // 深度推理命令前缀

    public static BoostMode parse(String rawInput) {
        String goal = SlashPrefix.composableRest(rawInput, PREFIX);
        return goal == null ? new BoostMode(false, "") : new BoostMode(true, goal);
    }
}
