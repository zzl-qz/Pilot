package com.pilot.core.tool.agent;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.pilot.core.message.ToolNames;
import com.pilot.core.skill.Skill;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillManifest;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * 加载技能指引（SKILL.md 正文）或技能目录内的参考文件——渐进式披露的第二、三层入口。
 *
 * <p>技能对模型的常驻可见面只有系统提示词「技能」段的目录（name + description）；
 * 正文按名加载，目录内的 references/、scripts/ 经 {@code file} 参数读取。
 * 描述在 {@code prompts/tools/use_skill.md} 维护（见 {@link #promptDescription()}）。
 *
 * <p>本工具只读（READ_ONLY 全放行）：技能是知识，读知识不需要审批；指引建议的所有动作
 * 仍走既有工具与权限模型——技能是提示词不是代码，不新增任何执行面或权限面。
 */
@ToolMeta(name = ToolNames.USE_SKILL, readOnly = true)
public final class UseSkillTool extends BoundTool.ReadOnly<UseSkillTool.Args> {
    public record Args(@Param(required = true, desc = "技能目录或 install_skill 返回的技能名，必须完全一致") String name,
        @Param(required = false, desc = "可选；技能目录内相对路径（如 references/api.md）。缺省返回 SKILL.md 正文") String file) {
    }

    private final Supplier<SkillCatalog> catalogs;

    public UseSkillTool(SkillCatalog catalog) {
        this(() -> catalog);
    }

    public UseSkillTool(Supplier<SkillCatalog> catalogs) {
        super(Args.class);
        this.catalogs = catalogs;
    }

    @Override
    public String execute(Args args) {
        SkillCatalog catalog = catalogs.get();
        Skill skill = catalog.find(args.name()).orElse(null);
        if (skill == null) {
            return "ERROR: 未知技能 " + args.name() + "；可用技能：" + availableNames(catalog);
        }
        if (args.file() == null) {
            // 正文上限已由目录校验；目录路径用于解析指引中的脚本、模板等相对引用。
            return "技能目录：" + skill.manifest().directory() + "\n\n" + skill.body() + filesFooter(skill);
        }
        try {
            return catalog.readFile(skill, args.file());
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage()
                + (skill.files().isEmpty() ? "" : "；本技能目录内文件：" + String.join(", ", skill.files()));
        }
    }

    private String availableNames(SkillCatalog catalog) {
        List<String> names = catalog.list().stream().map(SkillManifest::name).toList();
        return names.isEmpty() ? "（无）" : String.join(", ", names);
    }

    /** Level 3 的发现入口：正文加载完即告诉模型目录里还有什么可读。 */
    private String filesFooter(Skill skill) {
        if (skill.files().isEmpty()) {
            return "";
        }
        return "\n\n本技能目录内文件（用 file 参数读取）：\n"
            + skill.files().stream().map(file -> "- " + file).collect(Collectors.joining("\n"));
    }
}
