package com.pilot.core.skill;

import com.pilot.kit.util.Copies;

import java.nio.file.Path;
import java.util.List;

/**
 * SKILL.md frontmatter 解析后的技能元数据清单
 * <p>
 * 目录名是技能真源名；description 必填且作为系统提示词目录段的触发依据；
 * requires / requiresOptional 声明契约依赖（如 tool.read_file@1），缺必需契约不加载，缺可选契约降级加载。
 */
public record SkillManifest(
        String name,
        String description,
        String command,
        String argumentHint,
        List<String> allowedTools,
        List<String> requires,
        List<String> requiresOptional,
        Path directory,
        SkillSource source,
        boolean defaultEager) {

    /**
     * 构造时把三个集合都转成不可变副本，防止外部拿到清单后再改坏内部状态
     */
    public SkillManifest {
        allowedTools = Copies.list(allowedTools);
        requires = Copies.list(requires);
        requiresOptional = Copies.list(requiresOptional);
    }

    /**
     * 兼容构造：默认非常驻技能（defaultEager = false）
     */
    public SkillManifest(String name, String description, String command, String argumentHint,
                         List<String> allowedTools, List<String> requires, List<String> requiresOptional,
                         Path directory, SkillSource source) {
        this(name, description, command, argumentHint, allowedTools, requires, requiresOptional, directory, source,
                false);
    }
}
