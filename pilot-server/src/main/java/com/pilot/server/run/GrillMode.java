package com.pilot.server.run;

import com.pilot.kit.util.Copies;

/** `/grill-me` 开工前结构化逐题追问模式解析器；激活期间锁定只读工具并收敛关键决策。 */
public record GrillMode(boolean active, String topic) {

    private static final String PREFIX = "/grill-me"; // 逐题追问命令前缀
    private static final String INTERVIEW_SKILL = "plan-interview"; // 等价触发追问模式的技能名

    public static GrillMode parse(String rawInput, String skill) {
        if (INTERVIEW_SKILL.equalsIgnoreCase(Copies.trimmed(skill))) {
            return new GrillMode(true, Copies.trimmed(rawInput));
        }
        String topic = SlashPrefix.rest(rawInput, PREFIX, false);
        return topic == null ? new GrillMode(false, "") : new GrillMode(true, topic);
    }
}
