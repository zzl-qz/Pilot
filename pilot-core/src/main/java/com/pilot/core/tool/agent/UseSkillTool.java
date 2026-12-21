package com.pilot.core.tool.agent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.pilot.core.message.ToolNames;
import com.pilot.core.skill.Skill;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillManifest;
import com.pilot.core.skill.SkillSource;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * 技能按需发现与加载工具（渐进式披露的第二、三层入口）。
 *
 * <p>常驻系统提示词仅放项目/用户技能与用户置顶的内置技能；其余内置技能通过 {@code query}
 * 按需检索摘要（支持英文词与中文 2-gram 切分），确认命中后再以 {@code name} 加载完整正文；
 * 若技能在 {@code allowed-tools} 声明了延迟工具，激活技能时自动启用对应延迟工具减少额外轮次。
 *
 * <p>本工具只读（READ_ONLY 全放行）：技能是知识，读知识不需要审批；指引建议的所有动作
 * 仍走既有工具与权限模型——技能是提示词不是代码，不新增任何执行面或权限面。
 */
@ToolMeta(name = ToolNames.USE_SKILL, readOnly = true)
public final class UseSkillTool extends BoundTool.ReadOnly<UseSkillTool.Args> {
    private static final int MAX_QUERY_RESULTS = 30;
    private static final int MAX_FUZZY_HINTS = 8;

    public record Args(@Param(required = false, desc = "技能名，与目录或检索结果一致；加载完整 SKILL.md 正文或附属文件") String name,
        @Param(required = false, desc = "可选；技能目录内相对路径（如 references/api.md）。需配合 name 使用") String file,
        @Param(required = false, desc = "按关键词检索全部可用技能（含未预加载的内置技能库）；与 name 二选一，传 '*' 可列出全部技能摘要") String query) {
        public Args(String name, String file) {
            this(name, file, null);
        }
    }

    private record Scored(SkillManifest manifest, int score) {
    }

    private record QueryToken(String text, boolean bigram) {
    }

    private final Supplier<SkillCatalog> catalogs;
    private final Function<List<String>, List<String>> toolEnabler;

    public UseSkillTool(SkillCatalog catalog) {
        this(() -> catalog, (Function<List<String>, List<String>>)null);
    }

    public UseSkillTool(Supplier<SkillCatalog> catalogs) {
        this(catalogs, (Function<List<String>, List<String>>)null);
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

    private String loadSkill(SkillCatalog catalog, String name, String file) {
        Skill skill = catalog.find(name).orElse(null);
        if (skill == null) {
            List<String> hints = fuzzyCandidates(catalog, name);
            if (!hints.isEmpty()) {
                return "ERROR: 未知技能 " + name + "；可能想找：" + String.join(", ", hints)
                    + "（可用 use_skill(query=\"...\") 检索全部技能）";
            }
            return "ERROR: 未知技能 " + name + "；可用技能：" + availableNames(catalog);
        }
        if (file == null) {
            String autoEnabledFooter = autoEnableAllowedTools(skill.manifest());
            // 正文上限已由目录校验；目录路径用于解析指引中的脚本、模板等相对引用。
            return "技能目录：" + skill.manifest().directory() + "\n\n" + skill.body() + filesFooter(catalog, skill)
                + autoEnabledFooter;
        }
        try {
            return catalog.readFile(skill, file);
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage()
                + (skill.files().isEmpty() ? "" : "；本技能目录内文件：" + String.join(", ", skill.files()));
        }
    }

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

    private String searchSkills(SkillCatalog catalog, String query) {
        boolean listAll = "*".equals(query) || "all".equalsIgnoreCase(query);
        String lowerQuery = query.toLowerCase(Locale.ROOT);
        List<QueryToken> tokens = listAll ? List.of() : tokenizeQuery(lowerQuery);

        List<Scored> matched = new ArrayList<>();
        for (SkillManifest manifest : catalog.list()) {
            int score = listAll ? 1 : scoreOf(manifest, lowerQuery, tokens);
            if (score > 0) {
                matched.add(new Scored(manifest, score));
            }
        }
        if (matched.isEmpty()) {
            return "未找到匹配「" + query + "」的技能；可换关键词或传 query=\"*\" 查看全部可用技能。";
        }
        matched.sort(Comparator.comparingInt(Scored::score).reversed()
            .thenComparingInt(item -> sourceOrder(item.manifest().source()))
            .thenComparing(item -> item.manifest().name()));

        List<Scored> displayed = matched.size() > MAX_QUERY_RESULTS ? matched.subList(0, MAX_QUERY_RESULTS) : matched;
        String body = displayed.stream().map(item -> formatSummary(item.manifest())).collect(Collectors.joining("\n"));
        String footer = matched.size() > MAX_QUERY_RESULTS
            ? "\n\n（共匹配 " + matched.size() + " 个技能，仅显示前 " + MAX_QUERY_RESULTS + " 个）调用 use_skill(name=\"...\") 加载完整指引。"
            : "\n\n调用 use_skill(name=\"...\") 加载完整指引。";
        return body + footer;
    }

    private static List<String> fuzzyCandidates(SkillCatalog catalog, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        List<QueryToken> tokens = tokenizeQuery(lower);
        List<Scored> matches = new ArrayList<>();
        for (SkillManifest manifest : catalog.list()) {
            int score = scoreOf(manifest, lower, tokens);
            if (score > 0) {
                matches.add(new Scored(manifest, score));
            }
        }
        matches.sort(Comparator.comparingInt(Scored::score).reversed()
            .thenComparingInt(item -> sourceOrder(item.manifest().source()))
            .thenComparing(item -> item.manifest().name()));
        return matches.stream().limit(MAX_FUZZY_HINTS).map(item -> item.manifest().name()).toList();
    }

    static List<QueryToken> tokenizeQuery(String lowerQuery) {
        if (lowerQuery == null || lowerQuery.isBlank()) {
            return List.of();
        }
        List<QueryToken> result = new ArrayList<>();
        Set<String> seenPrimary = new LinkedHashSet<>();
        Set<String> seenBigrams = new LinkedHashSet<>();
        String[] segments = lowerQuery.split("[\\s,，、。;；/|:：()（）\\[\\]]+");
        for (String segment : segments) {
            if (segment.isEmpty()) {
                continue;
            }
            if (seenPrimary.add(segment)) {
                result.add(new QueryToken(segment, false));
            }
            extractSubTokens(segment, seenPrimary, seenBigrams, result);
        }
        return result;
    }

    private static void extractSubTokens(String segment, Set<String> seenPrimary, Set<String> seenBigrams,
        List<QueryToken> out) {
        int i = 0;
        int len = segment.length();
        while (i < len) {
            int cp = segment.codePointAt(i);
            if (isHan(cp)) {
                int start = i;
                List<Integer> offsets = new ArrayList<>();
                while (i < len && isHan(segment.codePointAt(i))) {
                    offsets.add(i);
                    i += Character.charCount(segment.codePointAt(i));
                }
                offsets.add(i);
                String hanRun = segment.substring(start, i);
                if (offsets.size() - 1 >= 2 && seenPrimary.add(hanRun)) {
                    out.add(new QueryToken(hanRun, false));
                }
                int hanCount = offsets.size() - 1;
                if (hanCount >= 3) {
                    for (int k = 0; k + 2 <= hanCount; k++) {
                        String bigram = segment.substring(offsets.get(k), offsets.get(k + 2));
                        if (!seenPrimary.contains(bigram) && seenBigrams.add(bigram)) {
                            out.add(new QueryToken(bigram, true));
                        }
                    }
                }
            } else if (isAsciiWord(cp)) {
                int start = i;
                while (i < len && isAsciiWord(segment.codePointAt(i))) {
                    i += Character.charCount(segment.codePointAt(i));
                }
                String word = segment.substring(start, i);
                if (word.length() >= 2 && seenPrimary.add(word)) {
                    out.add(new QueryToken(word, false));
                }
            } else {
                i += Character.charCount(cp);
            }
        }
    }

    private static boolean isHan(int codePoint) {
        return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN;
    }

    private static boolean isAsciiWord(int codePoint) {
        return (codePoint >= 'a' && codePoint <= 'z') || (codePoint >= '0' && codePoint <= '9') || codePoint == '-'
            || codePoint == '_';
    }

    private static int scoreOf(SkillManifest manifest, String lowerQuery, List<QueryToken> tokens) {
        String lowerName = manifest.name().toLowerCase(Locale.ROOT);
        String lowerCommand = manifest.command() == null ? "" : manifest.command().toLowerCase(Locale.ROOT);
        String bareCommand = lowerCommand.startsWith("/") ? lowerCommand.substring(1) : lowerCommand;
        String lowerDesc = manifest.description().toLowerCase(Locale.ROOT);

        int score = 0;
        int primaryCount = 0;
        int matchedPrimary = 0;
        int matchedBigrams = 0;
        for (QueryToken token : tokens) {
            if (token.text().isEmpty()) {
                continue;
            }
            if (!token.bigram()) {
                primaryCount++;
            }
            int tokenScore = tokenScore(token.text(), lowerName, lowerCommand, bareCommand, lowerDesc);
            if (tokenScore > 0) {
                if (token.bigram()) {
                    matchedBigrams++;
                    score += Math.max(8, tokenScore / 2);
                } else {
                    matchedPrimary++;
                    score += tokenScore;
                }
            }
        }
        if (matchedPrimary == 0 && matchedBigrams == 0) {
            return 0;
        }
        if (primaryCount > 0 && matchedPrimary == primaryCount) {
            score += 50 * primaryCount;
        }
        if (lowerName.equals(lowerQuery) || lowerCommand.equals(lowerQuery) || bareCommand.equals(lowerQuery)) {
            score += 80;
        } else if (lowerName.startsWith(lowerQuery) || lowerCommand.startsWith(lowerQuery)
            || bareCommand.startsWith(lowerQuery)) {
            score += 40;
        }
        return score;
    }

    private static int tokenScore(String token, String lowerName, String lowerCommand, String bareCommand,
        String lowerDesc) {
        if (lowerName.equals(token) || lowerCommand.equals(token) || bareCommand.equals(token)) {
            return 100;
        }
        if (lowerName.startsWith(token) || lowerCommand.startsWith(token) || bareCommand.startsWith(token)) {
            return 60;
        }
        if (lowerName.contains(token) || lowerCommand.contains(token)) {
            return 40;
        }
        if (lowerDesc.contains(token)) {
            return 20;
        }
        return 0;
    }

    private static int sourceOrder(SkillSource source) {
        return switch (source) {
            case PROJECT -> 0;
            case USER -> 1;
            case BUILTIN -> 2;
        };
    }

    private static String formatSummary(SkillManifest manifest) {
        String sourceTag = switch (manifest.source()) {
            case PROJECT -> "项目";
            case USER -> "用户";
            case BUILTIN -> "内置";
        };
        String commandPart = manifest.command() == null || manifest.command().isBlank() ? "" : "，" + manifest.command();
        return "- " + manifest.name() + "（" + sourceTag + commandPart + "）：" + manifest.description();
    }

    private String availableNames(SkillCatalog catalog) {
        List<String> names = catalog.list().stream().map(SkillManifest::name).toList();
        return names.isEmpty() ? "（无）" : String.join(", ", names);
    }

    /** Level 3 的发现入口：正文加载完即告诉模型目录里还有什么可读与可执行的 scripts/ 资源。 */
    private String filesFooter(SkillCatalog catalog, Skill skill) {
        List<String> files = skill.files();
        if (files.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("\n\n本技能目录内文件（用 file 参数按需读取）：\n");
        int included = 0;
        for (String file : files) {
            if (file.startsWith("scripts/") && skill.manifest().source() != SkillSource.BUILTIN) {
                Path resolved = safeResolveScriptPath(catalog, skill, file);
                if (resolved == null) {
                    continue;
                }
                out.append("- ").append(file).append("（脚本路径：").append(resolved).append("）\n");
                included++;
                continue;
            }
            if (!catalog.isSafeFileEntry(skill, file)) {
                continue;
            }
            out.append("- ").append(file).append('\n');
            included++;
        }
        return included == 0 ? "" : out.toString().stripTrailing();
    }

    private static Path safeResolveScriptPath(SkillCatalog catalog, Skill skill, String file) {
        try {
            return catalog.resolveScriptPath(skill, file);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
