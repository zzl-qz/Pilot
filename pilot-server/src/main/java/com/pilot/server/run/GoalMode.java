package com.pilot.server.run;

/**
 * {@code /goal} 显式持续目标模式的识别与目标文本提取。
 *
 * <p>消息以 {@code /goal} 开头（词边界，忽略大小写；{@code /goalx} 不算，
 * 支持 {@code /goal}、{@code /goal 任务描述} 及 {@code /goal: 任务描述}）即进入显式持续目标模式：
 * 追加持续目标推进协议，并在运行首轮直接激活 {@code GOAL} 执行模式与独立完成核验门禁（只读规划/审查模式除外）。
 */
public record GoalMode(boolean active, String prompt) {
    private static final String PREFIX = "/goal";

    /** @param input 用户消息原文；null 安全 */
    public static GoalMode parse(String input) {
        String prompt = SlashPrefix.composableRest(input, PREFIX);
        return prompt == null ? new GoalMode(false, "") : new GoalMode(true, prompt);
    }
}
