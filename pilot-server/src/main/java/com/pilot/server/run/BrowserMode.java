package com.pilot.server.run;

/**
 * {@code /browser} 与 {@code /ego-browser} 浏览器任务模式的识别与提示词提取。
 *
 * <p>消息以 {@code /browser} 或 {@code /ego-browser} 开头（词边界，忽略大小写；{@code /browserx} 不算），
 * 或本轮显式激活了 {@code ego-browser} 技能时即进入浏览器模式：
 * 默认为本轮 run 打开 {@code browser_agent} 独立浏览器子代理工具（只读规划/审查模式除外），
 * 并追加浏览器任务协议提示词；命中 {@code /ego-browser} 时本轮定向路由至本机 Ego Lite 引擎，不改写全局引擎设置。
 */
public record BrowserMode(boolean active, String prompt, boolean preferEgo) {
    private static final String PREFIX = "/browser";
    private static final String EGO_PREFIX = "/ego-browser";
    public static final String EGO_SKILL = "ego-browser";

    public BrowserMode(boolean active, String prompt) {
        this(active, prompt, false);
    }

    /** @param input 用户消息原文；null 安全 */
    public static BrowserMode parse(String input) {
        return parse(input, null);
    }

    /**
     * 解析用户输入与显式请求的技能名。
     *
     * @param input          用户消息原文；null 安全
     * @param requestedSkill 前端显式指定的技能名（如 {@code ego-browser}）；可为 null
     */
    public static BrowserMode parse(String input, String requestedSkill) {
        if (EGO_SKILL.equalsIgnoreCase(requestedSkill == null ? "" : requestedSkill.strip())) {
            return new BrowserMode(true, input == null ? "" : input.strip(), true);
        }
        String egoPrompt = SlashPrefix.composableRest(input, EGO_PREFIX);
        if (egoPrompt != null) {
            return new BrowserMode(true, egoPrompt, true);
        }
        String prompt = SlashPrefix.composableRest(input, PREFIX);
        return prompt == null ? new BrowserMode(false, "", false) : new BrowserMode(true, prompt, false);
    }
}
