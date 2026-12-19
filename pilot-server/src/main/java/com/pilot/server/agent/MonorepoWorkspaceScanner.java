package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Monorepo 与多语言子项目发现辅助：解析 {@code pnpm-workspace.yaml}、{@code package.json#workspaces}、
 * 浅层子项目目录以及关键验证 scripts，供 {@link RepositoryContext} 组装仓库摘要。
 */
@Slf4j
final class MonorepoWorkspaceScanner {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_PACKAGE_SCRIPTS = 10;
    private static final int MAX_CHILD_NODE_PROJECTS = 6;
    private static final int MAX_SUBPROJECT_SCRIPTS = 10;
    private static final int MAX_OTHER_SUBPROJECTS = 4;
    private static final int MAX_PACKAGE_JSON_BYTES = 64 * 1024;
    private static final int PRIORITY_TYPECHECK = 10;
    private static final int PRIORITY_TYPECHECK_VARIANT = 15;
    private static final int PRIORITY_LINT = 20;
    private static final int PRIORITY_LINT_VARIANT = 25;
    private static final int PRIORITY_TEST = 30;
    private static final int PRIORITY_BUILD = 40;
    private static final int PRIORITY_DOMAIN_CHECK = 50;
    private static final int PRIORITY_OTHER_KEY = 60;
    private static final Set<String> MONOREPO_CONTAINER_DIRS =
        Set.of("apps", "packages", "services", "libs", "modules", "workspaces", "frontend", "backend", "web", "server");
    private static final List<String> KEY_SCRIPT_PREFIXES = List.of("test", "lint", "tsc", "typecheck", "type-check",
        "vue-tsc", "eslint", "vitest", "jest", "biome", "check", "build", "verify");
    private static final Set<String> TYPECHECK_SCRIPTS =
        Set.of("tsc", "typecheck", "type-check", "check-types", "check:types", "vue-tsc");
    private static final List<String> TYPECHECK_PREFIXES =
        List.of("tsc", "typecheck", "type-check", "check-types", "vue-tsc");
    private static final Set<String> LINT_SCRIPTS = Set.of("lint", "biome:lint", "biome:check", "eslint");
    private static final List<String> LINT_PREFIXES = List.of("lint", "eslint");
    private static final Set<String> TEST_SCRIPTS = Set.of("test", "test:unit", "vitest", "jest");
    private static final Set<String> BUILD_SCRIPTS = Set.of("build");
    private static final Set<String> IGNORED_ENTRIES = Set.of(".git", ".pilot", ".idea", ".vscode", ".gradle", ".venv",
        "__pycache__", "node_modules", "target", "build", "dist", "out");

    private MonorepoWorkspaceScanner() {
    }

    /** 发现 monorepo（pnpm-workspace.yaml / package.json#workspaces）及浅层子目录中的 Node 子包。 */
    static List<Path> discoverNodeSubprojects(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Set<String> relPaths = new TreeSet<>();
        for (String pattern : readPnpmWorkspacePatterns(normalizedRoot)) {
            collectMatchingNodePackages(normalizedRoot, pattern, relPaths);
        }
        for (String pattern : readPackageJsonWorkspaces(normalizedRoot)) {
            collectMatchingNodePackages(normalizedRoot, pattern, relPaths);
        }
        scanBoundedNodeSubdirs(normalizedRoot, relPaths);
        return relPaths.stream().limit(MAX_CHILD_NODE_PROJECTS).map(normalizedRoot::resolve).toList();
    }

    static String formatChildNodeProjectsHint(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        List<Path> subprojects = discoverNodeSubprojects(normalizedRoot);
        if (subprojects.isEmpty()) {
            return "";
        }
        List<String> entries = new ArrayList<>(subprojects.size());
        for (Path sub : subprojects) {
            String rel = normalizedRoot.relativize(sub).toString().replace('\\', '/');
            List<String> scripts = extractKeyPackageScripts(sub.resolve("package.json"), MAX_SUBPROJECT_SCRIPTS);
            if (scripts.isEmpty()) {
                entries.add(rel);
            } else {
                String joined = scripts.stream().map(s -> "`" + s + "`").collect(Collectors.joining("、"));
                entries.add(rel + "（" + joined + "）");
            }
        }
        return "；Node 子项目：" + String.join("、", entries)
            + "（在子项目 workdir 运行脚本；`tsc` 勿传文件路径参数以免忽略 tsconfig.json，勿对未改文件跑 `--write` 格式化）";
    }

    static String formatOtherSubprojectsHint(Path root, boolean hasRootMaven, boolean hasRootGradle,
        boolean hasRootPython, boolean hasRootRust, boolean hasRootGo) {
        Map<String, String> found = new LinkedHashMap<>();
        try (Stream<Path> children = Files.list(root)) {
            for (Path child : children.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).sorted()
                .toList()) {
                if (found.size() >= MAX_OTHER_SUBPROJECTS) {
                    break;
                }
                String name = child.getFileName().toString();
                if (IGNORED_ENTRIES.contains(name) || name.startsWith(".")) {
                    continue;
                }
                if (!hasRootPython && (Files.isRegularFile(child.resolve("pyproject.toml"))
                    || Files.isRegularFile(child.resolve("requirements.txt")))) {
                    found.put(name, "Python");
                } else if (!hasRootRust && Files.isRegularFile(child.resolve(CargoProjectHint.MANIFEST))) {
                    found.put(name, "Rust");
                } else if (!hasRootGo && Files.isRegularFile(child.resolve("go.mod"))) {
                    found.put(name, "Go");
                } else if (!hasRootMaven && Files.isRegularFile(child.resolve("pom.xml"))) {
                    found.put(name, "Maven");
                } else if (!hasRootGradle && (Files.isRegularFile(child.resolve("build.gradle"))
                    || Files.isRegularFile(child.resolve("build.gradle.kts")))) {
                    found.put(name, "Gradle");
                }
            }
        } catch (IOException ignored) {
            return "";
        }
        if (found.isEmpty()) {
            return "";
        }
        String listed =
            found.entrySet().stream().map(e -> e.getKey() + "(" + e.getValue() + ")").collect(Collectors.joining("、"));
        return "；其他语言子项目：" + listed;
    }

    static List<String> extractKeyPackageScripts(Path packageJson) {
        return extractKeyPackageScripts(packageJson, MAX_PACKAGE_SCRIPTS);
    }

    static List<String> extractKeyPackageScripts(Path packageJson, int maxCount) {
        if (packageJson == null || !Files.isRegularFile(packageJson) || maxCount <= 0) {
            return List.of();
        }
        try {
            byte[] all = Files.readAllBytes(packageJson);
            String raw = new String(all, 0, Math.min(all.length, MAX_PACKAGE_JSON_BYTES), StandardCharsets.UTF_8);
            JsonNode scripts = JSON.readTree(raw).path("scripts");
            if (!scripts.isObject()) {
                return List.of();
            }
            List<String> matched = new ArrayList<>();
            for (String name : scripts.propertyNames()) {
                if (isKeyNodeScript(name)) {
                    matched.add(name);
                }
            }
            return matched.stream().sorted(Comparator.comparingInt(MonorepoWorkspaceScanner::scriptPriority))
                .limit(maxCount).toList();
        } catch (IOException | RuntimeException e) {
            log.debug("解析 package.json scripts 失败 ({}): {}", packageJson, e.getMessage());
            return List.of();
        }
    }

    private static List<String> readPnpmWorkspacePatterns(Path root) {
        Path yaml = root.resolve("pnpm-workspace.yaml");
        if (!Files.isRegularFile(yaml, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<String> patterns = new ArrayList<>();
        try {
            byte[] all = Files.readAllBytes(yaml);
            String text = new String(all, 0, Math.min(all.length, MAX_PACKAGE_JSON_BYTES), StandardCharsets.UTF_8);
            boolean inPackages = false;
            for (String rawLine : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
                String stripped = rawLine.strip();
                if (stripped.isEmpty() || stripped.startsWith("#")) {
                    continue;
                }
                int indent = leadingSpaces(rawLine);
                if (indent == 0) {
                    inPackages = stripped.equals("packages:") || stripped.startsWith("packages:");
                    continue;
                }
                if (!inPackages || !stripped.startsWith("-")) {
                    continue;
                }
                String item = stripYamlValue(stripped.substring(1));
                if (!item.isEmpty() && !item.startsWith("!")) {
                    patterns.add(item);
                }
            }
        } catch (IOException ignored) {
            return List.of();
        }
        return patterns;
    }

    private static List<String> readPackageJsonWorkspaces(Path root) {
        Path manifest = root.resolve("package.json");
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try {
            byte[] all = Files.readAllBytes(manifest);
            String raw = new String(all, 0, Math.min(all.length, MAX_PACKAGE_JSON_BYTES), StandardCharsets.UTF_8);
            JsonNode workspaces = JSON.readTree(raw).path("workspaces");
            JsonNode array =
                workspaces.isArray() ? workspaces : (workspaces.isObject() ? workspaces.path("packages") : null);
            if (array == null || !array.isArray()) {
                return List.of();
            }
            List<String> patterns = new ArrayList<>();
            for (JsonNode item : array) {
                String val = item.asString("").strip();
                if (!val.isEmpty() && !val.startsWith("!")) {
                    patterns.add(val);
                }
            }
            return patterns;
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
    }

    private static void collectMatchingNodePackages(Path root, String rawPattern, Set<String> out) {
        String pattern = rawPattern.replace('\\', '/').strip();
        while (pattern.startsWith("./")) {
            pattern = pattern.substring(2);
        }
        while (pattern.endsWith("/")) {
            pattern = pattern.substring(0, pattern.length() - 1);
        }
        if (pattern.isEmpty() || pattern.contains("..")) {
            return;
        }
        if (!pattern.contains("*")) {
            addIfNodePackage(root, root.resolve(pattern), out);
            return;
        }
        if (pattern.endsWith("/**")) {
            String base = pattern.substring(0, pattern.length() - 3);
            scanNodePackagesDepthTwo(root, base.isEmpty() ? root : root.resolve(base), out);
            return;
        }
        if (pattern.endsWith("/*")) {
            String base = pattern.substring(0, pattern.length() - 2);
            scanDirectChildNodePackages(root, base.isEmpty() ? root : root.resolve(base), out);
            return;
        }
        int starIdx = pattern.indexOf("/*/");
        if (starIdx >= 0) {
            String prefix = pattern.substring(0, starIdx);
            String suffix = pattern.substring(starIdx + 3);
            Path baseDir = prefix.isEmpty() ? root : root.resolve(prefix);
            if (!Files.isDirectory(baseDir) || Files.isSymbolicLink(baseDir)) {
                return;
            }
            try (Stream<Path> children = Files.list(baseDir)) {
                for (Path child : children.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).sorted()
                    .toList()) {
                    if (!isSkippedSubdir(child)) {
                        addIfNodePackage(root, child.resolve(suffix), out);
                    }
                }
            } catch (IOException e) {
                log.debug("扫描 monorepo 目录失败 ({}): {}", baseDir, e.getMessage());
            }
        }
    }

    private static void scanBoundedNodeSubdirs(Path root, Set<String> out) {
        try (Stream<Path> children = Files.list(root)) {
            for (Path child : children.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).sorted()
                .toList()) {
                if (isSkippedSubdir(child)) {
                    continue;
                }
                addIfNodePackage(root, child, out);
                if (MONOREPO_CONTAINER_DIRS.contains(child.getFileName().toString().toLowerCase(Locale.ROOT))) {
                    scanDirectChildNodePackages(root, child, out);
                }
            }
        } catch (IOException e) {
            log.debug("扫描子项目目录失败 ({}): {}", root, e.getMessage());
        }
    }

    private static void scanNodePackagesDepthTwo(Path root, Path baseDir, Set<String> out) {
        if (!Files.isDirectory(baseDir) || Files.isSymbolicLink(baseDir)) {
            return;
        }
        try (Stream<Path> level1 = Files.list(baseDir)) {
            for (Path child : level1.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).sorted()
                .toList()) {
                if (isSkippedSubdir(child)) {
                    continue;
                }
                addIfNodePackage(root, child, out);
                scanDirectChildNodePackages(root, child, out);
            }
        } catch (IOException e) {
            log.debug("扫描二级子项目目录失败 ({}): {}", baseDir, e.getMessage());
        }
    }

    private static void scanDirectChildNodePackages(Path root, Path baseDir, Set<String> out) {
        if (!Files.isDirectory(baseDir) || Files.isSymbolicLink(baseDir)) {
            return;
        }
        try (Stream<Path> children = Files.list(baseDir)) {
            for (Path child : children.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).sorted()
                .toList()) {
                if (!isSkippedSubdir(child)) {
                    addIfNodePackage(root, child, out);
                }
            }
        } catch (IOException e) {
            log.debug("扫描直接子目录失败 ({}): {}", baseDir, e.getMessage());
        }
    }

    private static void addIfNodePackage(Path root, Path candidate, Set<String> out) {
        Path normalized = candidate.toAbsolutePath().normalize();
        if (normalized.equals(root) || !normalized.startsWith(root) || Files.isSymbolicLink(normalized)) {
            return;
        }
        if (Files.isRegularFile(normalized.resolve("package.json"), LinkOption.NOFOLLOW_LINKS)) {
            out.add(root.relativize(normalized).toString().replace('\\', '/'));
        }
    }

    private static boolean isSkippedSubdir(Path dir) {
        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
        return name.isEmpty() || name.startsWith(".") || IGNORED_ENTRIES.contains(name);
    }

    private static int leadingSpaces(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }

    private static String stripYamlValue(String raw) {
        String s = raw.strip();
        if (s.isEmpty()) {
            return "";
        }
        char first = s.charAt(0);
        if (first == '\'' || first == '"') {
            int end = s.indexOf(first, 1);
            return end > 0 ? s.substring(1, end).strip() : s.substring(1).strip();
        }
        int comment = s.indexOf(" #");
        return (comment >= 0 ? s.substring(0, comment) : s).strip();
    }

    private static int scriptPriority(String name) {
        String lower = name.strip().toLowerCase(Locale.ROOT);
        if (TYPECHECK_SCRIPTS.contains(lower)) {
            return PRIORITY_TYPECHECK;
        }
        if (matchesPrefixedVariant(lower, TYPECHECK_PREFIXES)) {
            return PRIORITY_TYPECHECK_VARIANT;
        }
        if (LINT_SCRIPTS.contains(lower)) {
            return PRIORITY_LINT;
        }
        if (matchesPrefixedVariant(lower, LINT_PREFIXES)) {
            return PRIORITY_LINT_VARIANT;
        }
        if (TEST_SCRIPTS.contains(lower)) {
            return PRIORITY_TEST;
        }
        if (BUILD_SCRIPTS.contains(lower)) {
            return PRIORITY_BUILD;
        }
        if (lower.startsWith("check:") || lower.startsWith("check-") || lower.startsWith("check_")) {
            return PRIORITY_DOMAIN_CHECK;
        }
        return PRIORITY_OTHER_KEY;
    }

    private static boolean matchesPrefixedVariant(String lower, List<String> prefixes) {
        for (String prefix : prefixes) {
            if (lower.startsWith(prefix + ":") || lower.startsWith(prefix + "-") || lower.startsWith(prefix + "_")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isKeyNodeScript(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.strip().toLowerCase(Locale.ROOT);
        for (String prefix : KEY_SCRIPT_PREFIXES) {
            if (lower.equals(prefix) || lower.startsWith(prefix + ":") || lower.startsWith(prefix + "-")
                || lower.startsWith(prefix + "_")) {
                return true;
            }
        }
        return false;
    }
}
