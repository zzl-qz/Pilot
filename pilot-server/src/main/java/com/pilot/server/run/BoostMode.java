package com.pilot.server.run;

/** `/boost` 深度推理模式解析器，支持词边界、冒号分隔及与其他可组合模式联合使用。 */
public record BoostMode(boolean active, String goal) {

    private static final String PREFIX = "/boost"; // 深度推理命令前缀

    public static BoostMode parse(String rawInput) {
        String goal = SlashPrefix.composableRest(rawInput, PREFIX);
        return goal == null ? new BoostMode(false, "") : new BoostMode(true, goal);
    }
}
