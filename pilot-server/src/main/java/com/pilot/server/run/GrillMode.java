package com.pilot.server.run;

import com.pilot.kit.util.Copies;

/**
 * {@code /grill-me} 和访谈技能都让模型先逐个问清关键决定，再开始动手。
 */
public record GrillMode(boolean active, String topic) {

    private static final String PREFIX = "/grill-me"; // 逐题追问命令前缀
    private static final String INTERVIEW_SKILL = "plan-interview"; // 等价触发追问模式的技能名

    /** 通过访谈技能进入时，用户的整段输入就是要追问的主题。 */
    public static GrillMode parse(String rawInput, String skill) {
        if (INTERVIEW_SKILL.equalsIgnoreCase(Copies.trimmed(skill))) {
            return new GrillMode(true, Copies.trimmed(rawInput));
        }
        String topic = SlashPrefix.rest(rawInput, PREFIX, false);
        return topic == null ? new GrillMode(false, "") : new GrillMode(true, topic);
    }
}
