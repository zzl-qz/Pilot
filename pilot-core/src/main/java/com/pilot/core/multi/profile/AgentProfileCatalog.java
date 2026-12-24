package com.pilot.core.multi.profile;

import com.pilot.kit.util.Checks;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 自定义子代理目录扫描器：按 <dir>/<name>.md 平铺文件加载，两级目录项目级遮蔽用户级
 * <p>
 * 单个坏文件不会拖垮整个目录，解析失败的条目记入 invalid 列表供调用方明确提示，避免静默忽略。
 */
public class AgentProfileCatalog {

    public static final Pattern VALID_NAME = Pattern.compile("^[a-z][a-z0-9-]{0,63}$");
    public static final int MAX_PROMPT_LINES = 300; // 角色提示词行数上限
    public static final AgentProfileCatalog EMPTY = new AgentProfileCatalog(Map.of(), List.of());

    private static final int MAX_PROFILES = 32;
    private static final long MAX_FILE_BYTES = 192L * 1024;
    private static final String BUILTIN_INDEX = "agents/index.txt";
    private static final String BUILTIN_PREFIX = "agents/";

    /**
     * 无效条目：代理名、文件路径与失败原因，随调用方提示给用户或模型
     */
    public record AgentProblem(String name, String file, String reason) {
    }

    private final Map<String, AgentProfile> profiles; // 按名排序的有效代理映射
    private final List<AgentProblem> invalid; // 扫描或校验失败的无效条目

    private AgentProfileCatalog(Map<String, AgentProfile> profiles, List<AgentProblem> invalid) {
        this.profiles = profiles;
        this.invalid = invalid;
    }

    /**
     * 扫描外部代理目录（不含随包内置角色）；roots 按优先级降序传入，不存在的目录跳过
     */
    public static AgentProfileCatalog scan(List<Path> roots) {
        return scan(roots, false);
    }

    /**
     * 扫描代理目录并追加随包内置角色（优先级：项目级 > 用户级 > 内置级）
     */
    public static AgentProfileCatalog scanWithBuiltins(List<Path> roots) {
        return scan(roots, true);
    }

    /**
     * 读取随包内置角色的原始 Markdown 定义；不存在或名称不合法时返回空串
     */
    public static String readBuiltinContent(String name) {
        if (name == null || !VALID_NAME.matcher(name).matches()) {
            return "";
        }
        String content = readResource(AgentProfileCatalog.class.getClassLoader(), BUILTIN_PREFIX + name + ".md");
        return content == null ? "" : content;
    }

    /**
     * 解析并校验单个代理定义（名称、frontmatter、正文非空与行数上限），作为扫描与写接口的单一事实来源
     */
    public static AgentProfile parseProfile(String name, String text) {
        Checks.isTrue(name != null && VALID_NAME.matcher(name).matches(),
                "文件名必须匹配 ^[a-z][a-z0-9-]{0,63}$");
        AgentFrontmatter.Parsed parsed = AgentFrontmatter.parse(text);
        Checks.isTrue(parsed.getName() == null || parsed.getName().equals(name),
                "name 声明（" + parsed.getName() + "）与文件名不一致；文件名是真源名");
        Checks.isTrue(!parsed.getBody().isEmpty(), "正文为空：代理定义只有 frontmatter，没有角色提示词");
        Checks.isTrue(parsed.getBody().lines().count() <= MAX_PROMPT_LINES,
                "角色提示词超过 " + MAX_PROMPT_LINES + " 行上限");
        return new AgentProfile(name, parsed.getDescription(), parsed.getTools(), parsed.getFiles(),
                parsed.getDenyFiles(), parsed.getCommands(), parsed.getDenyCommands(), parsed.isWritable(),
                parsed.getBody(), parsed.getModel(), parsed.getIsolation(), parsed.getMaxSteps());
    }

    /**
     * 按名查找代理定义，不存在返回空
     */
    public Optional<AgentProfile> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(profiles.get(name.strip()));
    }

    public Map<String, AgentProfile> profiles() {
        return profiles;
    }

    public List<AgentProblem> invalid() {
        return invalid;
    }

    /**
     * 拼接可供工具描述展示的可用角色名单
     */
    public String nameListText() {
        if (profiles.isEmpty()) {
            return "";
        }
        return String.join("、", profiles.keySet());
    }

    private static AgentProfileCatalog scan(List<Path> roots, boolean includeBuiltins) {
        Map<String, AgentProfile> byName = new LinkedHashMap<>();
        List<AgentProblem> problems = new ArrayList<>();

        // 1. 按优先级顺序扫描外部目录中的平铺 .md 文件
        for (Path root : roots == null ? List.<Path>of() : roots) {
            scanRoot(root, byName, problems);
        }

        // 2. 按需追加随包内置角色（不覆盖外部同名角色）
        if (includeBuiltins) {
            loadBuiltins(byName, problems);
        }
        return new AgentProfileCatalog(ordered(byName), List.copyOf(problems));
    }

    // 扫描单个外部目录直属的 .md 普通文件（跳过符号链接防目录逃逸），按文件名排序后逐个加载
    private static void scanRoot(Path root, Map<String, AgentProfile> byName, List<AgentProblem> problems) {
        if (root == null || !Files.isDirectory(root)) return;

        // 先按文件名排序再加载，保证数量达到 32 上限时淘汰顺序在各平台保持一致
        List<Path> files;
        try (Stream<Path> entries = Files.list(root)) {
            files = entries.filter(Files::isRegularFile)
                    .filter(path -> !Files.isSymbolicLink(path))
                    .filter(path -> path.getFileName().toString().endsWith(".md"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            problems.add(new AgentProblem("（目录）", root.toString(),
                    "扫描失败：" + e.getClass().getSimpleName()));
            return;
        }
        for (Path file : files) {
            load(file, byName, problems);
        }
    }

    /**
     * 按名排序固化顺序，避免 Map.copyOf 在重启间打乱工具描述而破坏提示词缓存
     */
    private static Map<String, AgentProfile> ordered(Map<String, AgentProfile> byName) {
        Map<String, AgentProfile> sorted = new LinkedHashMap<>();
        byName.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
        return Collections.unmodifiableMap(sorted);
    }

    // 从 classpath 的 agents/index.txt 清单加载内置角色，同名角色已被项目/用户级定义时直接让位
    private static void loadBuiltins(Map<String, AgentProfile> byName, List<AgentProblem> problems) {
        ClassLoader loader = AgentProfileCatalog.class.getClassLoader();
        String indexText = readResource(loader, BUILTIN_INDEX);
        if (indexText == null || indexText.isBlank()) {
            return;
        }

        // 逐行读取内置角色名（忽略空行和 # 注释），检查容量后解析落表
        for (String line : indexText.lines().toList()) {
            String name = line.strip();
            if (name.isEmpty() || name.startsWith("#") || byName.containsKey(name)) {
                continue;
            }
            String source = "builtin/" + name + ".md";
            if (!hasCapacity(name, source, byName, problems)) {
                continue;
            }
            String content = readResource(loader, BUILTIN_PREFIX + name + ".md");
            if (content == null) {
                continue;
            }
            parseAndStore(name, source, content, byName, problems);
        }
    }

    // 读取 classpath 下的 UTF-8 文本资源，不存在或读失败返回 null
    private static String readResource(ClassLoader loader, String path) {
        try (InputStream stream = loader.getResourceAsStream(path)) {
            return stream == null ? null : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    // 读取单个外部代理 .md 文件：卡住命名规范和 192KB 体积上限后交给统一解析器
    private static void load(Path file, Map<String, AgentProfile> byName, List<AgentProblem> problems) {
        String fileName = file.getFileName().toString();
        String name = fileName.substring(0, fileName.length() - ".md".length());

        // 同名代理已被更高优先级来源加载时静默遮蔽
        if (byName.containsKey(name) || !hasCapacity(name, file.toString(), byName, problems)) {
            return;
        }
        if (!VALID_NAME.matcher(name).matches()) {
            problems.add(new AgentProblem(name, file.toString(), "文件名必须匹配 ^[a-z][a-z0-9-]{0,63}$"));
            return;
        }
        String text;
        try {
            if (Files.size(file) > MAX_FILE_BYTES) {
                problems.add(new AgentProblem(name, file.toString(), "代理定义文件超过读取上限 192KB"));
                return;
            }
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            problems.add(new AgentProblem(name, file.toString(), "读取失败：" + e.getClass().getSimpleName()));
            return;
        }
        parseAndStore(name, file.toString(), text, byName, problems);
    }

    // 检查有效代理数是否达到 32 个上限，超限时记入 invalid 问题列表明确告知用户
    private static boolean hasCapacity(String name, String source, Map<String, AgentProfile> byName,
                                       List<AgentProblem> problems) {
        if (byName.size() >= MAX_PROFILES) {
            problems.add(new AgentProblem(name, source, "有效代理数已达上限 " + MAX_PROFILES + "，本代理被跳过"));
            return false;
        }
        return true;
    }

    // 解析单个代理定义并写入目录表，校验失败仅记入 problems 不中断其余文件扫描
    private static void parseAndStore(String name, String source, String text, Map<String, AgentProfile> byName,
                                      List<AgentProblem> problems) {
        try {
            byName.put(name, parseProfile(name, text));
        } catch (IllegalArgumentException e) {
            problems.add(new AgentProblem(name, source, e.getMessage()));
        }
    }
}
