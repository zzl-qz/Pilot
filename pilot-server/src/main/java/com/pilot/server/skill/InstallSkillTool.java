package com.pilot.server.skill;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillProblem;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.ObjectMapper;

/**
 * 面向模型的技能安装工具入口：仅按用户指定来源执行预览与纯文件复制安装，不运行包内脚本。
 */
@ToolMeta(name = "install_skill")
public class InstallSkillTool extends BoundTool<InstallSkillTool.Args> {

    private static final Set<String> VALID_ACTIONS = Set.of("inspect", "install"); // 允许的操作类型
    private static final Set<String> VALID_SCOPES = Set.of("project", "user"); // 允许的安装作用域

    public record Args(@Param(desc = "inspect 查看候选；install 下载并安装", enumValues = {
        "inspect", "install"}) String action,
        @Param(desc = "技能目录、SKILL.md 或 Git 仓库的 HTTP(S) 链接，也支持本机绝对目录", required = false) String source,
        @Param(desc = "可选：上次返回的预览 token，复用下载内容；与 source 二选一", required = false) String token,
        @Param(desc = "选择安装的技能名；只有一个候选时可省略", required = false) List<String> names,
        @Param(desc = "默认 project；用户明确要求所有项目共享时用 user", required = false,
            enumValues = {"project", "user"}) String scope,
        @Param(desc = "可选：分支、标签或提交；带斜杠的分支须明确指定", required = false) String ref,
        @Param(desc = "可选：仓库内技能相对目录", required = false) String path,
        @Param(desc = "默认 false；只有用户明确要求替换已有技能才用 true", required = false, strict = true) Boolean overwrite) {
    }

    private final SkillInstallService installer; // 技能暂存预览与安装服务
    private final SkillService skills; // 技能目录解析服务
    private final ObjectMapper mapper; // JSON 结果序列化器
    private final String workspace; // 当前会话工作区路径（允许为 null）

    public InstallSkillTool(SkillInstallService installer, SkillService skills, ObjectMapper mapper, String workspace) {
        super(Args.class);
        this.installer = Checks.isNotNull(installer, "installer 不能为空");
        this.skills = Checks.isNotNull(skills, "skills 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.workspace = workspace;
    }

    @Override
    public String execute(Args args) {
        try {
            String action = args == null ? null : args.action();
            if (action == null || !VALID_ACTIONS.contains(action)) {
                return "ERROR: action 必须是 inspect 或 install";
            }
            String scope = args.scope();
            if (scope != null && !VALID_SCOPES.contains(scope)) {
                return "ERROR: scope 必须是 project 或 user";
            }
            String source = args.source();
            String token = args.token();
            if ((source == null) == (token == null)) {
                return "ERROR: 请提供 source 或 token，不能同时提供";
            }
            List<String> names = args.names() == null ? new ArrayList<>() : new ArrayList<>(args.names());
            if (names.stream().anyMatch(name -> name == null || name.isBlank())) {
                return "ERROR: names 必须是非空技能名列表";
            }

            // 提供 source 时先拉取预览，再视动作类型或候选数量决定返回预览还是直接安装
            if (source != null) {
                String resolvedSource = resolveSource(source);
                if (resolvedSource == null) {
                    return "ERROR: 安装技能失败：缺少工作区上下文，禁止通过工具读取宿主机本地路径";
                }
                SkillInstallService.Preview preview = installer.preview(resolvedSource, workspace, args.ref(),
                    args.path());
                token = preview.token();
                if (preview.candidates().stream().noneMatch(SkillInstallService.Candidate::valid)) {
                    return "ERROR: " + mapper.writeValueAsString(
                        Map.of("status", "no_valid_skills", "preview", preview, "message", "未找到可安装的技能，请检查链接和候选的校验原因。"));
                }
                if ("inspect".equals(action)
                    || (names.isEmpty() && (preview.candidates().size() != 1 || !preview.candidates().getFirst().valid()))) {
                    return mapper.writeValueAsString(
                        Map.of("status", "inspect".equals(action) ? "inspected" : "selection_required", "preview",
                            preview, "message", "根据用户需求选择候选技能，再用 token 和 names 安装；没有明确选择时询问用户，不要安装整个集合。"));
                }
                if (names.isEmpty()) {
                    names.add(preview.candidates().getFirst().name());
                }
            } else if ("inspect".equals(action)) {
                return "ERROR: inspect 需要 source；已有 token 可直接选择 names 安装";
            }

            boolean project = !"user".equals(scope);
            SkillInstallService.InstallResult installed = installer.install(token, names.stream().distinct().toList(),
                project, workspace, Boolean.TRUE.equals(args.overwrite()));
            SkillCatalog catalog = skills.catalogFor(workspace);
            Path root = (project ? skills.projectRootFor(workspace) : skills.userRootOf()).toAbsolutePath().normalize();

            List<Map<String, Object>> results = new ArrayList<>();
            boolean anyInstalled = false;
            for (SkillInstallService.Outcome outcome : installed.results()) {
                if ("installed".equals(outcome.status())) {
                    anyInstalled = true;
                }
                results.add(buildOutcomeMap(outcome, catalog, root));
            }
            String response = mapper.writeValueAsString(Map.of("token", token, "results", results, "next",
                "对 available=true 的技能立即用 use_skill 加载，检查指引里的依赖、运行环境和配置，按现有权限完成必要设置与验证；只有下载成功不能宣称依赖或执行已验证。缺少凭据须向用户说明，不能编造。"));
            return anyInstalled ? response : "ERROR: " + response;
        } catch (RuntimeException failure) {
            return "ERROR: 安装技能失败：" + failure.getMessage();
        }
    }

    private String resolveSource(String source) {
        String lower = source.strip().toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return source;
        }
        if (workspace == null || workspace.isBlank()) {
            return null;
        }
        return new PathValidator(Path.of(workspace)).resolve(source).toString();
    }

    private static Map<String, Object> buildOutcomeMap(SkillInstallService.Outcome outcome, SkillCatalog catalog,
        Path root) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", outcome.name());
        result.put("status", outcome.status());
        if (outcome.reason() != null) {
            result.put("reason", outcome.reason());
        }
        if ("installed".equals(outcome.status())) {
            Path directory = root.resolve(outcome.name());
            boolean available = catalog.find(outcome.name())
                .map(skill -> skill.manifest().directory().equals(directory)).orElse(false);
            result.put("directory", directory.toString());
            result.put("available", available);
            if (!available) {
                result.put("reason",
                    catalog.invalid().stream().filter(problem -> problem.name().equals(outcome.name()))
                        .map(SkillProblem::reason).findFirst()
                        .orElse("同名项目技能优先；本次安装的用户技能未在当前会话生效"));
            }
        }
        return result;
    }
}
