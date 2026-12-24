package com.pilot.core.tool.agent;

import com.pilot.core.message.ToolNames;
import com.pilot.core.skill.Skill;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillManifest;
import com.pilot.core.skill.SkillSource;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 技能按需发现与加载工具（渐进式披露的第二、三层入口）
 * <p>
 * 支持按关键词检索摘要与按名称加载完整正文或附属文件；激活技能时自动启用 {@code allowed-tools} 声明的延迟工具。
 * 声明为只读工具：技能本身是知识而非执行面，指引中的动作仍走既有工具权限模型。
 */
@ToolMeta(name = ToolNames.USE_SKILL, readOnly = true)
public class UseSkillTool extends BoundTool.ReadOnly<UseSkillTool.Args> {

    private static final int MAX_QUERY_RESULTS = 30; // 单次检索最多展示的技能条数
    private static final int MAX_FUZZY_HINTS = 8; // 未知技能名时最多返回的模糊候选数

    public record Args(
            @Param(required = false, desc = "技能名，与目录或检索结果一致；加载完整 SKILL.md 正文或附属文件") String name,
            @Param(required = false, desc = "可选；技能目录内相对路径（如 references/api.md）。需配合 name 使用") String file,
            @Param(required = false, desc = "按关键词检索全部可用技能（含未预加载的内置技能库）；与 name 二选一，传 '*' 可列出全部技能摘要") String query) {
        public Args(String name, String file) {
            this(name, file, null);
        }
    }

    private final Supplier<SkillCatalog> catalogs; // 当前技能目录提供器
    private final Function<List<String>, List<String>> toolEnabler; // 激活技能时自动开启延迟工具的回调（可空）

    public UseSkillTool(SkillCatalog catalog) {
        this(() -> catalog, (Function<List<String>, List<String>>) null);
    }

    public UseSkillTool(Supplier<SkillCatalog> catalogs) {
        this(catalogs, (Function<List<String>, List<String>>) null);
    }

    public UseSkillTool(SkillCatalog catalog, ToolRegistry registry) {
        this(() -> catalog, registry);
    }

    public UseSkillTool(Supplier<SkillCatalog> catalogs, ToolRegistry registry) {
        this(catalogs, registry == null ? null : registry::enable);
    }

    public UseSkillTool(Supplier<SkillCatalog> catalogs, Function<List<String>, List<String>> toolEnabler) {
        super(Args.class);
        this.catalogs = catalogs;
        this.toolEnabler = toolEnabler;
    }

    @Override
    public String execute(Args args) {
        SkillCatalog catalog = catalogs.get();
        String name = args.name() == null ? "" : args.name().strip();
        String query = args.query() == null ? "" : args.query().strip();
        if (!name.isEmpty()) {
            return loadSkill(catalog, name, args.file());
        }
        if (!query.isEmpty()) {
            return searchSkills(catalog, query);
        }
        return "ERROR: 请提供 name（加载指定技能）或 query（检索可用技能）参数。";
    }

    // 按技能名加载 SKILL.md 正文或附属文件；名称拼错时附带最多 8 个模糊候选提示
    private String loadSkill(SkillCatalog catalog, String name, String file) {
        Skill skill = catalog.find(name).orElse(null);
        if (skill == null) {
            List<String> hints = SkillQueryMatcher.rank(catalog.list(), name, false).stream()
                    .limit(MAX_FUZZY_HINTS)
                    .map(SkillManifest::name)
                    .toList();
            if (!hints.isEmpty()) {
                return "ERROR: 未知技能 " + name + "；可能想找：" + String.join(", ", hints)
                        + "（可用 use_skill(query=\"...\") 检索全部技能）";
            }
            return "ERROR: 未知技能 " + name + "；可用技能：" + availableNames(catalog);
        }
        if (file == null) {
            String autoEnabledFooter = autoEnableAllowedTools(skill.manifest());
            // 正文上限已由目录校验；目录路径用于解析指引中的脚本、模板等相对引用
            return "技能目录：" + skill.manifest().directory() + "\n\n" + skill.body()
                    + filesFooter(catalog, skill) + autoEnabledFooter;
        }
        try {
            return catalog.readFile(skill, file);
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage()
                    + (skill.files().isEmpty() ? "" : "；本技能目录内文件：" + String.join(", ", skill.files()));
        }
    }

    // 激活技能正文时，顺手把 frontmatter allowed-tools 声明的延迟工具一并打开
    private String autoEnableAllowedTools(SkillManifest manifest) {
        if (toolEnabler == null || manifest == null || manifest.allowedTools().isEmpty()) {
            return "";
        }
        List<String> enabled = toolEnabler.apply(manifest.allowedTools());
        if (enabled == null || enabled.isEmpty()) {
            return "";
        }
        return "\n\n[已自动启用技能所需延迟工具] " + String.join(", ", enabled) + "（可直接调用，无需再调用 enable_tools）";
    }

    // 按关键词或 "*"/all 检索技能目录，最多展示前 30 条摘要
    private String searchSkills(SkillCatalog catalog, String query) {
        boolean listAll = "*".equals(query) || "all".equalsIgnoreCase(query);
        List<SkillManifest> matched = SkillQueryMatcher.rank(catalog.list(), query, listAll);
        if (matched.isEmpty()) {
            return "未找到匹配「" + query + "」的技能；可换关键词或传 query=\"*\" 查看全部可用技能。";
        }

        // 截断到 30 条上限并拼出单行摘要与加载指引
        List<SkillManifest> displayed = matched.size() > MAX_QUERY_RESULTS
                ? matched.subList(0, MAX_QUERY_RESULTS) : matched;
        String body = displayed.stream()
                .map(UseSkillTool::formatSummary)
                .collect(Collectors.joining("\n"));
        String footer = matched.size() > MAX_QUERY_RESULTS
                ? "\n\n（共匹配 " + matched.size() + " 个技能，仅显示前 " + MAX_QUERY_RESULTS + " 个）调用 use_skill(name=\"...\") 加载完整指引。"
                : "\n\n调用 use_skill(name=\"...\") 加载完整指引。";
        return body + footer;
    }

    // 把单个技能元数据格式化成一行带来源标签的摘要
    private static String formatSummary(SkillManifest manifest) {
        String sourceTag = switch (manifest.source()) {
            case PROJECT -> "项目";
            case USER -> "用户";
            case BUILTIN -> "内置";
        };
        String commandPart = manifest.command() == null || manifest.command().isBlank() ? "" : "，" + manifest.command();
        return "- " + manifest.name() + "（" + sourceTag + commandPart + "）：" + manifest.description();
    }

    // 拼出全部可用技能名称列表，供未知技能报错时提示
    private String availableNames(SkillCatalog catalog) {
        List<String> names = catalog.list().stream().map(SkillManifest::name).toList();
        return names.isEmpty() ? "（无）" : String.join(", ", names);
    }

    /**
     * 第三层发现入口：正文加载完成后列出目录内可读文件与可执行脚本路径
     */
    private String filesFooter(SkillCatalog catalog, Skill skill) {
        List<String> files = skill.files();
        if (files.isEmpty()) return "";
        StringBuilder out = new StringBuilder("\n\n本技能目录内文件（用 file 参数按需读取）：\n");
        int included = 0;
        for (String file : files) {
            String entry = formatFooterEntry(catalog, skill, file);
            if (entry == null) continue;
            out.append(entry);
            included++;
        }
        return included == 0 ? "" : out.toString().stripTrailing();
    }

    // 外部技能的 scripts/ 展示可执行的真实脚本路径，普通文档校验安全路径后仅列相对路径
    private String formatFooterEntry(SkillCatalog catalog, Skill skill, String file) {
        if (file.startsWith("scripts/") && skill.manifest().source() != SkillSource.BUILTIN) {
            Path resolved = safeResolveScriptPath(catalog, skill, file);
            return resolved == null ? null : "- " + file + "（脚本路径：" + resolved + "）\n";
        }
        return catalog.isSafeFileEntry(skill, file) ? "- " + file + "\n" : null;
    }

    // 安全解析技能脚本绝对路径，越界或非法路径返回 null 跳过展示
    private static Path safeResolveScriptPath(SkillCatalog catalog, Skill skill, String file) {
        try {
            return catalog.resolveScriptPath(skill, file);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
