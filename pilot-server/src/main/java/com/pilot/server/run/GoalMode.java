package com.pilot.server.run;

/**
 * 用户在消息开头写了 {@code /goal}，从第一轮起就要持续跟进目标并单独核验结果。
 */
public record GoalMode(boolean active, String prompt) {

    private static final String PREFIX = "/goal"; // 持续目标命令前缀

    public static GoalMode parse(String input) {
        String prompt = SlashPrefix.composableRest(input, PREFIX);
        return prompt == null ? new GoalMode(false, "") : new GoalMode(true, prompt);
    }
}
