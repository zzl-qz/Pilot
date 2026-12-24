package com.pilot.core.tool.file;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 轻量级分层 {@code .gitignore}/{@code .ignore} 规则匹配器（支持 Monorepo 子目录嵌套规则），
 * 供 {@link SearchToolFallbackEngine} 与 {@link GlobFilesTool} 复用
 */
@Slf4j
class SearchToolIgnoreRules {

    static final SearchToolIgnoreRules EMPTY = new SearchToolIgnoreRules(null);
    private static final long MAX_IGNORE_FILE_BYTES = 256L * 1024; // 单个忽略文件读取上限
    private static final List<String> IGNORE_FILE_NAMES = List.of(".gitignore", ".ignore");

    /**
     * 单条解析后的忽略规则
     */
    @Getter
    private static class Rule {

        private final boolean negated; // 是否为 ! 取反放行规则
        private final boolean dirOnly; // 是否仅匹配目录（以 / 结尾）
        private final boolean anchored; // 是否锚定相对路径（含 /）
        private final Pattern pattern; // 编译后的 glob 正则

        private Rule(boolean negated, boolean dirOnly, boolean anchored, Pattern pattern) {
            this.negated = negated;
            this.dirOnly = dirOnly;
            this.anchored = anchored;
            this.pattern = pattern;
        }

        private boolean matches(String relativePath, String basename, boolean directory) {
            if (dirOnly && !directory) {
                return false;
            }
            if (anchored) {
                return pattern.matcher(relativePath).matches();
            }
            return pattern.matcher(basename).matches() || pattern.matcher(relativePath).matches();
        }
    }

    private final Path root; // 工作区根目录（已归一化）
    private final Map<Path, List<Rule>> rulesByDir = new HashMap<>(); // 目录 -> 该目录忽略规则缓存
    private final Map<Path, Boolean> ignoredDirs = new HashMap<>(); // 目录 -> 忽略判定缓存

    private SearchToolIgnoreRules(Path root) {
        this.root = root;
    }

    static SearchToolIgnoreRules load(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return EMPTY;
        }
        return new SearchToolIgnoreRules(root.toAbsolutePath().normalize());
    }

    /** 判断指定文件或目录是否被从根到父目录的任意层级 .gitignore/.ignore 规则忽略。 */
    boolean isIgnored(Path candidate, boolean directory) {
        if (root == null || candidate == null) {
            return false;
        }
        Path normalized = candidate.toAbsolutePath().normalize();
        if (!normalized.startsWith(root) || normalized.equals(root)) {
            return false;
        }
        Boolean cached = directory ? ignoredDirs.get(normalized) : null;
        if (cached != null) return cached;

        // 逐级检查祖先目录，任一祖先被忽略则直接短路
        Path rel = root.relativize(normalized);
        List<Path> ancestors = new ArrayList<>(rel.getNameCount());
        Path current = root;
        ancestors.add(current);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            current = current.resolve(rel.getName(i));
            if (!isDirectoryIgnored(current, ancestors)) {
                ancestors.add(current);
                continue;
            }
            if (directory) ignoredDirs.put(normalized, true);
            return true;
        }

        boolean ignored = evaluateRules(ancestors, normalized, directory);
        if (directory) {
            ignoredDirs.put(normalized, ignored);
        }
        return ignored;
    }

    private List<Rule> rulesForDir(Path dir) {
        return rulesByDir.computeIfAbsent(dir, SearchToolIgnoreRules::loadDirectoryRules);
    }

    /** 懒加载单个目录下的 .gitignore 和 .ignore 文件（跳过符号链接与超大文件）。 */
    private static List<Rule> loadDirectoryRules(Path dir) {
        List<Rule> parsed = new ArrayList<>();
        for (String fileName : IGNORE_FILE_NAMES) {
            Path file = dir.resolve(fileName);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
            appendRulesFromFile(file, parsed);
        }
        return parsed.isEmpty() ? List.of() : List.copyOf(parsed);
    }

    private static void appendRulesFromFile(Path file, List<Rule> parsed) {
        try {
            if (Files.size(file) > MAX_IGNORE_FILE_BYTES) return;
            String text = EditableText.decode(Files.readAllBytes(file)).text();
            parseRulesInto(text, parsed);
        } catch (IOException e) {
            log.debug("跳过不可读的 ignore 文件 {}: {}", file, e.getMessage());
        }
    }

    private static void parseRulesInto(String text, List<Rule> parsed) {
        for (String rawLine : text.lines().toList()) {
            Rule rule = parseLine(rawLine);
            if (rule != null) parsed.add(rule);
        }
    }

    /** 解析单行 ignore 规则，拆出 ! 取反、末尾 / 仅目录、含 / 路径锚定标记并编译成正则。 */
    private static Rule parseLine(String rawLine) {
        if (rawLine == null) {
            return null;
        }
        String line = rawLine.strip();
        if (line.isEmpty() || line.startsWith("#")) {
            return null;
        }

        // 提取前导 !（取反放行）与末尾 /（只匹配目录）修饰符
        boolean negated = false;
        if (line.startsWith("!")) {
            negated = true;
            line = line.substring(1).strip();
        }
        if (line.isEmpty()) {
            return null;
        }
        boolean dirOnly = line.endsWith("/");
        if (dirOnly) {
            line = line.substring(0, line.length() - 1);
        }
        if (line.isEmpty()) {
            return null;
        }

        // 含斜杠的规则锚定到当前 ignore 文件所在目录的相对路径，编译失败则静默忽略该行
        boolean anchored = line.startsWith("/") || line.contains("/");
        if (line.startsWith("/")) {
            line = line.substring(1);
        }
        try {
            return new Rule(negated, dirOnly, anchored, SearchToolQuery.compileGlob(line));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private boolean isDirectoryIgnored(Path dir, List<Path> ancestors) {
        Boolean cached = ignoredDirs.get(dir);
        if (cached != null) {
            return cached;
        }
        boolean ignored = evaluateRules(ancestors, dir, true);
        ignoredDirs.put(dir, ignored);
        return ignored;
    }

    /** 依次叠加从工作区根目录到当前目录的规则，后者（含 ! 取反规则）覆盖前者结果。 */
    private boolean evaluateRules(List<Path> ancestors, Path target, boolean directory) {
        String basename = target.getFileName().toString();
        boolean ignored = false;
        for (Path dir : ancestors) {
            List<Rule> dirRules = rulesForDir(dir);
            if (dirRules.isEmpty()) continue;
            String relative = dir.relativize(target).toString().replace('\\', '/');
            ignored = applyDirectoryRules(dirRules, relative, basename, directory, ignored);
        }
        return ignored;
    }

    private static boolean applyDirectoryRules(List<Rule> dirRules, String relative, String basename,
                                               boolean directory, boolean ignored) {
        boolean current = ignored;
        for (Rule rule : dirRules) {
            if (rule.matches(relative, basename, directory)) current = !rule.isNegated();
        }
        return current;
    }
}
