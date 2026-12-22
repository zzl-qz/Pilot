package com.pilot.core.prompt;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ContextComposition.Source;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ToolDefinition;
import com.pilot.kit.util.Checks;

/**
 * 提示词仓库：喂给模型的指令性文本放在 {@code prompts/} 目录里维护，Java 代码只引用名字。
 *
 * <p>目录结构（classpath 与外部目录同名，外部优先）：
 * <pre>
 * prompts/system/base.md            身份、边界、意图判定
 * prompts/system/workflow.md        调研、计划、编辑、验证
 * prompts/system/operations.md      进程、端口、自修改与故障处理
 * prompts/system/tools.md           工具选择策略（跨工具约束）
 * prompts/system/skills.md          技能目录段（requires: use_skill，{{skills}} 为目录数据）
 * prompts/system/tools-spawn.md     独立调研工具指导（requires: spawn_agent）
 * prompts/system/tools-dispatch.md  并行派发工具指导（requires: dispatch_agents）
 * prompts/system/orchestration.md   证据与风险（对单 Agent 也成立的条款）
 * prompts/system/dispatch.md        多智能体调度（requires: dispatch_agents）
 * prompts/system/output.md          结论格式
 * prompts/model/deepseek-coding.md  DeepSeek 计划审批流编码请求的薄增量指引
 * prompts/model/deepseek-direct.md  DeepSeek 直接编码请求的薄增量指引
 * prompts/model/openai-coding.md    OpenAI / Codex apply_patch 生态薄增量指引
 * prompts/model/claude-coding.md    Claude 单一 edit_file 生态薄增量指引
 * prompts/model/gemini-coding.md    Gemini 单一 edit_file 生态薄增量指引
 * prompts/context/repository.md     仓库快照（顶层结构 / git / 构建方式）
 * prompts/system/project-rules.md   项目约定（只认 AGENTS.md）
 * prompts/system/plan-context.md    计划注入（{{planItems}}）
 * prompts/system/plan-done.md       计划已全部完成时的提醒
 * prompts/tools/&lt;name&gt;.md           每个工具的描述，名字必须与 Tool.name() 一致
 * prompts/completion/verify.md      收尾前的验证要求
 * prompts/completion/review.md      有改动时的收尾自审
 * prompts/completion/review-readonly.md  只读调研任务的自审
 * prompts/completion/act.md        实现类目标没有任何改动就想收尾时的催办
 * prompts/compact/summary.md        上下文压缩摘要
 * prompts/plan/continue.md          计划未完成时的自动继续（{{openSteps}}）
 * prompts/goal/continue.md          Goal 跨轮继续合同（目标 / 缺口 / 唯一下一动作）
 * prompts/goal/protocol.md          显式 /goal 持续目标推进协议
 * prompts/goal/review.md            Goal 独立完成核验合同
 * prompts/loop/stuck-nudge.md       运行时检测停滞后的换路提醒
 * prompts/loop/budget-wind-down.md  执行段预算收尾合同
 * prompts/subagent/task.md          子代理任务说明（{{task}}）
 * prompts/subagent/base.md          子 Agent 系统提示（{{taskId}} / {{scope}} / {{risk}}）
 * prompts/subagent/job.md           子 Agent 的具体任务（{{title}} / {{goal}} / {{note}}）
 * </pre>
 *
 * <p>system 段落可以在文件头声明 frontmatter（首行 {@code ---}，{@code requires:} 一键，再一行
 * {@code ---}），声明该段依赖的工具，如 {@code requires: [dispatch_agents]}；组装时这些工具
 * 不在可用集合里，整段跳过——工具未注册，用法教学就不该出现在提示词里。
 * frontmatter 只支持 {@code requires} 一个键，出现其他键或格式非法时抛异常：
 * 与变量缺失同一哲学，破损的提示词不应该被静默送进模型。
 *
 * <p>模板变量写作 {@code {{name}}}，渲染时缺失即抛异常（宁可当场失败，也不要给模型一段
 * 带占位符的破损提示词）。classpath 资源不可变，读一次缓存；外部目录每次读盘，
 * 因此调提示词不需要重新打包，只要重启服务或等下一次运行。
 *
 * <p>外部目录通过系统属性 {@code pilot.prompts.dir} 或环境变量 {@code PILOT_PROMPTS_DIR} 指定。
 * 只覆盖个别文件也可以：缺失的文件回落到 classpath 版本。
 */
public final class PromptLibrary {

    public static final String DIR_PROPERTY = "pilot.prompts.dir";
    public static final String DIR_ENV = "PILOT_PROMPTS_DIR";
    private static final Set<String> CODING_WORKFLOW_TOOLS =
        Set.of(ToolNames.READ_FILE, ToolNames.EDIT_FILE, ToolNames.CLASSIFY_REQUEST, ToolNames.REQUEST_PLAN_APPROVAL);
    private static final Set<String> DIRECT_CODING_TOOLS =
        Set.of(ToolNames.READ_FILE, ToolNames.EDIT_FILE, ToolNames.RUN_COMMAND);
    private static final Set<String> PATCH_CODING_TOOLS =
        Set.of(ToolNames.READ_FILE, ToolNames.APPLY_PATCH, ToolNames.RUN_COMMAND);

    /**
     * 按端点厂商或归一化模型家族（兼容中转/多模型网关）与实际暴露工具集声明薄尾部增量指引（首条命中生效）。
     * 主系统提示词跨模型保持统一精简，仅对经实测确认存在稳定家族偏差的模型挂接 ≤10 行静态尾部补丁；
     * 依赖具体工具（如 {@code apply_patch} 或 {@code edit_file}）的规则在工具未暴露时自动跳过，避免与当前编辑模式自相矛盾。
     */
    private static final List<ModelGuidanceRule> MODEL_GUIDANCE_RULES =
        List.of(new ModelGuidanceRule(ModelProfile.PROVIDER_DEEPSEEK, CODING_WORKFLOW_TOOLS, "model/deepseek-coding"),
            new ModelGuidanceRule(ModelProfile.PROVIDER_DEEPSEEK, DIRECT_CODING_TOOLS, "model/deepseek-direct"),
            new ModelGuidanceRule(ModelProfile.PROVIDER_OPENAI, PATCH_CODING_TOOLS, "model/openai-coding"),
            new ModelGuidanceRule(ModelProfile.PROVIDER_ANTHROPIC, DIRECT_CODING_TOOLS, "model/claude-coding"),
            new ModelGuidanceRule(ModelProfile.PROVIDER_GEMINI, DIRECT_CODING_TOOLS, "model/gemini-coding"));

    private static final Set<String> MODEL_GUIDANCE_FAMILIES =
        MODEL_GUIDANCE_RULES.stream().map(ModelGuidanceRule::family).collect(Collectors.toUnmodifiableSet());

    private record ModelGuidanceRule(String family, Set<String> requiredTools, String section) {
        boolean matches(ModelProfile profile, Set<String> toolNames) {
            return family.equals(normalizedModelFamily(profile)) && toolNames.containsAll(requiredTools);
        }
    }

    /** 归一化模型家族：优先认官方 provider，也从 model 名称（自动剥离供应商前缀）识别中转端点上的同家族模型。 */
    static String normalizedModelFamily(ModelProfile profile) {
        if (profile == null) {
            return "";
        }
        String provider = profile.provider() == null ? "" : profile.provider().strip().toLowerCase(Locale.ROOT);
        if (ModelProfile.PROVIDER_DEEPSEEK.equals(provider)) {
            return ModelProfile.PROVIDER_DEEPSEEK;
        }
        String model = profile.model() == null ? "" : profile.model().strip().toLowerCase(Locale.ROOT);
        int slash = model.lastIndexOf('/');
        String base = slash >= 0 ? model.substring(slash + 1) : model;
        if (base.startsWith("deepseek")) {
            return ModelProfile.PROVIDER_DEEPSEEK;
        }
        if (base.startsWith("claude")) {
            return ModelProfile.PROVIDER_ANTHROPIC;
        }
        if (base.startsWith("gpt-") || base.startsWith("codex") || base.startsWith("o1") || base.startsWith("o3")
            || base.startsWith("o4")) {
            return ModelProfile.PROVIDER_OPENAI;
        }
        if (base.startsWith("gemini")) {
            return ModelProfile.PROVIDER_GEMINI;
        }
        if (base.startsWith("glm")) {
            return ModelProfile.PROVIDER_GLM;
        }
        if (ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE.equals(provider)) {
            return ModelProfile.PROVIDER_ANTHROPIC;
        }
        return provider;
    }

    /**
     * 系统提示词注册表：按 order 稀疏分配拼接顺序，requiresTools 声明依赖
     * （代码声明优先于 md 头部 frontmatter）。新增段落取区间空隙值。
     */
    private static final List<SystemSection> SYSTEM_SECTIONS = List.of(new SystemSection("system/base", 0),
        new SystemSection("system/workflow", 100), new SystemSection("system/operations", 120),
        new SystemSection("system/deliverables", 150, Set.of("publish_artifact")),
        new SystemSection("system/tools", 200),
        new SystemSection("system/tools-spawn", 300, Set.of(ToolNames.SPAWN_AGENT)),
        new SystemSection("system/browser", 350, Set.of(ToolNames.BROWSER_AGENT)),
        new SystemSection("system/orchestration", 400), new SystemSection("system/output", 9000),
        new SystemSection("system/skills", 9100, Set.of(ToolNames.USE_SKILL)));

    /** frontmatter 解析结果：声明的依赖工具 + 去掉声明头之后的正文。 */
    private record Parsed(Set<String> requires, String body) {
    }

    private static final String CLASSPATH_ROOT = "prompts/";
    private static final String SUFFIX = ".md";
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.-]+)\\s*}}");

    private static volatile PromptLibrary standard;

    private final Path externalDir;
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    /** @param externalDir 外部提示词目录，{@code null} 表示只用 classpath */
    public PromptLibrary(Path externalDir) {
        this.externalDir = externalDir;
    }

    /** 只用打包进来的提示词。 */
    public static PromptLibrary classpathOnly() {
        return new PromptLibrary(null);
    }

    /** 进程内共享实例：外部目录配置只在第一次调用时解析一次。 */
    public static PromptLibrary standard() {
        PromptLibrary current = standard;
        if (current == null) {
            synchronized (PromptLibrary.class) {
                current = standard;
                if (current == null) {
                    current = new PromptLibrary(configuredDir());
                    standard = current;
                }
            }
        }
        return current;
    }

    /** 拼出完整系统提示词：各段用空行隔开，去掉每段首尾空白。不过滤依赖工具的段。 */
    public String system(Map<String, String> variables) {
        return system(variables, null);
    }

    /**
     * 拼出完整系统提示词，并按实际可用工具过滤段落。
     *
     * <p>段落顺序由注册表的 order 决定（越动态的段越靠后）；依赖声明取注册表与 frontmatter
     * 中的前者：代码声明优先，没有时回落到 md 标记。
     *
     * @param availableTools 本轮会话实际注册的工具名；{@code null} 表示不过滤（全部段落注入）。
     *                       声明了依赖且其中任一工具不在集合里时，整段跳过。
     */
    public String system(Map<String, String> variables, Set<String> availableTools) {
        return systemParts(variables, availableTools).stream().map(Source::text).collect(Collectors.joining("\n\n"));
    }

    /** 仅对当前路由的请求副本在尾部追加静态薄指引，历史和其他家族始终沿用原系统提示以保护 KV 前缀缓存。 */
    public String withModelGuidance(String systemPrompt, ModelProfile profile, List<ToolDefinition> definitions) {
        if (profile == null || !MODEL_GUIDANCE_FAMILIES.contains(normalizedModelFamily(profile)) || systemPrompt == null
            || systemPrompt.isBlank() || definitions == null || definitions.isEmpty()) {
            return systemPrompt;
        }
        Set<String> names = definitions.stream().map(ToolDefinition::name).collect(Collectors.toSet());
        String section = resolveModelGuidanceSection(profile, names);
        if (section == null) {
            return systemPrompt;
        }
        String guidance = render(section, Map.of()).strip();
        return guidance.isEmpty() || systemPrompt.endsWith(guidance) ? systemPrompt : systemPrompt + "\n\n" + guidance;
    }

    private static String resolveModelGuidanceSection(ModelProfile profile, Set<String> toolNames) {
        for (ModelGuidanceRule rule : MODEL_GUIDANCE_RULES) {
            if (rule.matches(profile, toolNames)) {
                return rule.section();
            }
        }
        return null;
    }

    /** 同一份实际渲染结果供请求与上下文分项使用，避免 UI 猜测标题或重复计算。 */
    public List<Source> systemParts(Map<String, String> variables, Set<String> availableTools) {
        List<SystemSection> ordered =
            SYSTEM_SECTIONS.stream().sorted(Comparator.comparingInt(SystemSection::order)).toList();
        Map<String, String> resolvedVars = withDynamicToolGuidance(variables, availableTools);
        List<Source> sections = new ArrayList<>(ordered.size());
        for (SystemSection section : ordered) {
            if ("system/operations".equals(section.name()) && availableTools != null
                && !availableTools.contains(ToolNames.RUN_COMMAND)
                && !availableTools.contains(ToolNames.MANAGE_SERVICE)) {
                continue;
            }
            Parsed parsed = parseFrontmatter(section.name(), get(section.name()));
            Set<String> requires = !section.requiresTools().isEmpty() ? section.requiresTools() : parsed.requires();
            if (availableTools != null && !requires.isEmpty() && !availableTools.containsAll(requires)) {
                continue;
            }
            String text = interpolate(section.name(), parsed.body(), resolvedVars).strip();
            if (!text.isEmpty()) {
                String category = section.name().equals("system/skills") ? "skills"
                    : "system/tools-spawn".equals(section.name()) ? "agents" : "system";
                sections.add(new Source(category, text));
            }
        }
        return List.copyOf(sections);
    }

    private static Map<String, String> withDynamicToolGuidance(Map<String, String> variables,
        Set<String> availableTools) {
        if (variables != null && variables.containsKey("toolGuidance")) {
            return variables;
        }
        Map<String, String> merged = new LinkedHashMap<>();
        if (variables != null) {
            merged.putAll(variables);
        }
        merged.put("toolGuidance", renderToolGuidance(availableTools));
        return merged;
    }

    /** 按本轮实际启用的工具动态渲染精简 1 行用法规则，绝不注入未启用工具的死规则。 */
    static String renderToolGuidance(Set<String> availableTools) {
        List<String> lines = new ArrayList<>();
        appendReadGuidance(lines, availableTools);
        appendEditGuidance(lines, availableTools);
        appendCommandGuidance(lines, availableTools);
        appendControlGuidance(lines, availableTools);
        return String.join("\n", lines);
    }

    private static boolean hasTool(Set<String> availableTools, String name, boolean includeWhenUnfiltered) {
        return availableTools == null ? includeWhenUnfiltered : availableTools.contains(name);
    }

    private static void appendReadGuidance(List<String> lines, Set<String> tools) {
        List<String> readTools = new ArrayList<>(3);
        if (hasTool(tools, ToolNames.READ_FILE, true)) {
            readTools.add("`read_file`");
        }
        if (hasTool(tools, ToolNames.GLOB_FILES, true)) {
            readTools.add("`glob_files`");
        }
        if (hasTool(tools, ToolNames.SEARCH_TEXT, true)) {
            readTools.add("`search_text`");
        }
        if (!readTools.isEmpty()) {
            lines.add("- **读与搜**：优先用 " + String.join(" / ", readTools) + "（支持图片/PDF），不用 shell `cat`/`grep`/`find`。");
        }
    }

    private static void appendEditGuidance(List<String> lines, Set<String> tools) {
        boolean hasEdit = hasTool(tools, ToolNames.EDIT_FILE, true);
        boolean hasCreate = hasTool(tools, ToolNames.CREATE_FILE, true);
        boolean hasPatch = hasTool(tools, ToolNames.APPLY_PATCH, false);
        if (!hasEdit && !hasCreate && !hasPatch) {
            return;
        }
        if (hasPatch && !hasEdit && !hasCreate) {
            lines.add("- **改与写**：统一用 `apply_patch` 完成文件增删改（关联改动合为单次原子补丁，每 hunk 带 2–3 行唯一上下文，无需再启用其他编辑工具）。");
            return;
        }
        List<String> clauses = new ArrayList<>(3);
        if (hasEdit) {
            clauses.add("已有文件用 `edit_file`（单文件多处合为 `edit_file(edits=[...])`，跨文件用 `files=[...]` 或并行发出"
                + (hasPatch ? "" : "，无需再启用补丁工具") + "）");
        }
        if (hasCreate) {
            clauses.add("新建用 `create_file`");
        }
        if (hasPatch) {
            clauses.add("补丁用 `apply_patch`");
        }
        lines.add("- **改与写**：" + String.join("，", clauses) + "。");
    }

    private static void appendCommandGuidance(List<String> lines, Set<String> tools) {
        if (hasTool(tools, ToolNames.MANAGE_SERVICE, true)) {
            lines.add("- **本地服务**：用 `manage_service(action=\"detect\")` / `start` 起停探活，勿用裸 `run_command` 挂服务。");
        }
        if (hasTool(tools, ToolNames.RUN_COMMAND, true)) {
            String statusHint = hasTool(tools, ToolNames.COMMAND_STATUS, true) ? "，转后台用 `command_status`" : "";
            lines.add("- **命令**：构建/测试/lint/git 用 `run_command`（默认前台" + statusHint + "）。");
        }
        if (hasTool(tools, "code_diagnostics", false)) {
            lines.add("- **诊断**：改码后可用 `code_diagnostics` 核对编译与类型错误。");
        }
    }

    private static void appendControlGuidance(List<String> lines, Set<String> tools) {
        if (hasTool(tools, ToolNames.ASK_USER, true)) {
            lines.add("- **澄清**：实质需求分歧时先读代码再用 `ask_user` 给 2–3 选项（首项 `(Recommended)`）。");
        }
        if (hasTool(tools, ToolNames.UPDATE_PLAN, true)) {
            lines.add("- **进度**：≥3 步复杂任务用 `update_plan` 同步。");
        }
        if (hasTool(tools, "enable_tools", true)) {
            lines.add("- **扩展**：缺能力（联网/办公/浏览器/MCP）时用 `enable_tools` 按需开启。");
        }
        if (hasTool(tools, ToolNames.REQUEST_PLAN_APPROVAL, false)) {
            lines.add("- **审批**：先用 `request_plan_approval` 提交含 `verification` 的计划获批再改码。");
        }
    }

    /** 单段渲染，用于 plan / subagent 这类运行时拼接的片段；头部 frontmatter 不进正文。 */
    public String render(String name, Map<String, String> variables) {
        Parsed parsed = parseFrontmatter(name, get(name));
        return interpolate(name, parsed.body(), variables);
    }

    private String interpolate(String name, String template, Map<String, String> variables) {
        Matcher matcher = VARIABLE.matcher(template);
        StringBuilder out = new StringBuilder(template.length() + 64);
        while (matcher.find()) {
            String key = matcher.group(1);
            String value =
                Checks.isNotNull(variables == null ? null : variables.get(key), () -> new IllegalArgumentException(
                    "提示词 " + name + " 引用了未提供的变量 {{" + key + "}}；已提供：" + keys(variables)));
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /**
     * 解析段落头部的 frontmatter：首行 {@code ---}，若干 {@code key: value}，再一行 {@code ---}。
     *
     * <p>只支持 {@code requires} 一个键，值为逗号分隔或方括号包裹的工具名列表；
     * 没有 frontmatter 时原文即正文。格式非法一律抛异常，不静默降级。
     */
    static Parsed parseFrontmatter(String name, String template) {
        String text = template == null ? "" : template;
        List<String> lines = text.lines().toList();
        if (lines.isEmpty() || !"---".equals(lines.get(0).strip())) {
            return new Parsed(Set.of(), text);
        }
        int end = -1;
        for (int i = 1; i < lines.size(); i++) {
            if ("---".equals(lines.get(i).strip())) {
                end = i;
                break;
            }
        }
        Checks.isTrue(end >= 0, () -> new IllegalArgumentException("提示词 " + name + " 的 frontmatter 缺少结束分隔符 ---"));
        Set<String> requires = new LinkedHashSet<>();
        for (int i = 1; i < end; i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            Checks.isTrue(colon >= 0,
                () -> new IllegalArgumentException("提示词 " + name + " 的 frontmatter 行无法解析：" + line));
            String key = line.substring(0, colon).strip();
            String value = line.substring(colon + 1).strip();
            Checks.isTrue("requires".equals(key),
                () -> new IllegalArgumentException("提示词 " + name + " 的 frontmatter 不支持的键：" + key + "（只支持 requires）"));
            requires.addAll(toolList(value));
        }
        String body = String.join("\n", lines.subList(end + 1, lines.size()));
        return new Parsed(Set.copyOf(requires), body);
    }

    /** {@code [a, b]} / {@code a, b} / {@code a} 三种写法统一成工具名列表。 */
    private static List<String> toolList(String value) {
        String list = value.strip();
        Checks.isTrue(list.startsWith("[") == list.endsWith("]"),
            () -> new IllegalArgumentException("frontmatter requires 列表括号不成对：" + value));
        if (list.startsWith("[")) {
            list = list.substring(1, list.length() - 1);
        }
        return Arrays.stream(list.split("[,，]")).map(String::strip).filter(item -> !item.isEmpty()).toList();
    }

    /** 读取模板原文，不做变量替换。 */
    public String get(String name) {
        requireValidName(name);
        if (externalDir != null) {
            Path file = externalDir.resolve(name + SUFFIX);
            if (Files.isRegularFile(file)) {
                return readFile(file);
            }
        }
        return cache.computeIfAbsent(name, this::readClasspath);
    }

    /** 系统提示词常用的环境变量，调用方可以在此基础上追加自己需要的键。 */
    public static Map<String, String> environment(String workspace) {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("platform", platform());
        variables.put("today", LocalDate.now().toString());
        variables.put("workspace", workspaceName(workspace));
        return Map.copyOf(variables);
    }

    private static String platform() {
        String os = System.getProperty("os.name", "unknown").strip();
        String arch = System.getProperty("os.arch", "").strip();
        return arch.isEmpty() ? os : os + " / " + arch;
    }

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

    private static String keys(Map<String, String> variables) {
        return variables == null || variables.isEmpty() ? "（空）" : String.join(", ", variables.keySet());
    }

    private static void requireValidName(String name) {
        Checks.isNotBlank(name, () -> new IllegalArgumentException("提示词名字不能为空"));
        Checks.isTrue(!name.contains("..") && !name.startsWith("/") && !name.startsWith("\\"),
            () -> new IllegalArgumentException("非法的提示词名字：" + name));
    }

    private String readClasspath(String name) {
        String resource = CLASSPATH_ROOT + name + SUFFIX;
        try (InputStream in = PromptLibrary.class.getClassLoader().getResourceAsStream(resource)) {
            Checks.isTrue(in != null, () -> new IllegalStateException(
                "找不到提示词资源 " + resource + "；确认它位于 pilot-core/src/main/resources/prompts 并且已打包"));
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("读取提示词资源失败：" + resource, e);
        }
    }

    private static String readFile(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("读取提示词文件失败：" + file, e);
        }
    }

    private static Path configuredDir() {
        String configured = System.getProperty(DIR_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(DIR_ENV);
        }
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path dir = Path.of(configured.strip()).toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(dir),
            () -> new IllegalStateException("提示词目录不存在：" + dir + "（来自系统属性 " + DIR_PROPERTY + " 或环境变量 " + DIR_ENV + "）"));
        return dir;
    }
}
