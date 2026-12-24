package com.pilot.server.run;

/**
 * {@code /teamwork} 让多个子代理分工，命令可以和 {@code /goal} 等模式连写。
 */
public record TeamworkMode(boolean active, String prompt) {

    private static final String PREFIX = "/teamwork"; // 团队分工命令前缀

    public static TeamworkMode parse(String input) {
        String prompt = SlashPrefix.composableRest(input, PREFIX);
        return prompt == null ? new TeamworkMode(false, "") : new TeamworkMode(true, prompt);
    }
}
