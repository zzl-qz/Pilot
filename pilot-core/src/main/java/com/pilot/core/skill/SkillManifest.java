package com.pilot.core.skill;

import java.nio.file.Path;
import java.util.List;

import com.pilot.kit.util.Copies;

/**
 * SKILL.md frontmatter 的解析结果。
 *
 * <p>目录名是技能的真源名：{@code name} 键可选，填写时必须与目录名一致；
 * {@code description} 必填（≤2048 字符），它是系统提示词「技能」目录段里模型唯一的判断依据，
 * 要写「何时用」而不只是「是什么」。{@code command} 可选，声明后技能可暴露为输入框快捷指令；
 * {@code allowed-tools} v1 仅作展示（供用户评估该技能的破坏面），没有运行时强制语义。
 *
 * <p>{@code requires} / {@code requiresOptional} 是契约声明（形如 {@code tool.read_file@1}）。
 * 技能依赖的是契约而不是核心版本号：缺必需契约时不加载并说明原因，缺可选契约时照常加载但标注降级。
 *
 * @param name             技能名，与目录名一致
 * @param description      触发条件描述，常驻 system 的目录段
 * @param command          快捷指令名（如 {@code /review}），没有则为 null
 * @param argumentHint     前端展示的参数提示，没有则为 null
 * @param allowedTools     该技能预计使用的工具名清单，仅展示
 * @param requires         必需契约；任一不满足则不加载该技能
 * @param requiresOptional 可选契约；不满足时降级加载并标注
 * @param directory        技能目录的绝对路径
 * @param source           来源层级
 * @param defaultEager     内置技能是否默认常驻系统提示词目录（仅暴露单行触发摘要，正文仍按需加载；用户可随时取消常驻）
 */
public record SkillManifest(String name, String description, String command, String argumentHint,
    List<String> allowedTools, List<String> requires, List<String> requiresOptional, Path directory, SkillSource source,
    boolean defaultEager) {
    public SkillManifest {
        allowedTools = Copies.list(allowedTools);
        requires = Copies.list(requires);
        requiresOptional = Copies.list(requiresOptional);
    }

    public SkillManifest(String name, String description, String command, String argumentHint,
        List<String> allowedTools, List<String> requires, List<String> requiresOptional, Path directory,
        SkillSource source) {
        this(name, description, command, argumentHint, allowedTools, requires, requiresOptional, directory, source,
            false);
    }
}
