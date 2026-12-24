package com.pilot.core.skill;

import com.pilot.core.contract.Contracts;
import com.pilot.kit.util.Checks;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 技能目录：按优先级降序扫描多级来源目录并解析 SKILL.md（项目级 > 用户级 > 内置）
 * <p>
 * 每次调用重新扫描不缓存以支持热更新；无效技能 fail-closed（不进目录、不可激活）并 fail-visible
 * （记入 invalid 列表），单个坏技能不影响其余技能与会话。
 */
public class SkillCatalog {

    public static final int MAX_SKILLS = 48; // 目录段上下文上限保护，超出后其余技能跳过并亮牌
    public static final int MAX_BODY_LINES = 2000; // SKILL.md 正文最大行数
    public static final long MAX_BODY_BYTES = 128L * 1024; // SKILL.md 正文最大字节数
    public static final int MAX_FILES = 200; // 技能附属文件清单最大条数
    public static final int MAX_FILE_LINES = 2000; // 单附属文件最大读取行数
    public static final SkillCatalog EMPTY = new SkillCatalog(Map.of(), List.of()); // 空目录单例

    private static final Pattern VALID_NAME = Pattern.compile("^[a-z][a-z0-9_-]{0,63}$"); // 合法技能目录名规则

    /**
     * 单个扫描来源（目录 + 层级）；roots 按优先级降序传入（项目级在前）
     */
    public record Root(Path directory, SkillSource source) {
        /**
         * 构造时把目录转成规范绝对路径，避免后面比对和日志展示路径不统一
         */
        public Root {
            directory = Checks.isNotNull(directory, "directory 不能为空").toAbsolutePath().normalize();
        }
    }

    private final Map<String, Skill> skills; // 按名排序的有效技能表
    private final List<SkillProblem> invalid; // 校验或扫描失败的无效技能清单

    /**
     * 内部构造：由扫描流程汇总好有效技能表和失败清单后一次性冻结
     */
    private SkillCatalog(Map<String, Skill> skills, List<SkillProblem> invalid) {
        this.skills = skills;
        this.invalid = invalid;
    }

    /**
     * 扫描外部技能目录（不含内置技能）；不存在的目录静默跳过
     */
    public static SkillCatalog scan(List<Root> roots) {
        return scan(roots, MAX_SKILLS, false);
    }

    /**
     * 扫描技能目录，并可选附带 classpath 内置开箱技能（优先级：项目级 > 用户级 > 内置）
     */
    public static SkillCatalog scan(List<Root> roots, boolean includeBuiltins) {
        return scan(roots, MAX_SKILLS, includeBuiltins);
    }

    /**
     * 扫描安装候选目录（不受模型常驻目录的 MAX_SKILLS 数量上限影响）
     */
    public static SkillCatalog installationCandidates(Path root) {
        return scan(List.of(new Root(root, SkillSource.PROJECT)), Integer.MAX_VALUE, false);
    }

    /**
     * 读取单技能仓库的声明名称；未声明或读取失败时回退为目录名
     */
    public static String installationName(Path directory) {
        try {
            Path file = directory.resolve("SKILL.md");
            Checks.isTrue(Files.size(file) <= MAX_BODY_BYTES + 64 * 1024, "SKILL.md 过大");
            String declared = SkillFrontmatter.parse(Files.readString(file, StandardCharsets.UTF_8)).getName();
            return declared == null ? directory.getFileName().toString() : declared;
        } catch (IOException | IllegalArgumentException failure) {
            return directory.getFileName().toString();
        }
    }

    /**
     * 按名查找技能（含延迟加载的正文与文件清单）
     */
    public Optional<Skill> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(skills.get(name.strip()));
    }

    /**
     * 返回按名排序的有效技能元数据清单
     */
    public List<SkillManifest> list() {
        return skills.values().stream()
                .map(Skill::manifest)
                .sorted(Comparator.comparing(SkillManifest::name))
                .toList();
    }

    /**
     * 返回校验失败的技能问题清单，供 API 展示与日志输出
     */
    public List<SkillProblem> invalid() {
        return invalid;
    }

    /**
     * 按清单条件过滤可用技能，保留既有排序与 invalid 列表
     */
    public SkillCatalog filter(Predicate<SkillManifest> predicate) {
        Checks.isNotNull(predicate, "predicate 不能为空");
        Map<String, Skill> kept = new LinkedHashMap<>();
        for (Map.Entry<String, Skill> entry : skills.entrySet()) {
            if (predicate.test(entry.getValue().manifest())) {
                kept.put(entry.getKey(), entry.getValue());
            }
        }
        return new SkillCatalog(kept, invalid);
    }

    /**
     * 读取技能目录内的文本文件（渐进披露第三层）
     */
    public String readFile(Skill skill, String file) {
        return SkillResources.readFile(skill, file);
    }

    /**
     * 安全解析技能目录下 scripts/ 脚本的真实绝对路径
     */
    public Path resolveScriptPath(Skill skill, String scriptFile) {
        return SkillResources.resolveScriptPath(skill, scriptFile);
    }

    /**
     * 校验技能附属资源清单中的路径不会越出技能目录（含符号链接检查）
     */
    public boolean isSafeFileEntry(Skill skill, String file) {
        return SkillResources.isSafeFileEntry(skill, file);
    }

    /**
     * 核心扫描入口：按来源优先级逐个目录装载技能，最后按需补齐内置技能并按名排序
     */
    private static SkillCatalog scan(List<Root> roots, int maxSkills, boolean includeBuiltins) {
        Map<String, Skill> byName = new LinkedHashMap<>();
        List<SkillProblem> problems = new ArrayList<>();
        Set<String> commands = new LinkedHashSet<>();

        // 1. 按来源优先级扫描外部目录
        for (Root root : roots) {
            if (root == null || !Files.isDirectory(root.directory())) {
                continue;
            }
            List<Path> dirs;
            try (Stream<Path> entries = Files.list(root.directory())) {
                // 允许符号链接技能目录（如 npx skills add），单文件读取仍按 realpath 严格限域
                dirs = entries.filter(Files::isDirectory)
                        .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                        .toList();
            } catch (IOException e) {
                problems.add(new SkillProblem("（目录）", root.directory().toString(),
                        "扫描失败：" + e.getClass().getSimpleName()));
                continue;
            }
            for (Path dir : dirs) {
                load(dir, root.source(), byName, commands, problems, maxSkills);
            }
        }

        // 2. 内置技能使用独立配额，避免外部技能填满 MAX_SKILLS 时挤掉开箱内置技能
        if (includeBuiltins) {
            loadBuiltins(byName, commands);
        }
        return new SkillCatalog(ordered(byName), List.copyOf(problems));
    }

    /**
     * 从 classpath skills/index.txt 加载内置技能包；外部同名技能静默覆盖，快捷命令冲突时内置技能让位
     */
    private static void loadBuiltins(Map<String, Skill> byName, Set<String> commands) {
        ClassLoader loader = SkillCatalog.class.getClassLoader();
        String indexText = SkillResources.readClasspathText(loader, "skills/index.txt");
        if (indexText == null || indexText.isBlank()) {
            return;
        }
        for (String rawLine : indexText.lines().toList()) {
            String slug = rawLine.strip();
            if (slug.isEmpty() || slug.startsWith("#") || !VALID_NAME.matcher(slug).matches()) {
                continue;
            }

            // 外部技能已经用过这个名字，就让它覆盖内置版本。
            if (byName.containsKey(slug)) {
                continue;
            }
            String content = SkillResources.readClasspathText(loader, "skills/" + slug + "/SKILL.md");
            if (content == null || content.isBlank()) {
                continue;
            }

            // 逐个解析，某一份 SKILL.md 写错了也不影响后面的技能。
            SkillFrontmatter.Parsed parsed;
            try {
                parsed = SkillFrontmatter.parse(content);
            } catch (IllegalArgumentException e) {
                continue;
            }
            if ((parsed.getName() != null && !parsed.getName().equals(slug)) || parsed.getBody().isEmpty()) {
                continue;
            }
            if (!Contracts.check(parsed.getRequires()).satisfied()) {
                continue;
            }
            String command = parsed.getCommand();
            if (command != null && !commands.add(command)) {
                // 只撞了快捷指令，技能本身还能按名字用。
                command = null;
            }
            Path virtualDir = Path.of("builtin", slug);
            SkillManifest manifest = new SkillManifest(slug, parsed.getDescription(), command,
                    parsed.getArgumentHint(), parsed.getAllowedTools(), parsed.getRequires(),
                    parsed.getRequiresOptional(), virtualDir, SkillSource.BUILTIN, parsed.isEager());
            String parsedBody = parsed.getBody();
            byName.put(slug, Skill.lazy(manifest, () -> parsedBody,
                    () -> SkillResources.listBuiltinFiles(loader, slug)));
        }
    }

    /**
     * 把技能表按名称字典序重排，保证每次生成的目录清单顺序稳定
     */
    private static Map<String, Skill> ordered(Map<String, Skill> byName) {
        Map<String, Skill> sorted = new LinkedHashMap<>();
        byName.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
        return sorted;
    }

    /**
     * 校验并加载单个技能目录：不合法的记入 problems 跳过，合法的包装成延迟加载 Skill
     */
    private static void load(Path dir, SkillSource source, Map<String, Skill> byName, Set<String> commands,
                             List<SkillProblem> problems, int maxSkills) {
        String dirName = dir.getFileName().toString();
        Path skillMd = dir.resolve("SKILL.md");
        if (!Files.isRegularFile(skillMd)) {
            return; // 不含 SKILL.md 的子目录非技能目录，静默跳过
        }
        if (byName.containsKey(dirName)) {
            return; // 已被更高优先级来源加载，遮蔽是设计行为
        }
        if (byName.size() >= maxSkills) {
            problems.add(new SkillProblem(dirName, dir.toString(),
                    "有效技能数已达上限 " + MAX_SKILLS + "，本技能被跳过"));
            return;
        }
        if (!VALID_NAME.matcher(dirName).matches()) {
            problems.add(new SkillProblem(dirName, dir.toString(), "目录名必须匹配 ^[a-z][a-z0-9_-]{0,63}$"));
            return;
        }

        // 1. 读取并解析 SKILL.md（限制文件体积，扫描阶段仅解析一次）
        String text;
        try {
            if (Files.size(skillMd) > MAX_BODY_BYTES + 64 * 1024) {
                problems.add(new SkillProblem(dirName, dir.toString(), "SKILL.md 文件超过读取上限 192KB"));
                return;
            }
            text = Files.readString(skillMd, StandardCharsets.UTF_8);
        } catch (IOException e) {
            problems.add(new SkillProblem(dirName, dir.toString(),
                    "读取 SKILL.md 失败：" + e.getClass().getSimpleName()));
            return;
        }

        SkillFrontmatter.Parsed parsed;
        try {
            parsed = SkillFrontmatter.parse(text);
        } catch (IllegalArgumentException e) {
            problems.add(new SkillProblem(dirName, dir.toString(), e.getMessage()));
            return;
        }

        // 2. 校验目录名一致性、正文上下限、快捷指令唯一性与必需契约
        if (parsed.getName() != null && !parsed.getName().equals(dirName)) {
            problems.add(new SkillProblem(dirName, dir.toString(),
                    "name 声明（" + parsed.getName() + "）与目录名不一致；目录名是真源名"));
            return;
        }
        if (parsed.getBody().isEmpty()) {
            problems.add(new SkillProblem(dirName, dir.toString(),
                    "正文为空：SKILL.md 只有 frontmatter，没有可执行的指引"));
            return;
        }
        if (parsed.getBody().lines().count() > MAX_BODY_LINES
                || parsed.getBody().getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES) {
            problems.add(new SkillProblem(dirName, dir.toString(),
                    "正文超过上限（" + MAX_BODY_LINES + " 行 / " + (MAX_BODY_BYTES / 1024) + "KB）"));
            return;
        }
        if (parsed.getCommand() != null && !commands.add(parsed.getCommand())) {
            problems.add(new SkillProblem(dirName, dir.toString(),
                    "快捷指令 " + parsed.getCommand() + " 与已有技能冲突，本技能不可用"));
            return;
        }
        Contracts.Check required = Contracts.check(parsed.getRequires());
        if (!required.satisfied()) {
            problems.add(new SkillProblem(dirName, dir.toString(), "缺少必需契约，未加载：" + required.describe()));
            return;
        }

        // 3. 复用已解析正文延迟暴露，不提前遍历 scripts/、references/ 子树
        SkillManifest manifest = new SkillManifest(dirName, parsed.getDescription(), parsed.getCommand(),
                parsed.getArgumentHint(), parsed.getAllowedTools(), parsed.getRequires(),
                parsed.getRequiresOptional(), dir, source, parsed.isEager());
        String parsedBody = parsed.getBody();
        byName.put(dirName, Skill.lazy(manifest, () -> parsedBody, () -> SkillResources.listFiles(dir)));
    }
}
