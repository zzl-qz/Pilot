package com.pilot.core.prompt;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ContextComposition.Source;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.prompt.PromptTemplateLoader.Parsed;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 提示词仓库：集中维护 prompts/ 下的指令性模板，提供系统段落组装、动态工具指引与模型家族薄补丁
 * <p>
 * 外部目录通过系统属性 {@link #DIR_PROPERTY} 或环境变量 {@link #DIR_ENV} 覆盖（实时读盘），
 * 缺失文件自动回落 classpath 缓存版本；模板加载与变量渲染委托给 {@link PromptTemplateLoader}，
 * 模型与工具动态指引委托给 {@link PromptGuidance}。
 */
public class PromptLibrary {

    public static final String DIR_PROPERTY = "pilot.prompts.dir"; // 外部提示词目录系统属性名
    public static final String DIR_ENV = "PILOT_PROMPTS_DIR"; // 外部提示词目录环境变量名

    /**
     * 系统提示词段落注册表：按 order 稀疏分配拼接顺序，代码声明的 requiresTools 优先于 md 头部 frontmatter
     */
    private static final List<SystemSection> SYSTEM_SECTIONS = List.of(
            new SystemSection("system/base", 0),
            new SystemSection("system/workflow", 100),
            new SystemSection("system/operations", 120),
            new SystemSection("system/deliverables", 150, Set.of("publish_artifact")),
            new SystemSection("system/tools", 200),
            new SystemSection("system/tools-spawn", 300, Set.of(ToolNames.SPAWN_AGENT)),
            new SystemSection("system/browser", 350, Set.of(ToolNames.BROWSER_AGENT)),
            new SystemSection("system/orchestration", 400),
            new SystemSection("system/output", 9000),
            new SystemSection("system/skills", 9100, Set.of(ToolNames.USE_SKILL)));

    private static volatile PromptLibrary standard; // 进程内共享默认实例

    private final PromptTemplateLoader loader; // 模板加载、frontmatter 解析与变量插值协作者

    /**
     * 创建提示词库实例；externalDir 为 null 表示仅读取 classpath 资源
     */
    public PromptLibrary(Path externalDir) {
        this.loader = new PromptTemplateLoader(externalDir);
    }

    /**
     * 创建仅使用打包 classpath 资源的提示词库实例
     */
    public static PromptLibrary classpathOnly() {
        return new PromptLibrary(null);
    }

    /**
     * 获取进程内共享实例，外部目录配置只在首次调用时解析一次
     */
    public static PromptLibrary standard() {
        PromptLibrary current = standard;
        if (current != null) return current;
        synchronized (PromptLibrary.class) {
            if (standard == null) {
                standard = new PromptLibrary(PromptTemplateLoader.configuredDir());
            }
            return standard;
        }
    }

    /**
     * 拼出完整系统提示词（不过滤依赖工具的段落）
     */
    public String system(Map<String, String> variables) {
        return system(variables, null);
    }

    /**
     * 拼出完整系统提示词，并按本轮实际可用工具过滤段落（availableTools 为 null 时注入全部段落）
     */
    public String system(Map<String, String> variables, Set<String> availableTools) {
        return systemParts(variables, availableTools).stream()
                .map(Source::text)
                .collect(Collectors.joining("\n\n"));
    }

    /**
     * 仅对当前路由请求副本在尾部追加静态薄指引，历史与其他家族保持原系统提示以保护 KV 前缀缓存
     */
    public String withModelGuidance(String systemPrompt, ModelProfile profile, List<ToolDefinition> definitions) {
        // 没配专属补丁、系统提示为空或无可用工具时原样返回
        if (!PromptGuidance.hasModelGuidance(profile) || systemPrompt == null
                || systemPrompt.isBlank() || definitions == null || definitions.isEmpty()) {
            return systemPrompt;
        }

        // 按模型家族和本轮实际暴露的工具名匹配对应尾部补丁模板
        Set<String> names = definitions.stream().map(ToolDefinition::name).collect(Collectors.toSet());
        String section = PromptGuidance.resolveModelGuidanceSection(profile, names);
        if (section == null) {
            return systemPrompt;
        }

        // 幂等拼接：尾部已经带过同一段补丁就不再重复贴一遍
        String guidance = render(section, Map.of()).strip();
        return guidance.isEmpty() || systemPrompt.endsWith(guidance)
                ? systemPrompt
                : systemPrompt + "\n\n" + guidance;
    }

    /**
     * 按注册表顺序渲染各系统段落，供请求构建与上下文分项统计共用同一份渲染结果
     */
    public List<Source> systemParts(Map<String, String> variables, Set<String> availableTools) {
        // 先按 order 排好序，再补出本轮实际工具对应的动态 toolGuidance 变量
        List<SystemSection> ordered = SYSTEM_SECTIONS.stream()
                .sorted(Comparator.comparingInt(SystemSection::getOrder))
                .toList();
        Map<String, String> resolvedVars = PromptGuidance.withDynamicToolGuidance(variables, availableTools);
        List<Source> sections = new ArrayList<>(ordered.size());

        // 逐段过滤依赖工具并做变量插值，顺便打上上下文统计用的来源分类标签
        for (SystemSection section : ordered) {
            String sectionName = section.getName();
            // system/operations 只要有 run_command 或 manage_service 任一工具就注入，两个都没开才跳过
            if ("system/operations".equals(sectionName) && availableTools != null
                    && !availableTools.contains(ToolNames.RUN_COMMAND)
                    && !availableTools.contains(ToolNames.MANAGE_SERVICE)) {
                continue;
            }
            Parsed parsed = PromptTemplateLoader.parseFrontmatter(sectionName, get(sectionName));
            // 代码里声明的 requiresTools 优先于模板头部 frontmatter
            Set<String> requires = !section.getRequiresTools().isEmpty()
                    ? section.getRequiresTools()
                    : parsed.getRequires();
            if (availableTools != null && !requires.isEmpty() && !availableTools.containsAll(requires)) {
                continue;
            }
            String text = PromptTemplateLoader.interpolate(sectionName, parsed.getBody(), resolvedVars).strip();
            if (text.isEmpty()) continue;
            String category = "system/skills".equals(sectionName)
                    ? "skills"
                    : "system/tools-spawn".equals(sectionName) ? "agents" : "system";
            sections.add(new Source(category, text));
        }
        return List.copyOf(sections);
    }

    /**
     * 渲染单段模板（头部 frontmatter 不进入正文）
     */
    public String render(String name, Map<String, String> variables) {
        Parsed parsed = PromptTemplateLoader.parseFrontmatter(name, get(name));
        return PromptTemplateLoader.interpolate(name, parsed.getBody(), variables);
    }

    /**
     * 读取模板原文，不做变量替换
     */
    public String get(String name) {
        return loader.get(name);
    }

    /**
     * 生成系统提示词常用的环境变量（platform / today / workspace），调用方可在此基础上追加键
     */
    public static Map<String, String> environment(String workspace) {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("platform", platform());
        variables.put("today", LocalDate.now().toString());
        variables.put("workspace", workspaceName(workspace));
        return Map.copyOf(variables);
    }

    static String normalizedModelFamily(ModelProfile profile) {
        return PromptGuidance.normalizedModelFamily(profile);
    }

    static String renderToolGuidance(Set<String> availableTools) {
        return PromptGuidance.renderToolGuidance(availableTools);
    }

    static Parsed parseFrontmatter(String name, String template) {
        return PromptTemplateLoader.parseFrontmatter(name, template);
    }

    /**
     * 拼出当前运行系统的平台描述（操作系统 + CPU 架构）
     */
    private static String platform() {
        String os = System.getProperty("os.name", "unknown").strip();
        String arch = System.getProperty("os.arch", "").strip();
        return arch.isEmpty() ? os : os + " / " + arch;
    }

    /**
     * 从工作区路径提取目录名供提示词展示，避免把整段本机绝对路径硬塞进系统提示词
     */
    private static String workspaceName(String workspace) {
        if (workspace == null || workspace.isBlank()) {
            return "当前工作区";
        }
        try {
            Path fileName = Path.of(workspace).normalize().getFileName();
            return fileName == null ? workspace.strip() : fileName.toString();
        } catch (RuntimeException e) {
            return workspace.strip();
        }
    }
}
