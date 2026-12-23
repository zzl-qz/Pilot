package com.pilot.server.run;

/** `/goal` 显式持续目标模式解析器，首轮即激活 GOAL 执行模式与独立核验门禁。 */
public record GoalMode(boolean active, String prompt) {

    private static final String PREFIX = "/goal"; // 持续目标命令前缀

    public static GoalMode parse(String input) {
        String prompt = SlashPrefix.composableRest(input, PREFIX);
        return prompt == null ? new GoalMode(false, "") : new GoalMode(true, prompt);
    }
}
