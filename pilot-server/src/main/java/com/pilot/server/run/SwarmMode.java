package com.pilot.server.run;

/** `/swarm` 蜂群消息板协同模式解析器，按词边界与组合前缀识别并提取任务正文。 */
public record SwarmMode(boolean active, String prompt) {

    private static final String PREFIX = "/swarm"; // 蜂群协同命令前缀

    public static SwarmMode parse(String input) {
        String prompt = SlashPrefix.composableRest(input, PREFIX);
        return prompt == null ? new SwarmMode(false, "") : new SwarmMode(true, prompt);
    }
}
