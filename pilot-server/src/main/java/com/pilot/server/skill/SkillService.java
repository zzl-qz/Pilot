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
 * 会话与技能目录的装配服务：统一扫描项目级、用户级与内置技能，管理启用/常驻偏好、安全卸载与提示词渲染。
 */
@Component
public class SkillService {

    private static final PromptLibrary PROMPTS = PromptLibrary.standard(); // 标准提示词模板库
    private static final Pattern VALID_NAME = Pattern.compile("^[a-z][a-z0-9_-]{0,63}$"); // 合法技能目录名校验
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 压缩技能摘要中的连续空白
    private static final int MAX_CATALOG_DESC_CHARS = 160; // 目录单行摘要最大字符数

    private final SkillProperties properties; // 技能功能开关与目录配置
    private final AgentProperties agentProperties; // 默认工作区配置
    private final PilotDataDir dataDir; // 应用数据目录
    private final SkillPreferencesStore preferences; // 启用/常驻偏好持久化存储
    private final Path userHome; // 当前用户主目录（用于兼容外部工具目录）
    private PluginBundleService pluginBundles; // 可选插件包服务（并入已启用插件技能目录）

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
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
        this.agentProperties = Checks.isNotNull(agentProperties, "agentProperties 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.preferences = Checks.isNotNull(preferences, "preferences 不能为空");
        this.userHome = userHome == null ? defaultUserHome() : userHome.toAbsolutePath().normalize();
    }

    /** 可选挂载插件包服务：已启用插件包的 skills/ 自动并入技能扫描。 */
    @Autowired(required = false)
    public void setPluginBundles(PluginBundleService pluginBundles) {
        this.pluginBundles = pluginBundles;
    }

    /** 技能体系总开关（安装器同样受它约束）。 */
    public boolean enabled() {
        return properties.enabled();
    }

    /** 项目级技能主目录（&lt;workspace&gt;/.pilot/skills）。 */
    public Path projectRootFor(String workspace) {
        return resolveWorkspace(workspace).resolve(".pilot").resolve("skills");
    }

    /** 按工作区扫描完整三级技能来源（含已禁用项，供设置页与详情预览）；关闭技能时返回空目录。 */
    public SkillCatalog rawCatalogFor(String workspace) {
        if (!properties.enabled()) {
            return SkillCatalog.EMPTY;
        }
        List<SkillCatalog.Root> roots = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        // 项目目录优先于用户目录，同名技能先用当前项目的版本。
        for (Path projectDir : projectRootsFor(workspace)) {
            addRoot(roots, seen, projectDir, SkillSource.PROJECT);
        }
        addRoot(roots, seen, userRootOf(), SkillSource.USER);
        // 其他工具使用的技能目录只有开启兼容发现后才扫描。
        if (Boolean.TRUE.equals(properties.discoverUserCompat())) {
            for (Path compatDir : userCompatRoots()) {
                addRoot(roots, seen, compatDir, SkillSource.USER);
            }
        }
        addPluginBundleRoots(workspace, roots, seen);
        return SkillCatalog.scan(roots, Boolean.TRUE.equals(properties.builtin()));
    }

    /** 插件包里的技能跟随插件的作用范围，工作区插件不会变成全局技能。 */
    private void addPluginBundleRoots(String workspace, List<SkillCatalog.Root> roots, Set<Path> seen) {
        if (pluginBundles == null) return;
        for (PluginBundle bundle : pluginBundles.activeBundles(workspace)) {
            SkillSource source =
                PluginBundle.SCOPE_WORKSPACE.equals(bundle.scope()) ? SkillSource.PROJECT : SkillSource.USER;
            addBundleSkillDirs(roots, seen, bundle, source);
        }
    }

    private static void addBundleSkillDirs(List<SkillCatalog.Root> roots, Set<Path> seen, PluginBundle bundle,
        SkillSource source) {
        for (Path dir : bundle.components().skillDirs()) {
            addRoot(roots, seen, dir, source);
        }
    }

    /** 按工作区返回已启用技能目录（过滤已禁用技能，供运行装配、use_skill 与快捷指令使用）。 */
    public SkillCatalog catalogFor(String workspace) {
        SkillCatalog raw = rawCatalogFor(workspace);
        SkillPreferencesStore.SkillPreferences prefs = preferences.load();
        if (prefs.disabledSkills().isEmpty()) {
            return raw;
        }
        return raw.filter(manifest -> isEnabled(manifest, prefs));
    }

    /** 用户级技能目录：配置项 > 环境变量 PILOT_SKILLS_DIR > &lt;dataDir&gt;/skills。 */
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

    public boolean isEnabled(String name) {
        return isEnabled(name, preferences.load());
    }

    public boolean isEnabled(SkillManifest manifest) {
        return manifest != null && isEnabled(manifest, preferences.load());
    }

    boolean isEnabled(SkillManifest manifest, SkillPreferencesStore.SkillPreferences prefs) {
        return manifest != null && isEnabled(manifest.name(), prefs);
    }

    /**
     * 判断技能是否常驻系统提示词目录：项目技能与自管用户技能默认常驻，
     * 外部用户兼容目录与内置技能默认按需发现，用户显式置顶后可常驻。
     */
    public boolean isEager(SkillManifest manifest) {
        return manifest != null && isEager(manifest, preferences.load());
    }

    /** 能用的技能不一定要提前放到提示里，还要看来源和用户的固定选择。 */
    boolean isEager(SkillManifest manifest, SkillPreferencesStore.SkillPreferences prefs) {
        if (!isEnabled(manifest, prefs)) {
            return false;
        }
        String key = manifest.name().toLowerCase(Locale.ROOT);
        // 兼容目录里可能有大量技能，只有用户主动固定的才提前列出。
        if (isUserCompatSkill(manifest)) {
            return prefs.pinnedBuiltins().contains(key);
        }
        if (manifest.source() != SkillSource.BUILTIN) {
            return true;
        }
        // 内置技能先看用户改没改过，没改过才用技能自带的默认值。
        if (prefs.pinnedBuiltins().contains(key)) {
            return true;
        }
        if (prefs.unpinnedBuiltins().contains(key)) {
            return false;
        }
        return manifest.defaultEager();
    }

    /** 同样标了用户来源的技能，可能是 Pilot 自己安装的，也可能来自其他工具的目录。 */
    boolean isUserCompatSkill(SkillManifest manifest) {
        if (manifest == null || manifest.source() != SkillSource.USER || manifest.directory() == null) {
            return false;
        }
        Path dir = manifest.directory().toAbsolutePath().normalize();
        Path pilotUserRoot = userRootOf().toAbsolutePath().normalize();
        // 先排除 Pilot 本身的目录，防止它和某个兼容目录重叠。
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

    /** 更新技能的启用/常驻偏好并落盘持久化。 */
    public SkillPreferencesStore.SkillPreferences skillState(String name, Boolean enabled, Boolean eager) {
        return preferences.update(name, enabled, eager);
    }

    /**
     * 安全卸载 project 或 user 来源技能目录并清理残留偏好；符号链接仅删除链接本身不穿透目标。
     */
    public boolean uninstall(String workspace, String name, String source) {
        String normalizedSource = source == null ? "" : source.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue("project".equals(normalizedSource) || "user".equals(normalizedSource),
            "仅允许卸载 project 或 user 来源的技能（内置技能不可卸载，可改为禁用）");
        String normalizedName = name == null ? "" : name.strip();
        Checks.isTrue(VALID_NAME.matcher(normalizedName).matches(), "非法的技能名：" + name);

        // 只从用户指定的来源卸载，用户级卸载不能去改其他工具的兼容目录。
        List<Path> roots = "project".equals(normalizedSource) ? projectRootsFor(workspace)
            : List.of(userRootOf().toAbsolutePath().normalize());
        for (Path root : roots) {
            Path normalizedRoot = root.toAbsolutePath().normalize();
            Path target = normalizedRoot.resolve(normalizedName).toAbsolutePath().normalize();
            // 只允许操作技能根目录的直接子目录，防止名字被当成多级路径。
            Checks.isTrue(target.startsWith(normalizedRoot) && normalizedRoot.equals(target.getParent()),
                "非法的技能目录路径：" + name);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (!Files.isSymbolicLink(target) && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            // 文件删成功后再清理这个名字的启用和固定偏好。
            deleteSkillTarget(target, normalizedName);
            preferences.remove(normalizedName);
            return true;
        }
        return false;
    }

    /** 技能目录是链接时只删链接本身，不碰它指向的原始文件。 */
    private static void deleteSkillTarget(Path target, String normalizedName) {
        try {
            if (Files.isSymbolicLink(target)) Files.delete(target);
            else FileTrees.delete(target);
        } catch (IOException e) {
            throw new UncheckedIOException("卸载技能失败：" + normalizedName, e);
        }
    }

    /** 渲染系统提示词目录段：仅常驻技能展开单行摘要，其余按需技能压缩为检索提示行。 */
    public String catalogText(SkillCatalog catalog) {
        SkillPreferencesStore.SkillPreferences prefs = preferences.load();
        List<String> lines = new ArrayList<>();
        int onDemandBuiltinCount = 0;
        int onDemandCompatCount = 0;

        for (SkillManifest manifest : catalog.list()) {
            if (!isEnabled(manifest, prefs)) {
                continue;
            }
            // 预加载的逐项给出名称和描述，其余只分来源统计数量。
            if (isEager(manifest, prefs)) {
                lines.add("- " + manifest.name() + "：" + compactDescription(manifest.description())
                    + (manifest.command() == null ? "" : "（快捷命令 " + manifest.command() + "）"));
            } else if (isUserCompatSkill(manifest)) {
                onDemandCompatCount++;
            } else {
                onDemandBuiltinCount++;
            }
        }
        // 按需技能没列出名字时，还得告诉模型可以怎么查。
        appendOnDemandSummary(lines, onDemandBuiltinCount, onDemandCompatCount);
        return String.join("\n", lines);
    }

    /** 渲染显式激活技能正文与附属资源清单；技能不存在时返回 null。 */
    public String activateText(SkillCatalog catalog, String name) {
        if (catalog == null) {
            return null;
        }
        Skill skill = catalog.find(name).orElse(null);
        if (skill == null) {
            return null;
        }
        // 把实际目录和说明放在一起，技能里写的相对路径才有参照。
        StringBuilder body = new StringBuilder();
        body.append("技能目录：").append(skill.manifest().directory()).append("\n\n").append(skill.body());
        // 附加资源先列清单，需要具体内容时再按文件取。
        String resources = formatResources(catalog, skill, name);
        if (!resources.isEmpty()) {
            body.append(resources);
        }
        return PROMPTS.render("skills/activate", Map.of("name", name, "body", body.toString().strip())).strip();
    }

    /** 同时查找 Pilot 和其他工具约定的项目技能目录，已有技能不必搬家。 */
    private List<Path> projectRootsFor(String workspace) {
        Path root = resolveWorkspace(workspace);
        return List.of(root.resolve(".pilot").resolve("skills"), root.resolve(".agent").resolve("skills"),
            root.resolve(".agents").resolve("skills"), root.resolve(".claude").resolve("skills"),
            root.resolve(".cursor").resolve("skills"));
    }

    private List<Path> userCompatRoots() {
        return List.of(userHome.resolve(".agents").resolve("skills"), userHome.resolve(".agent").resolve("skills"),
            userHome.resolve(".claude").resolve("skills"), userHome.resolve(".cursor").resolve("skills"));
    }

    private Path resolveWorkspace(String workspace) {
        String target = workspace == null || workspace.isBlank() ? agentProperties.workspace() : workspace;
        return Path.of(target).toAbsolutePath().normalize();
    }

    private static Path defaultUserHome() {
        String home = System.getProperty("user.home", ".");
        return Path.of(home == null || home.isBlank() ? "." : home).toAbsolutePath().normalize();
    }

    /** 同一目录只扫一次，保留最先找到它时的来源。 */
    private static void addRoot(List<SkillCatalog.Root> roots, Set<Path> seen, Path dir, SkillSource source) {
        if (dir == null) {
            return;
        }
        Path normalized = dir.toAbsolutePath().normalize();
        if (seen.add(normalized)) {
            roots.add(new SkillCatalog.Root(normalized, source));
        }
    }

    private static boolean isEnabled(String name, SkillPreferencesStore.SkillPreferences prefs) {
        if (name == null || name.isBlank()) {
            return false;
        }
        return !prefs.disabledSkills().contains(name.strip().toLowerCase(Locale.ROOT));
    }

    /** 根据还有哪些技能没列出来，提示是查内置库还是本机的兼容目录。 */
    private static void appendOnDemandSummary(List<String> lines, int onDemandBuiltinCount, int onDemandCompatCount) {
        if (onDemandBuiltinCount > 0 && onDemandCompatCount == 0) {
            lines.add("- （内置技能库另有 " + onDemandBuiltinCount
                + " 个按需技能未预加载；遇专项工程任务时可用 use_skill(query=\"关键词\") 检索或 use_skill(query=\"*\") 浏览，用户也可直接用 /快捷命令 触发）");
        } else if (onDemandBuiltinCount > 0) {
            lines.add("- （内置技能库另有 " + onDemandBuiltinCount + " 个按需技能、本机兼容目录另有 " + onDemandCompatCount
                + " 个扩展技能未预加载；仅在明确需要时用 use_skill(query=\"关键词\") 按需检索）");
        } else if (onDemandCompatCount > 0) {
            lines.add("- （本机兼容目录另有 " + onDemandCompatCount + " 个按需技能未预加载；仅在用户明确需要时用 use_skill(query=\"关键词\") 按需检索）");
        }
    }

    /** 目录页每个技能只占一行，长说明留到打开技能时再读。 */
    private static String compactDescription(String description) {
        if (description == null || description.isBlank()) {
            return "";
        }
        String singleLine = WHITESPACE.matcher(description.replace('\r', ' ').replace('\n', ' ')).replaceAll(" ").strip();
        return singleLine.length() <= MAX_CATALOG_DESC_CHARS ? singleLine
            : singleLine.substring(0, MAX_CATALOG_DESC_CHARS) + "…";
    }

    /** 只列出可以使用的资源，一个都没有就连标题一起省掉。 */
    private static String formatResources(SkillCatalog catalog, Skill skill, String name) {
        List<String> files = skill.files();
        if (files.isEmpty()) {
            return "";
        }
        StringBuilder section =
            new StringBuilder("\n\n本技能附属资源（可用 use_skill(name=\"").append(name).append("\", file=\"...\") 按需读取）：\n");
        int included = 0;
        for (String file : files) {
            if (appendResourceLine(section, catalog, skill, file)) included++;
        }
        return included == 0 ? "" : section.toString();
    }

    /** 外部技能的脚本单独检查，其他资源也要确认可以安全读取。 */
    private static boolean appendResourceLine(StringBuilder section, SkillCatalog catalog, Skill skill, String file) {
        if (file.startsWith("scripts/") && skill.manifest().source() != SkillSource.BUILTIN) {
            return appendScriptResource(section, catalog, skill, file);
        }
        if (!catalog.isSafeFileEntry(skill, file)) return false;
        section.append("- ").append(file).append('\n');
        return true;
    }

    private static boolean appendScriptResource(StringBuilder section, SkillCatalog catalog, Skill skill, String file) {
        Path resolved = safeResolveScriptPath(catalog, skill, file);
        if (resolved == null) return false;
        section.append("- ").append(file).append("（脚本路径：").append(resolved).append("）\n");
        return true;
    }

    private static Path safeResolveScriptPath(SkillCatalog catalog, Skill skill, String file) {
        try {
            return catalog.resolveScriptPath(skill, file);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
