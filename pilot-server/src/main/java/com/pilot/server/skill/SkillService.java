package com.pilot.server.skill;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.skill.Skill;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillSource;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.store.PilotDataDir;

import lombok.RequiredArgsConstructor;

/**
 * 会话与技能目录的装配点。
 *
 * <p>技能是提示词不是代码：激活的全部效果是注入指引文本，动作仍走既有工具与权限模型。
 * 两级目录——项目级 {@code <workspace>/.pilot/skills}（随仓库走、可提交进项目 git）、
 * 用户级 {@code <pilot.data.dir>/skills}（本机个人库）——同名时项目级遮蔽用户级；
 * 每次 run 和 use_skill 重新扫描，安装和修改无需重开会话（与 {@code PromptLibrary} 外部目录同款热更新）。
 */
@Component
@RequiredArgsConstructor
public class SkillService {
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();

    private final SkillProperties properties;
    private final AgentProperties agentProperties;
    private final PilotDataDir dataDir;

    /** 技能体系总开关（安装器同样受它约束）。 */
    public boolean enabled() {
        return properties.enabled();
    }

    /** 项目级技能目录固定为 {@code <workspace>/.pilot/skills}：目录即协议，不设配置。 */
    public Path projectRootFor(String workspace) {
        return resolve(workspace).resolve(".pilot").resolve("skills");
    }

    private Path resolve(String workspace) {
        String target = workspace == null || workspace.isBlank() ? agentProperties.workspace() : workspace;
        return Path.of(target).toAbsolutePath().normalize();
    }

    /** 按工作区扫描三级技能来源（项目级 .pilot/.agents/.claude/.cursor &gt; 用户级 &gt; 内置）；关闭技能时返回 {@link SkillCatalog#EMPTY}。 */
    public SkillCatalog catalogFor(String workspace) {
        if (!properties.enabled()) {
            return SkillCatalog.EMPTY;
        }
        Path root = resolve(workspace);
        List<SkillCatalog.Root> roots = new ArrayList<>();
        roots.add(new SkillCatalog.Root(projectRootFor(workspace), SkillSource.PROJECT));
        roots.add(new SkillCatalog.Root(root.resolve(".agents").resolve("skills"), SkillSource.PROJECT));
        roots.add(new SkillCatalog.Root(root.resolve(".claude").resolve("skills"), SkillSource.PROJECT));
        roots.add(new SkillCatalog.Root(root.resolve(".cursor").resolve("skills"), SkillSource.PROJECT));
        roots.add(new SkillCatalog.Root(userRootOf(), SkillSource.USER));
        return SkillCatalog.scan(roots, Boolean.TRUE.equals(properties.builtin()));
    }

    /** 用户级技能目录：配置 > 环境变量 {@code PILOT_SKILLS_DIR} > {@code <dataDir>/skills}。 */
    public Path userRootOf() {
        if (properties.userDir() != null) {
            return Path.of(properties.userDir());
        }
        String fromEnv = System.getenv("PILOT_SKILLS_DIR");
        if (fromEnv != null && !fromEnv.isBlank()) {
            return Path.of(fromEnv.strip()).toAbsolutePath().normalize();
        }
        return dataDir.file("skills");
    }

    /**
     * 目录段数据（{@code system/skills.md} 的 {@code {{skills}}} 变量）：
     * 每技能一行，只放模型跨技能决策需要的信息；目录是 system 里唯一的技能出处（单一出处原则）。
     */
    public String catalogText(SkillCatalog catalog) {
        return catalog.list().stream()
            .map(manifest -> "- " + manifest.name() + "：" + manifest.description()
                + (manifest.command() == null ? "" : "（快捷命令 " + manifest.command() + "）"))
            .collect(Collectors.joining("\n"));
    }

    /**
     * 显式激活文本：用户点名技能时作为首条 user 消息注入。
     *
     * @return 渲染结果；技能不存在或无效时返回 null，调用方注入说明而不是静默忽略
     */
    public String activateText(SkillCatalog catalog, String name) {
        Skill skill = catalog.find(name).orElse(null);
        if (skill == null) {
            return null;
        }
        return PROMPTS.render("skills/activate", Map.of("name", name, "body", skill.body())).strip();
    }
}
