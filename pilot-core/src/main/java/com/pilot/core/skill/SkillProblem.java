package com.pilot.core.skill;

/**
 * 无效技能条目：名称、路径与校验失败原因
 * <p>
 * 对模型 fail-closed（不进目录、不可激活），对用户 fail-visible（经 API 与启动日志暴露）；
 * 单个坏技能仅影响自身，不中断会话。
 */
public record SkillProblem(String name, String path, String reason) {
}
