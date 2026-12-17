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

/** 按调用方指定的优先级查找程序。调用方负责判断候选文件是否可用。 */
public final class ExecutablePath {
    // SourceEnvironment 通过 JEP 458 无外部依赖直启时会编译本类，因此只使用 JDK 内置 System.Logger，不能引入 slf4j。
    private static final System.Logger LOG = System.getLogger(ExecutablePath.class.getName());
    private static final Pattern SEPARATOR = Pattern.compile(Pattern.quote(File.pathSeparator));

    private ExecutablePath() {
    }

    public static String key(Map<String, String> environment) {
        return environment.keySet().stream().filter(name -> name.equalsIgnoreCase("PATH")).findFirst().orElse("PATH");
    }

    public static String inherited(Map<String, String> environment) {
        return environment.getOrDefault(key(environment), "");
    }

    public static Stream<Path> directories(String pathList) {
        return directories(pathList, UnaryOperator.identity());
    }

    public static Stream<Path> directories(String pathList, UnaryOperator<String> normalizeEntry) {
        if (pathList == null || pathList.isBlank()) {
            return Stream.empty();
        }
        return SEPARATOR.splitAsStream(pathList).map(String::trim).map(ExecutablePath::stripQuotes).map(normalizeEntry)
            .filter(entry -> !entry.isBlank()).flatMap(entry -> {
                try {
                    return Stream.of(Path.of(entry));
                } catch (InvalidPathException e) {
                    LOG.log(System.Logger.Level.DEBUG, () -> "忽略非法 PATH 条目 (" + entry + "): " + e.getMessage());
                    return Stream.empty();
                }
            });
    }

    public static Stream<Path> candidates(Stream<Path> directories, String... names) {
        List<String> orderedNames = Arrays.asList(names);
        return directories.flatMap(directory -> orderedNames.stream().map(directory::resolve));
    }

    public static Stream<Path> executableCandidates(Stream<Path> directories, String command, boolean windows) {
        String lower = command.toLowerCase(Locale.ROOT);
        List<String> names = windows && !lower.endsWith(".exe") && !lower.endsWith(".cmd") && !lower.endsWith(".bat")
            ? List.of(command + ".exe", command + ".cmd", command + ".bat") : List.of(command);
        return candidates(directories, names.toArray(String[]::new));
    }

    /**
     * 为桌面端或最小化 LaunchServices 启动环境补齐常见开发工具目录（仅追加真实存在的目录，不覆盖用户原有 PATH 顺序）。
     */
    public static String augmentDeveloperPath(String existingPath, String homeDir, boolean windows) {
        String sep = windows ? ";" : ":";
        List<String> entries = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (existingPath != null && !existingPath.isBlank()) {
            for (String raw : existingPath.split(Pattern.quote(sep))) {
                String trimmed = raw.trim();
                if (!trimmed.isEmpty() && seen.add(normalizeKey(stripQuotes(trimmed), windows))) {
                    entries.add(trimmed);
                }
            }
        }
        for (Path dir : developerToolDirectories(homeDir, windows)) {
            if (Files.isDirectory(dir)) {
                String text = dir.toString();
                if (seen.add(normalizeKey(text, windows))) {
                    entries.add(text);
                }
            }
        }
        return String.join(sep, entries);
    }

    static List<Path> developerToolDirectories(String homeDir, boolean windows) {
        List<Path> dirs = new ArrayList<>();
        if (!windows) {
            dirs.add(Path.of("/opt/homebrew/bin"));
            dirs.add(Path.of("/opt/homebrew/sbin"));
            dirs.add(Path.of("/usr/local/bin"));
        }
        Path home = parseHomeDir(homeDir);
        if (home == null) {
            return List.copyOf(dirs);
        }
        if (windows) {
            dirs.add(home.resolve(".volta").resolve("bin"));
            dirs.add(home.resolve(".cargo").resolve("bin"));
            dirs.add(home.resolve("go").resolve("bin"));
            dirs.add(home.resolve(".bun").resolve("bin"));
            dirs.add(home.resolve(".deno").resolve("bin"));
            dirs.add(home.resolve("scoop").resolve("shims"));
            return List.copyOf(dirs);
        }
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

    static Path resolveActiveNvmNodeBin(Path nvmDir) {
        Path versionsDir = nvmDir.resolve("versions").resolve("node");
        if (!Files.isDirectory(versionsDir)) {
            return null;
        }
        String defaultAlias = readAlias(nvmDir.resolve("alias").resolve("default"));
        List<Path> versionDirs = listNodeVersionDirs(versionsDir);
        if (versionDirs.isEmpty()) {
            return null;
        }
        if (!defaultAlias.isBlank()) {
            String normalized = defaultAlias.startsWith("v") ? defaultAlias : "v" + defaultAlias;
            for (Path candidate : versionDirs) {
                String name = candidate.getFileName().toString();
                if (name.equals(defaultAlias) || name.equals(normalized) || name.startsWith(normalized + ".")) {
                    Path bin = candidate.resolve("bin");
                    if (Files.isDirectory(bin)) {
                        return bin;
                    }
                }
            }
        }
        for (Path candidate : versionDirs) {
            Path bin = candidate.resolve("bin");
            if (Files.isDirectory(bin)) {
                return bin;
            }
        }
        return null;
    }

    private static List<Path> listNodeVersionDirs(Path versionsDir) {
        List<Path> dirs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(versionsDir)) {
            stream.filter(Files::isDirectory).forEach(dirs::add);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, () -> "扫描 nvm Node 版本目录失败 (" + versionsDir + "): " + e.getMessage());
            return List.of();
        }
        dirs.sort(Comparator.comparing((Path p) -> parseSemverKey(p.getFileName().toString())).reversed());
        return dirs;
    }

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
            LOG.log(System.Logger.Level.DEBUG, () -> "读取 nvm 默认别名失败 (" + aliasFile + "): " + e.getMessage());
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
            LOG.log(System.Logger.Level.DEBUG, () -> "忽略非法用户主目录路径 (" + homeDir + "): " + e.getMessage());
            return null;
        }
    }

    private static String normalizeKey(String entry, boolean windows) {
        return windows ? entry.toLowerCase(Locale.ROOT) : entry;
    }

    private static String stripQuotes(String entry) {
        return entry.length() >= 2 && entry.startsWith("\"") && entry.endsWith("\"")
            ? entry.substring(1, entry.length() - 1) : entry;
    }
}
