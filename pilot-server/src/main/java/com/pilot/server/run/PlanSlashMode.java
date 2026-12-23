package com.pilot.server.run;

/** `/plan` 只读规划模式解析器，按词边界识别并提取规划任务描述。 */
public record PlanSlashMode(boolean active, String prompt) {

    private static final String PREFIX = "/plan"; // 只读规划命令前缀

    public static PlanSlashMode parse(String input) {
        String prompt = SlashPrefix.rest(input, PREFIX, true);
        return prompt == null ? new PlanSlashMode(false, "") : new PlanSlashMode(true, prompt);
    }
}
