package com.pilot.server.run;

import com.pilot.kit.util.Copies;

/** `/browser` 与 `/ego-browser` 浏览器任务模式解析器；命中 `/ego-browser` 或 `ego-browser` 技能时本轮定向使用本机 Ego 引擎。 */
public record BrowserMode(boolean active, String prompt, boolean preferEgo) {

    private static final String PREFIX = "/browser"; // 通用浏览器模式前缀
    private static final String EGO_PREFIX = "/ego-browser"; // 定向 Ego 引擎浏览器模式前缀
    public static final String EGO_SKILL = "ego-browser"; // 显式激活 Ego 浏览器模式的技能名

    public BrowserMode(boolean active, String prompt) {
        this(active, prompt, false);
    }

    public static BrowserMode parse(String input) {
        return parse(input, null);
    }

    public static BrowserMode parse(String input, String requestedSkill) {
        if (EGO_SKILL.equalsIgnoreCase(Copies.trimmed(requestedSkill))) {
            return new BrowserMode(true, Copies.trimmed(input), true);
        }
        String egoPrompt = SlashPrefix.composableRest(input, EGO_PREFIX);
        if (egoPrompt != null) {
            return new BrowserMode(true, egoPrompt, true);
        }
        String prompt = SlashPrefix.composableRest(input, PREFIX);
        return prompt == null ? new BrowserMode(false, "", false) : new BrowserMode(true, prompt, false);
    }
}
