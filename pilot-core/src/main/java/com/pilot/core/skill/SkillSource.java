package com.pilot.core.skill;

/**
 * 技能来源层级，决定同名冲突时的遮蔽优先级（PROJECT > USER > BUILTIN）
 */
public enum SkillSource {
    PROJECT, // 工作区项目级（<workspace>/.pilot/skills/），可随仓库共享
    USER, // 本机用户级（<pilot.data.dir>/skills/），对全部工作区生效
    BUILTIN // 随发行版经 classpath 携带的内置技能包，可被外部同名技能覆盖
}
