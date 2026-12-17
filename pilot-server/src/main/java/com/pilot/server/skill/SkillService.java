package com.pilot.server.skill;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.plugin.PluginBundle;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.skill.Skill;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillManifest;
import com.pilot.core.skill.SkillSource;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.plugin.PluginBundleService;
import com.pilot.server.store.PilotDataDir;

/**
 * 会话与技能目录的装配点。
 *
 * <p>技能是提示词不是代码：激活的全部效果是注入指引文本，动作仍走既有工具与权限模型。
 * 三级来源——项目级 {@code <workspace>/.pilot/skills}（及 .agents/.claude/.cursor 兼容目录）、
 * 用户级 {@code <pilot.data.dir>/skills}（本机个人库）、内置技能包——同名时靠前来源遮蔽靠后来源；
 * 项目/用户技能默认常驻目录，内置技能默认按需发现（{@code use_skill(query=...)}），可由用户置顶或禁用。
 */
@Component
public class SkillService {
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();
    private static final Pattern VALID_NAME = Pattern.compile("^[a-z][a-z0-9_-]{0,63}$");

    private final SkillProperties properties;
    private final AgentProperties agentProperties;
    private final PilotDataDir dataDir;
    private final SkillPreferencesStore preferences;
    private final Path userHome;
    private PluginBundleService pluginBundles;

    @Autowired
    public SkillService(SkillProperties properties, AgentProperties agentProperties, PilotDataDir dataDir,
        SkillPreferencesStore preferences) {
        this(properties, agentProperties, dataDir, preferences, defaultUserHome());
    }

    public SkillService(SkillProperties properties, AgentProperties agentProperties, PilotDataDir dataDir) {
        this(properties, agentProperties, dataDir, new SkillPreferencesStore(dataDir), defaultUserHome());
    }

    SkillService(SkillProperties properties, AgentProperties agentProperties, PilotDataDir dataDir,
        SkillPreferencesStore preferences, Path userHome) {
        this.properties = properties;
        this.agentProperties = agentProperties;
        this.dataDir = dataDir;
        this.preferences = preferences;
        this.userHome = userHome == null ? defaultUserHome() : userHome.toAbsolutePath().normalize();
    }

    private static Path defaultUserHome() {
        String home = System.getProperty("user.home", ".");
        return Path.of(home == null || home.isBlank() ? "." : home).toAbsolutePath().normalize();
    }

    /** 可选挂载插件包服务：已启用插件包的 {@code skills/} 自动并入技能扫描。 */
    @Autowired(required = false)
    public void setPluginBundles(PluginBundleService pluginBundles) {
        this.pluginBundles = pluginBundles;
    }

    /** 技能体系总开关（安装器同样受它约束）。 */
    public boolean enabled() {
        return properties.enabled();
    }

    /** 项目级技能目录固定为 {@code <workspace>/.pilot/skills}：目录即协议，不设配置。 */
    public Path projectRootFor(String workspace) {
        return resolve(workspace).resolve(".pilot").resolve("skills");
    }

    private List<Path> projectRootsFor(String workspace) {
        Path root = resolve(workspace);
        return List.of(root.resolve(".pilot").resolve("skills"), root.resolve(".agent").resolve("skills"),
            root.resolve(".agents").resolve("skills"), root.resolve(".claude").resolve("skills"),
            root.resolve(".cursor").resolve("skills"));
    }

    private Path resolve(String workspace) {
        String target = workspace == null || workspace.isBlank() ? agentProperties.workspace() : workspace;
        return Path.of(target).toAbsolutePath().normalize();
    }

    /** 按工作区扫描完整三级技能来源（含已禁用技能，供设置页与详情预览展示）；关闭技能时返回 {@link SkillCatalog#EMPTY}。 */
    public SkillCatalog rawCatalogFor(String workspace) {
        if (!properties.enabled()) {
            return SkillCatalog.EMPTY;
        }
        List<SkillCatalog.Root> roots = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        for (Path projectDir : projectRootsFor(workspace)) {
            addRoot(roots, seen, projectDir, SkillSource.PROJECT);
        }
        addRoot(roots, seen, userRootOf(), SkillSource.USER);
        if (Boolean.TRUE.equals(properties.discoverUserCompat())) {
            for (Path compatDir : userCompatRoots()) {
                addRoot(roots, seen, compatDir, SkillSource.USER);
            }
        }
        if (pluginBundles != null) {
            for (PluginBundle bundle : pluginBundles.activeBundles(workspace)) {
                SkillSource source =
                    PluginBundle.SCOPE_WORKSPACE.equals(bundle.scope()) ? SkillSource.PROJECT : SkillSource.USER;
                for (Path dir : bundle.components().skillDirs()) {
                    addRoot(roots, seen, dir, source);
                }
            }
        }
        return SkillCatalog.scan(roots, Boolean.TRUE.equals(properties.builtin()));
    }

    private static void addRoot(List<SkillCatalog.Root> roots, Set<Path> seen, Path dir, SkillSource source) {
        if (dir == null) {
            return;
        }
        Path normalized = dir.toAbsolutePath().normalize();
        if (seen.add(normalized)) {
            roots.add(new SkillCatalog.Root(normalized, source));
        }
    }

    private List<Path> userCompatRoots() {
        return List.of(userHome.resolve(".agents").resolve("skills"), userHome.resolve(".agent").resolve("skills"),
            userHome.resolve(".claude").resolve("skills"), userHome.resolve(".cursor").resolve("skills"));
    }

    /** 按工作区返回已启用技能目录（过滤掉用户禁用的技能，供运行装配、{@code use_skill} 与快捷指令激活使用）。 */
    public SkillCatalog catalogFor(String workspace) {
        SkillCatalog raw = rawCatalogFor(workspace);
        SkillPreferencesStore.SkillPreferences prefs = preferences.load();
        if (prefs.disabledSkills().isEmpty()) {
            return raw;
        }
        return raw.filter(manifest -> isEnabled(manifest, prefs));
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

    /** 读取当前持久化技能偏好快照，供同批次状态判定复用。 */
    public SkillPreferencesStore.SkillPreferences preferences() {
        return preferences.load();
    }

    /** 指定技能名是否处于启用状态。 */
    public boolean isEnabled(String name) {
        return isEnabled(name, preferences.load());
    }

    /** 指定技能清单是否处于启用状态。 */
    public boolean isEnabled(SkillManifest manifest) {
        return manifest != null && isEnabled(manifest, preferences.load());
    }

    boolean isEnabled(SkillManifest manifest, SkillPreferencesStore.SkillPreferences prefs) {
        return manifest != null && isEnabled(manifest.name(), prefs);
    }

    private static boolean isEnabled(String name, SkillPreferencesStore.SkillPreferences prefs) {
        if (name == null || name.isBlank()) {
            return false;
        }
        return !prefs.disabledSkills().contains(name.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * 判断技能是否常驻系统提示词目录：项目技能与 Pilot 自管用户技能默认常驻；
     * 外部用户兼容目录（{@code ~/.agents/skills}、{@code ~/.claude/skills}、{@code ~/.cursor/skills} 等）
     * 与内置技能默认按需发现，避免第三方技能描述撑大首轮上下文或劫持内置能力（用户置顶后可常驻）。
     */
    public boolean isEager(SkillManifest manifest) {
        return manifest != null && isEager(manifest, preferences.load());
    }

    boolean isEager(SkillManifest manifest, SkillPreferencesStore.SkillPreferences prefs) {
        if (!isEnabled(manifest, prefs)) {
            return false;
        }
        String key = manifest.name().toLowerCase(Locale.ROOT);
        if (isUserCompatSkill(manifest)) {
            return prefs.pinnedBuiltins().contains(key);
        }
        if (manifest.source() != SkillSource.BUILTIN) {
            return true;
        }
        if (prefs.pinnedBuiltins().contains(key)) {
            return true;
        }
        if (prefs.unpinnedBuiltins().contains(key)) {
            return false;
        }
        return manifest.defaultEager();
    }

    boolean isUserCompatSkill(SkillManifest manifest) {
        if (manifest == null || manifest.source() != SkillSource.USER || manifest.directory() == null) {
            return false;
        }
        Path dir = manifest.directory().toAbsolutePath().normalize();
        Path pilotUserRoot = userRootOf().toAbsolutePath().normalize();
        if (dir.startsWith(pilotUserRoot)) {
            return false;
        }
        for (Path compatRoot : userCompatRoots()) {
            if (dir.startsWith(compatRoot.toAbsolutePath().normalize())) {
                return true;
            }
        }
        return false;
    }

    /** 更新技能的启用/常驻偏好并持久化。 */
    public SkillPreferencesStore.SkillPreferences skillState(String name, Boolean enabled, Boolean eager) {
        return preferences.update(name, enabled, eager);
    }

    /**
     * 安全卸载 {@code project} 或 {@code user} 来源的技能目录，并清理残留偏好。
     * 拒绝内置技能与非法路径；符号链接仅删链接本身，绝不穿透删除外部目标。
     *
     * @return 实际删除返回 {@code true}；目录不存在返回 {@code false}
     */
    public boolean uninstall(String workspace, String name, String source) {
        String normalizedSource = source == null ? "" : source.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue("project".equals(normalizedSource) || "user".equals(normalizedSource),
            () -> new IllegalArgumentException("仅允许卸载 project 或 user 来源的技能（内置技能不可卸载，可改为禁用）"));
        String normalizedName = name == null ? "" : name.strip();
        Checks.isTrue(VALID_NAME.matcher(normalizedName).matches(),
            () -> new IllegalArgumentException("非法的技能名：" + name));
        List<Path> roots = "project".equals(normalizedSource) ? projectRootsFor(workspace)
            : List.of(userRootOf().toAbsolutePath().normalize());
        for (Path root : roots) {
            Path normalizedRoot = root.toAbsolutePath().normalize();
            Path target = normalizedRoot.resolve(normalizedName).toAbsolutePath().normalize();
            Checks.isTrue(target.startsWith(normalizedRoot) && normalizedRoot.equals(target.getParent()),
                () -> new IllegalArgumentException("非法的技能目录路径：" + name));
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (!Files.isSymbolicLink(target) && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try {
                if (Files.isSymbolicLink(target)) {
                    Files.delete(target);
                } else {
                    FileTrees.delete(target);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("卸载技能失败：" + normalizedName, e);
            }
            preferences.remove(normalizedName);
            return true;
        }
        return false;
    }

    private static final int MAX_CATALOG_DESC_CHARS = 160;

    /**
     * 目录段数据（{@code system/skills.md} 的 {@code {{skills}}} 变量）：
     * 仅常驻技能逐行展开单行摘要，其余已启用的内置与外部兼容技能压缩为单行按需检索提示以节省提示词预算。
     */
    public String catalogText(SkillCatalog catalog) {
        SkillPreferencesStore.SkillPreferences prefs = preferences.load();
        List<String> lines = new ArrayList<>();
        int onDemandBuiltinCount = 0;
        int onDemandCompatCount = 0;
        for (SkillManifest manifest : catalog.list()) {
            if (!isEnabled(manifest, prefs)) {
                continue;
            }
            if (isEager(manifest, prefs)) {
                lines.add("- " + manifest.name() + "：" + compactDescription(manifest.description())
                    + (manifest.command() == null ? "" : "（快捷命令 " + manifest.command() + "）"));
            } else if (isUserCompatSkill(manifest)) {
                onDemandCompatCount++;
            } else {
                onDemandBuiltinCount++;
            }
        }
        if (onDemandBuiltinCount > 0 && onDemandCompatCount == 0) {
            lines.add("- （内置技能库另有 " + onDemandBuiltinCount
                + " 个按需技能未预加载；遇专项工程任务时可用 use_skill(query=\"关键词\") 检索或 use_skill(query=\"*\") 浏览，用户也可直接用 /快捷命令 触发）");
        } else if (onDemandBuiltinCount > 0) {
            lines.add("- （内置技能库另有 " + onDemandBuiltinCount + " 个按需技能、本机兼容目录另有 " + onDemandCompatCount
                + " 个扩展技能未预加载；仅在明确需要时用 use_skill(query=\"关键词\") 按需检索）");
        } else if (onDemandCompatCount > 0) {
            lines.add("- （本机兼容目录另有 " + onDemandCompatCount + " 个按需技能未预加载；仅在用户明确需要时用 use_skill(query=\"关键词\") 按需检索）");
        }
        return String.join("\n", lines);
    }

    private static String compactDescription(String description) {
        if (description == null || description.isBlank()) {
            return "";
        }
        String singleLine = description.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").strip();
        return singleLine.length() <= MAX_CATALOG_DESC_CHARS ? singleLine
            : singleLine.substring(0, MAX_CATALOG_DESC_CHARS) + "…";
    }

    /**
     * 显式激活文本：用户点名技能时作为首条 user 消息注入。
     *
     * @return 渲染结果；技能不存在或无效时返回 null，调用方注入说明而不是静默忽略
     */
    public String activateText(SkillCatalog catalog, String name) {
        if (catalog == null) {
            return null;
        }
        Skill skill = catalog.find(name).orElse(null);
        if (skill == null) {
            return null;
        }
        StringBuilder body = new StringBuilder();
        body.append("技能目录：").append(skill.manifest().directory()).append("\n\n").append(skill.body());
        String resources = formatResources(catalog, skill, name);
        if (!resources.isEmpty()) {
            body.append(resources);
        }
        return PROMPTS.render("skills/activate", Map.of("name", name, "body", body.toString().strip())).strip();
    }

    private static String formatResources(SkillCatalog catalog, Skill skill, String name) {
        List<String> files = skill.files();
        if (files.isEmpty()) {
            return "";
        }
        StringBuilder section =
            new StringBuilder("\n\n本技能附属资源（可用 use_skill(name=\"").append(name).append("\", file=\"...\") 按需读取）：\n");
        int included = 0;
        for (String file : files) {
            if (file.startsWith("scripts/") && skill.manifest().source() != SkillSource.BUILTIN) {
                Path resolved = safeResolveScriptPath(catalog, skill, file);
                if (resolved == null) {
                    continue;
                }
                section.append("- ").append(file).append("（脚本路径：").append(resolved).append("）\n");
                included++;
                continue;
            }
            if (!catalog.isSafeFileEntry(skill, file)) {
                continue;
            }
            section.append("- ").append(file).append('\n');
            included++;
        }
        return included == 0 ? "" : section.toString();
    }

    private static Path safeResolveScriptPath(SkillCatalog catalog, Skill skill, String file) {
        try {
            return catalog.resolveScriptPath(skill, file);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
