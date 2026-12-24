package com.pilot.server.run;

/**
 * {@code /swarm} 让多个代理通过同一块消息板协作，其他组合命令剥离后才是任务正文。
 */
public record SwarmMode(boolean active, String prompt) {

    private static final String PREFIX = "/swarm"; // 蜂群协同命令前缀

    public static SwarmMode parse(String input) {
        String prompt = SlashPrefix.composableRest(input, PREFIX);
        return prompt == null ? new SwarmMode(false, "") : new SwarmMode(true, prompt);
    }
}
