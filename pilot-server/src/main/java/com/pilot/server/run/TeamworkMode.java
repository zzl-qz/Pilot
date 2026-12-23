package com.pilot.server.run;

/** `/teamwork` 多子代理分工协作模式解析器，按词边界与组合前缀识别并提取任务正文。 */
public record TeamworkMode(boolean active, String prompt) {

    private static final String PREFIX = "/teamwork"; // 团队分工命令前缀

    public static TeamworkMode parse(String input) {
        String prompt = SlashPrefix.composableRest(input, PREFIX);
        return prompt == null ? new TeamworkMode(false, "") : new TeamworkMode(true, prompt);
    }
}
