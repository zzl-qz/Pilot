package com.pilot.server.run;

/**
 * {@code /plan} 后面是要规划的任务，命令和正文之间可以用空格或中英文冒号分开。
 */
public record PlanSlashMode(boolean active, String prompt) {

    private static final String PREFIX = "/plan"; // 只读规划命令前缀

    public static PlanSlashMode parse(String input) {
        String prompt = SlashPrefix.rest(input, PREFIX, true);
        return prompt == null ? new PlanSlashMode(false, "") : new PlanSlashMode(true, prompt);
    }
}
