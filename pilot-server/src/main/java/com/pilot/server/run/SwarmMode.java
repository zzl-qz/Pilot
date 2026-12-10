package com.pilot.server.run;

/**
 * {@code /swarm} 蜂群消息板协同模式的识别与目标提取。
 *
 * <p>消息以 {@code /swarm} 开头（词边界，忽略大小写）时进入共享消息板协同模式：
 * 主协调者与并行子代理均可通过 {@code swarm_board} 发布进展、{@code @mention} 对等成员与原子认领子任务，
 * 并在独立 Git Worktree 中互不阻塞地完成长周期多模块任务。
 */
public record SwarmMode(boolean active, String prompt) {
    private static final String PREFIX = "/swarm";

    public static SwarmMode parse(String input) {
        String text = input == null ? "" : input.strip();
        if (text.length() < PREFIX.length() || !text.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            return new SwarmMode(false, "");
        }
        String rest = text.substring(PREFIX.length());
        if (!rest.isEmpty() && !Character.isWhitespace(rest.charAt(0))) {
            return new SwarmMode(false, "");
        }
        return new SwarmMode(true, rest.strip());
    }
}
