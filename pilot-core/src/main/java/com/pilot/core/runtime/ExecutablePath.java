package com.pilot.core.runtime;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 按调用方指定的优先级查找可执行程序（仅定位路径，不启动进程）
 * SourceEnvironment 通过 JEP 458 无外部依赖直启时会直接编译本类，因此须保持零外部依赖，仅使用 JDK 内置 API。
 */
public final class ExecutablePath {

    private static final System.Logger LOG = System.getLogger(ExecutablePath.class.getName()); // 零依赖直启约束，仅使用 JDK System.Logger
    private static final Pattern SEPARATOR = Pattern.compile(Pattern.quote(File.pathSeparator)); // 平台 PATH 分隔符正则

    private ExecutablePath() {
    }

    /**
     * 在环境变量映射中定位 PATH 键的实际大小写拼写（兼容 Windows 的 Path）
     */
    public static String key(Map<String, String> environment) {
        return environment.keySet().stream().filter(name -> name.equalsIgnoreCase("PATH")).findFirst().orElse("PATH");
    }

    /**
     * 读取环境变量中继承的 PATH 值，缺失时返回空串
     */
    public static String inherited(Map<String, String> environment) {
        return environment.getOrDefault(key(environment), "");
    }

    /**
     * 按当前平台分隔符切分 PATH 字符串，忽略空白与非法路径条目
     */
    public static Stream<Path> directories(String pathList) {
        return directories(pathList, UnaryOperator.identity());
    }

    /**
     * 切分 PATH 字符串并在构造 Path 前对每个条目应用归一化函数
     */
    public static Stream<Path> directories(String pathList, UnaryOperator<String> normalizeEntry) {
        if (pathList == null || pathList.isBlank()) {
            return Stream.empty();
        }

        // 剥掉 Windows PATH 里常见的双引号包裹，遇到含非法字符的脏条目跳过不拖垮整体查找
        return SEPARATOR.splitAsStream(pathList)
                .map(String::trim)
                .map(ExecutablePath::stripQuotes)
                .map(normalizeEntry)
                .filter(entry -> !entry.isBlank())
                .flatMap(entry -> {
                    try {
                        return Stream.of(Path.of(entry));
                    } catch (InvalidPathException e) {
                        LOG.log(System.Logger.Level.DEBUG,
                                () -> "忽略非法 PATH 条目 (" + entry + "): " + e.getMessage());
                        return Stream.empty();
                    }
                });
    }

    /**
     * 按目录顺序与候选文件名顺序展开全部可执行文件候选路径
     */
    public static Stream<Path> candidates(Stream<Path> directories, String... names) {
        List<String> orderedNames = Arrays.asList(names);
        return directories.flatMap(directory -> orderedNames.stream().map(directory::resolve));
    }

    /**
     * 根据目标平台规则补齐 Windows 可执行扩展名优先级（.exe -> .cmd -> .bat）并展开候选路径
     */
    public static Stream<Path> executableCandidates(Stream<Path> directories, String command, boolean windows) {
        String lower = command.toLowerCase(Locale.ROOT);
        List<String> names = windows && !lower.endsWith(".exe") && !lower.endsWith(".cmd") && !lower.endsWith(".bat")
                ? List.of(command + ".exe", command + ".cmd", command + ".bat")
                : List.of(command);
        return candidates(directories, names.toArray(String[]::new));
    }

    /**
     * 为桌面端或最小化 LaunchServices 启动环境补齐常见开发工具目录（仅追加真实存在的目录，不覆盖用户原有 PATH 顺序）
     */
    public static String augmentDeveloperPath(String existingPath, String homeDir, boolean windows) {
        String sep = windows ? ";" : ":";
        List<String> entries = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        // 先保留原有 PATH 条目顺序并按平台规则去重
        appendExistingPathEntries(existingPath, sep, windows, seen, entries);

        // 仅追加磁盘上真实存在的常见开发工具目录
        for (Path dir : developerToolDirectories(homeDir, windows)) {
            if (!Files.isDirectory(dir)) continue;
            String text = dir.toString();
            if (!seen.add(normalizeKey(text, windows))) continue;
            entries.add(text);
        }
        return String.join(sep, entries);
    }

    // 保留原有 PATH 顺序并按平台大小写规则去重，确保用户显式配置的工具优先级不被打乱
    private static void appendExistingPathEntries(
            String existingPath, String sep, boolean windows, Set<String> seen, List<String> entries) {
        if (existingPath == null || existingPath.isBlank()) return;
        for (String raw : existingPath.split(Pattern.quote(sep))) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || !seen.add(normalizeKey(stripQuotes(trimmed), windows))) continue;
            entries.add(trimmed);
        }
    }

    // 枚举当前平台常见的开发工具安装目录（Homebrew、nvm/fnm/volta、Cargo、Go、Pyenv、Scoop 等）
    static List<Path> developerToolDirectories(String homeDir, boolean windows) {
        List<Path> dirs = new ArrayList<>();

        // 1. 类 Unix 系统先补 Homebrew 与 /usr/local/bin（macOS 图形化启动通常缺这几个目录）
        if (!windows) {
            dirs.add(Path.of("/opt/homebrew/bin"));
            dirs.add(Path.of("/opt/homebrew/sbin"));
            dirs.add(Path.of("/usr/local/bin"));
        }
        Path home = parseHomeDir(homeDir);
        if (home == null) {
            return List.copyOf(dirs);
        }

        // 2. Windows 补常见用户级工具目录
        if (windows) {
            dirs.add(home.resolve(".volta").resolve("bin"));
            dirs.add(home.resolve(".cargo").resolve("bin"));
            dirs.add(home.resolve("go").resolve("bin"));
            dirs.add(home.resolve(".bun").resolve("bin"));
            dirs.add(home.resolve(".deno").resolve("bin"));
            dirs.add(home.resolve("scoop").resolve("shims"));
            return List.copyOf(dirs);
        }

        // 3. macOS / Linux 补多语言版本管理器目录（含解析 nvm 当前激活的 Node 版本）
        dirs.add(home.resolve(".volta").resolve("bin"));
        dirs.add(home.resolve(".fnm").resolve("current").resolve("bin"));
        Path nvmBin = resolveActiveNvmNodeBin(home.resolve(".nvm"));
        if (nvmBin != null) {
            dirs.add(nvmBin);
        }
        dirs.add(home.resolve(".bun").resolve("bin"));
        dirs.add(home.resolve(".deno").resolve("bin"));
        dirs.add(home.resolve(".pyenv").resolve("shims"));
        dirs.add(home.resolve(".local").resolve("bin"));
        dirs.add(home.resolve(".cargo").resolve("bin"));
        dirs.add(home.resolve("go").resolve("bin"));
        return List.copyOf(dirs);
    }

    // 解析 ~/.nvm 下当前生效的 Node bin 目录：优先匹配 alias/default，找不到就取最高语义版本
    static Path resolveActiveNvmNodeBin(Path nvmDir) {
        Path versionsDir = nvmDir.resolve("versions").resolve("node");
        if (!Files.isDirectory(versionsDir)) return null;
        String defaultAlias = readAlias(nvmDir.resolve("alias").resolve("default"));
        List<Path> versionDirs = listNodeVersionDirs(versionsDir);
        if (versionDirs.isEmpty()) return null;
        Path matched = findMatchingNvmBin(versionDirs, defaultAlias);
        if (matched != null) return matched;
        for (Path candidate : versionDirs) {
            Path bin = candidate.resolve("bin");
            if (Files.isDirectory(bin)) return bin;
        }
        return null;
    }

    // 按 nvm default 别名（如 22 或 v22.11.0）从已排序的版本列表里找首个匹配前缀的 bin 目录
    private static Path findMatchingNvmBin(List<Path> versionDirs, String defaultAlias) {
        if (defaultAlias.isBlank()) return null;
        String normalized = defaultAlias.startsWith("v") ? defaultAlias : "v" + defaultAlias;
        for (Path candidate : versionDirs) {
            String name = candidate.getFileName().toString();
            if (!name.equals(defaultAlias) && !name.equals(normalized) && !name.startsWith(normalized + ".")) continue;
            Path bin = candidate.resolve("bin");
            if (Files.isDirectory(bin)) return bin;
        }
        return null;
    }

    // 列出 nvm 已安装的全部 Node 版本目录并按语义版本号降序排列
    private static List<Path> listNodeVersionDirs(Path versionsDir) {
        List<Path> dirs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(versionsDir)) {
            stream.filter(Files::isDirectory).forEach(dirs::add);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    () -> "扫描 nvm Node 版本目录失败 (" + versionsDir + "): " + e.getMessage());
            return List.of();
        }
        dirs.sort(Comparator.comparing((Path p) -> parseSemverKey(p.getFileName().toString())).reversed());
        return dirs;
    }

    // 把 v22.11.0 转成 000022.000011.000000 定宽排序键，避免字典序把 v9 排在 v22 前面
    private static String parseSemverKey(String raw) {
        String clean = raw.startsWith("v") || raw.startsWith("V") ? raw.substring(1) : raw;
        String[] parts = clean.split("\\.");
        int major = parseSegment(parts, 0);
        int minor = parseSegment(parts, 1);
        int patch = parseSegment(parts, 2);
        return String.format(Locale.ROOT, "%06d.%06d.%06d.%s", major, minor, patch, raw);
    }

    private static int parseSegment(String[] parts, int idx) {
        if (idx >= parts.length) {
            return 0;
        }
        String digits = parts[idx].replaceAll("[^0-9].*$", "");
        if (digits.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String readAlias(Path aliasFile) {
        if (!Files.isRegularFile(aliasFile)) {
            return "";
        }
        try {
            return Files.readString(aliasFile, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    () -> "读取 nvm 默认别名失败 (" + aliasFile + "): " + e.getMessage());
            return "";
        }
    }

    private static Path parseHomeDir(String homeDir) {
        if (homeDir == null || homeDir.isBlank()) {
            return null;
        }
        try {
            return Path.of(homeDir.strip());
        } catch (InvalidPathException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    () -> "忽略非法用户主目录路径 (" + homeDir + "): " + e.getMessage());
            return null;
        }
    }

    private static String normalizeKey(String entry, boolean windows) {
        return windows ? entry.toLowerCase(Locale.ROOT) : entry;
    }

    private static String stripQuotes(String entry) {
        return entry.length() >= 2 && entry.startsWith("\"") && entry.endsWith("\"")
                ? entry.substring(1, entry.length() - 1)
                : entry;
    }
}
