package com.pilot.server.run;

/**
 * {@code /teamwork} 多子代理分工协作模式的识别与目标提取。
 *
 * <p>消息以 {@code /teamwork} 开头（词边界，忽略大小写）时进入服务端强约束的团队分工模式：
 * 自动激活子代理全套工具与共享任务板，按「探索定契约 → 隔离 Worktree 并行编码 → 串行合入 → 独立审查验证」推进。
 */
public record TeamworkMode(boolean active, String prompt) {
    private static final String PREFIX = "/teamwork";

    public static TeamworkMode parse(String input) {
        String prompt = SlashPrefix.composableRest(input, PREFIX);
        return prompt == null ? new TeamworkMode(false, "") : new TeamworkMode(true, prompt);
    }
}
