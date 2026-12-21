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
import java.util.regex.Pattern;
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
    static final int MAX_BASE_SCRIPTS = 8;
    static final int MAX_TARGETED_SCRIPTS = 20;
    private static final int MAX_PACKAGE_SCRIPTS = MAX_BASE_SCRIPTS + MAX_TARGETED_SCRIPTS;
    static final int MAX_CHILD_NODE_PROJECTS = 16;
    private static final int MAX_STANDALONE_CHECK_SCRIPTS = 8;
    private static final int MAX_OTHER_SUBPROJECTS = 8;
    private static final int MAX_PACKAGE_JSON_BYTES = 64 * 1024;
    private static final int PRIORITY_TYPECHECK = 10;
    private static final int PRIORITY_TYPECHECK_VARIANT = 15;
    private static final int PRIORITY_LINT = 20;
    private static final int PRIORITY_LINT_VARIANT = 25;
    private static final int PRIORITY_TEST = 30;
    private static final int PRIORITY_BUILD = 40;
    private static final int PRIORITY_BUILD_VARIANT = 45;
    private static final int PRIORITY_DOMAIN_CHECK = 50;
    private static final int PRIORITY_DOMAIN_VERIFY = 52;
    private static final int PRIORITY_DOMAIN_TEST = 55;
    private static final int PRIORITY_OTHER_KEY = 60;
    private static final List<String> PRIORITY_APP_PREFIXES = List.of("apps/", "services/", "web/");
    private static final Set<String> MONOREPO_CONTAINER_DIRS =
        Set.of("apps", "packages", "services", "libs", "modules", "workspaces", "frontend", "backend", "web", "server");
    private static final List<String> KEY_SCRIPT_PREFIXES = List.of("test", "lint", "tsc", "typecheck", "type-check",
        "vue-tsc", "eslint", "vitest", "jest", "biome", "check", "build", "verify");
    private static final Set<String> TYPECHECK_SCRIPTS =
        Set.of("tsc", "typecheck", "type-check", "check-types", "check:types", "vue-tsc");
    private static final List<String> TYPECHECK_PREFIXES =
        List.of("tsc", "typecheck", "type-check", "check-types", "vue-tsc");
    private static final Set<String> LINT_SCRIPTS = Set.of("lint", "biome:lint", "biome:check", "eslint");
    private static final List<String> LINT_PREFIXES = List.of("lint", "eslint", "biome");
    private static final Set<String> TEST_SCRIPTS = Set.of("test", "vitest", "jest");
    private static final Set<String> BUILD_SCRIPTS = Set.of("build");
    private static final Pattern STANDALONE_CHECK_FILE =
        Pattern.compile("^check-.+\\.(?:cjs|mjs|js|sh)$", Pattern.CASE_INSENSITIVE);
    private static final List<String> ROOT_FINGERPRINT_FILES =
        List.of("package.json", "pnpm-workspace.yaml", "pnpm-lock.yaml", "yarn.lock", "bun.lock", "bun.lockb",
            "pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "pyproject.toml",
            "requirements.txt", "uv.lock", "poetry.lock", "Cargo.toml", "go.mod", "go.work", "tsconfig.json",
            "biome.json", "biome.jsonc", "config/checkstyle/checkstyle.xml", ".pilot/rules");
    private static final List<String> SUBPROJECT_MANIFESTS = List.of("package.json", "pom.xml", "build.gradle",
        "build.gradle.kts", "pyproject.toml", "Cargo.toml", "go.mod");
    private static final Set<String> IGNORED_ENTRIES = Set.of(".git", ".pilot", ".idea", ".vscode", ".gradle", ".venv",
        "__pycache__", "node_modules", "target", "build", "dist", "out");

    record NodeSubprojectDiscovery(List<Path> shown, int totalCount) {
    }

    record PackageScriptsSummary(List<String> baseScripts, List<String> targetedScripts, int omittedCount,
        boolean slowFullTest) {
        static final PackageScriptsSummary EMPTY = new PackageScriptsSummary(List.of(), List.of(), 0, false);

        List<String> allScripts() {
            return Stream.concat(baseScripts.stream(), targetedScripts.stream()).toList();
        }

        boolean isEmpty() {
            return baseScripts.isEmpty() && targetedScripts.isEmpty();
        }
    }

    private MonorepoWorkspaceScanner() {
    }

    /** 发现 monorepo（pnpm-workspace.yaml / package.json#workspaces，含 !negation）及容器目录中的 Node 子包。 */
    static List<Path> discoverNodeSubprojects(Path root) {
        return discoverNodeSubprojectsWithTotal(root).shown();
    }

    static NodeSubprojectDiscovery discoverNodeSubprojectsWithTotal(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        List<String> sorted = discoverAllNodeSubprojectRelPaths(normalizedRoot);
        List<Path> shown = sorted.stream().limit(MAX_CHILD_NODE_PROJECTS).map(normalizedRoot::resolve).toList();
        return new NodeSubprojectDiscovery(shown, sorted.size());
    }

    /** 全量发现并按 apps/services/web 优先排序的 Node 子包相对路径（供 PreFlightLocator 复用）。 */
    static List<String> discoverAllNodeSubprojectRelPaths(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        List<String> includes = new ArrayList<>();
        List<String> excludes = new ArrayList<>();
        splitPatterns(readPnpmWorkspacePatterns(normalizedRoot), includes, excludes);
        splitPatterns(readPackageJsonWorkspaces(normalizedRoot), includes, excludes);

        Set<String> relPaths = new TreeSet<>();
        for (String pattern : includes) {
            collectMatchingNodePackages(normalizedRoot, pattern, relPaths);
        }
        scanBoundedNodeSubdirs(normalizedRoot, relPaths);
        return relPaths.stream().filter(rel -> !isExcludedRelPath(rel, excludes))
            .sorted(Comparator.comparingInt(MonorepoWorkspaceScanner::subprojectTier).thenComparing(String::compareTo))
            .toList();
    }

    static String formatChildNodeProjectsHint(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        NodeSubprojectDiscovery discovery = discoverNodeSubprojectsWithTotal(normalizedRoot);
        List<Path> subprojects = discovery.shown();
        if (subprojects.isEmpty()) {
            return "";
        }
        List<String> entries = new ArrayList<>(subprojects.size());
        for (Path sub : subprojects) {
            String rel = normalizedRoot.relativize(sub).toString().replace('\\', '/');
            entries.add(formatSingleNodeSubproject(rel, sub));
        }
        String totalSuffix = discovery.totalCount() > subprojects.size() ? "等共 " + discovery.totalCount() + " 个子包" : "";
        return "；Node 子项目：" + String.join("、", entries) + totalSuffix
            + "（在子项目 workdir 运行脚本；`tsc` 勿传文件路径参数以免忽略 tsconfig.json，勿对未改文件跑 `--write` 格式化）";
    }

    private static String formatSingleNodeSubproject(String rel, Path sub) {
        PackageScriptsSummary summary = inspectPackageScripts(sub.resolve("package.json"));
        List<String> standalone = discoverStandaloneCheckScripts(sub);
        if (summary.isEmpty() && standalone.isEmpty()) {
            return rel;
        }
        List<String> parts = new ArrayList<>();
        List<String> scripts = summary.allScripts();
        if (!scripts.isEmpty()) {
            String joined = scripts.stream().map(s -> "`" + s + "`").collect(Collectors.joining("、"));
            if (summary.omittedCount() > 0) {
                joined = joined + "、+" + summary.omittedCount() + " 条见 " + rel + "/package.json";
            }
            parts.add(joined);
        }
        if (!standalone.isEmpty()) {
            int show = Math.min(standalone.size(), MAX_STANDALONE_CHECK_SCRIPTS);
            String joinedFiles =
                standalone.subList(0, show).stream().map(s -> "`" + s + "`").collect(Collectors.joining("、"));
            String extra = standalone.size() > show ? "、+" + (standalone.size() - show) : "";
            parts.add("独立脚本 " + joinedFiles + extra);
        }
        return rel + "（" + String.join("；", parts) + "）";
    }

    static String formatOtherSubprojectsHint(Path root, boolean hasRootMaven, boolean hasRootGradle,
        boolean hasRootPython, boolean hasRootRust, boolean hasRootGo) {
        Map<String, String> found = new LinkedHashMap<>();
        for (Path child : listCleanSubdirs(root)) {
            if (found.size() >= MAX_OTHER_SUBPROJECTS) {
                break;
            }
            String name = child.getFileName().toString();
            String stack = detectOtherStack(child, hasRootMaven, hasRootGradle, hasRootPython, hasRootRust, hasRootGo);
            if (stack != null) {
                found.put(name, stack);
            } else if (MONOREPO_CONTAINER_DIRS.contains(name.toLowerCase(Locale.ROOT))) {
                for (Path sub : listCleanSubdirs(child)) {
                    if (found.size() >= MAX_OTHER_SUBPROJECTS) {
                        break;
                    }
                    String subStack = detectOtherStack(sub, false, false, false, false, false);
                    if (subStack != null) {
                        found.put(name + "/" + sub.getFileName(), subStack);
                    }
                }
            }
        }
        if (found.isEmpty()) {
            return "";
        }
        String listed =
            found.entrySet().stream().map(e -> e.getKey() + "(" + e.getValue() + ")").collect(Collectors.joining("、"));
        return "；其他语言子项目：" + listed;
    }

    private static String detectOtherStack(Path dir, boolean skipMaven, boolean skipGradle, boolean skipPython,
        boolean skipRust, boolean skipGo) {
        if (!skipPython && (hasFile(dir, "pyproject.toml") || hasFile(dir, "requirements.txt"))) {
            return "Python";
        }
        if (!skipRust && hasFile(dir, CargoProjectHint.MANIFEST)) {
            return "Rust";
        }
        if (!skipGo && hasFile(dir, "go.mod")) {
            return "Go";
        }
        if (!skipMaven && hasFile(dir, "pom.xml")) {
            return "Maven";
        }
        if (!skipGradle && (hasFile(dir, "build.gradle") || hasFile(dir, "build.gradle.kts"))) {
            return "Gradle";
        }
        return null;
    }

    private static boolean hasFile(Path dir, String name) {
        return Files.isRegularFile(dir.resolve(name));
    }

    static List<String> extractKeyPackageScripts(Path packageJson) {
        return extractKeyPackageScripts(packageJson, MAX_PACKAGE_SCRIPTS);
    }

    static List<String> extractKeyPackageScripts(Path packageJson, int maxCount) {
        if (maxCount <= 0) {
            return List.of();
        }
        List<String> all = inspectPackageScripts(packageJson).allScripts();
        return all.size() <= maxCount ? all : List.copyOf(all.subList(0, maxCount));
    }

    /** 双配额抽取关键 scripts：基础门禁 ≤8 条 + 定向检查 check:* / verify:* / test:* ≤20 条，同优先级字典序 tie-break。 */
    static PackageScriptsSummary inspectPackageScripts(Path packageJson) {
        String raw = readSmallUtf8(packageJson);
        if (raw.isEmpty()) {
            return PackageScriptsSummary.EMPTY;
        }
        try {
            JsonNode scripts = JSON.readTree(raw).path("scripts");
            if (!scripts.isObject()) {
                return PackageScriptsSummary.EMPTY;
            }
            String testBody = scripts.path("test").asString("").toLowerCase(Locale.ROOT);
            boolean slowFullTest = testBody.contains("--runinband") || testBody.contains("playwright")
                || testBody.contains("cypress") || testBody.contains("jest");
            List<String> base = new ArrayList<>();
            List<String> targeted = new ArrayList<>();
            for (String name : scripts.propertyNames()) {
                if (isKeyNodeScript(name)) {
                    (isTargetedCheckScript(name) ? targeted : base).add(name);
                }
            }
            Comparator<String> order =
                Comparator.comparingInt(MonorepoWorkspaceScanner::scriptPriority).thenComparing(String::compareTo);
            List<String> keptBase = base.stream().sorted(order).limit(MAX_BASE_SCRIPTS).toList();
            List<String> keptTargeted = targeted.stream().sorted(order).limit(MAX_TARGETED_SCRIPTS).toList();
            return new PackageScriptsSummary(keptBase, keptTargeted,
                (base.size() - keptBase.size()) + (targeted.size() - keptTargeted.size()), slowFullTest);
        } catch (RuntimeException e) {
            log.debug("解析 package.json scripts 失败 ({}): {}", packageJson, e.getMessage());
            return PackageScriptsSummary.EMPTY;
        }
    }

    /** 轻探测项目 {@code scripts/check-*.{cjs,mjs,js,sh}} 独立定向检查脚本。 */
    static List<String> discoverStandaloneCheckScripts(Path projectDir) {
        Path scriptsDir = projectDir == null ? null : projectDir.resolve("scripts");
        if (scriptsDir == null || !Files.isDirectory(scriptsDir) || Files.isSymbolicLink(scriptsDir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(scriptsDir)) {
            return files.filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p))
                .map(p -> p.getFileName().toString()).filter(MonorepoWorkspaceScanner::isStandaloneCheckFileName)
                .sorted().map(name -> "scripts/" + name).toList();
        } catch (IOException e) {
            log.debug("探测 scripts/check-* 失败 ({}): {}", scriptsDir, e.getMessage());
            return List.of();
        }
    }

    /** 仅基于 stat 元数据（mtime+size，不读文件内容）计算根与子包清单指纹，供 RepositoryBriefCache 快速命中跳过全盘扫描。 */
    static String manifestMtimeSignature(Path root, boolean includeTopDirMtime) {
        Path normalized = root.toAbsolutePath().normalize();
        StringBuilder sb = new StringBuilder(256);
        if (includeTopDirMtime) {
            appendFileStat(sb, ".", normalized);
        }
        for (String rel : ROOT_FINGERPRINT_FILES) {
            appendFileStat(sb, rel, normalized.resolve(rel));
        }
        for (Path child : listCleanSubdirs(normalized)) {
            String name = child.getFileName().toString();
            appendChildManifestStats(sb, name, child);
            if (MONOREPO_CONTAINER_DIRS.contains(name.toLowerCase(Locale.ROOT))) {
                for (Path sub : listCleanSubdirs(child)) {
                    appendChildManifestStats(sb, name + "/" + sub.getFileName(), sub);
                }
            }
        }
        return sb.toString();
    }

    static String quickWorkspaceManifestSig(Path root) {
        StringBuilder sb = new StringBuilder(64);
        appendFileStat(sb, "pnpm-workspace.yaml", root.resolve("pnpm-workspace.yaml"));
        appendFileStat(sb, "package.json", root.resolve("package.json"));
        appendFileStat(sb, ".", root);
        return sb.toString();
    }

    private static void appendChildManifestStats(StringBuilder sb, String relDir, Path dir) {
        for (String manifest : SUBPROJECT_MANIFESTS) {
            appendFileStat(sb, relDir + "/" + manifest, dir.resolve(manifest));
        }
        appendFileStat(sb, relDir + "/scripts", dir.resolve("scripts"));
    }

    private static void appendFileStat(StringBuilder sb, String label, Path target) {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            long mtime = Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS).toMillis();
            long size = Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) ? Files.size(target) : -1L;
            sb.append(label).append('=').append(mtime).append(':').append(size).append(';');
        } catch (IOException e) {
            log.debug("读取文件元数据失败 ({}): {}", target, e.getMessage());
        }
    }

    private static String readSmallUtf8(Path file) {
        if (file == null || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        try {
            byte[] all = Files.readAllBytes(file);
            return new String(all, 0, Math.min(all.length, MAX_PACKAGE_JSON_BYTES), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("读取清单文件失败 ({}): {}", file, e.getMessage());
            return "";
        }
    }

    private static List<Path> listCleanSubdirs(Path dir) {
        if (dir == null || !Files.isDirectory(dir) || Files.isSymbolicLink(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> Files.isDirectory(p) && !Files.isSymbolicLink(p) && !isSkippedSubdir(p)).sorted()
                .toList();
        } catch (IOException e) {
            log.debug("列举子目录失败 ({}): {}", dir, e.getMessage());
            return List.of();
        }
    }

    private static List<String> readPnpmWorkspacePatterns(Path root) {
        String text = readSmallUtf8(root.resolve("pnpm-workspace.yaml"));
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> patterns = new ArrayList<>();
        boolean inPackages = false;
        for (String rawLine : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            String stripped = rawLine.strip();
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            if (!Character.isWhitespace(rawLine.charAt(0))) {
                inPackages = stripped.startsWith("packages:");
                continue;
            }
            if (inPackages && stripped.startsWith("-")) {
                String item = stripYamlValue(stripped.substring(1));
                if (!item.isEmpty()) {
                    patterns.add(item);
                }
            }
        }
        return patterns;
    }

    private static List<String> readPackageJsonWorkspaces(Path root) {
        String raw = readSmallUtf8(root.resolve("package.json"));
        if (raw.isEmpty()) {
            return List.of();
        }
        try {
            JsonNode workspaces = JSON.readTree(raw).path("workspaces");
            JsonNode array =
                workspaces.isArray() ? workspaces : (workspaces.isObject() ? workspaces.path("packages") : null);
            if (array == null || !array.isArray()) {
                return List.of();
            }
            List<String> patterns = new ArrayList<>();
            for (JsonNode item : array) {
                String val = item.asString("").strip();
                if (!val.isEmpty()) {
                    patterns.add(val);
                }
            }
            return patterns;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private static void collectMatchingNodePackages(Path root, String rawPattern, Set<String> out) {
        String pattern = normalizePattern(rawPattern);
        if (pattern.isEmpty()) {
            return;
        }
        if (!pattern.contains("*")) {
            addIfNodePackage(root, root.resolve(pattern), out);
            return;
        }
        if (pattern.endsWith("/**")) {
            String base = pattern.substring(0, pattern.length() - 3);
            for (Path child : listCleanSubdirs(base.isEmpty() ? root : root.resolve(base))) {
                addIfNodePackage(root, child, out);
                listCleanSubdirs(child).forEach(sub -> addIfNodePackage(root, sub, out));
            }
            return;
        }
        if (pattern.endsWith("/*")) {
            String base = pattern.substring(0, pattern.length() - 2);
            listCleanSubdirs(base.isEmpty() ? root : root.resolve(base)).forEach(c -> addIfNodePackage(root, c, out));
            return;
        }
        int starIdx = pattern.indexOf("/*/");
        if (starIdx >= 0) {
            String prefix = pattern.substring(0, starIdx);
            String suffix = pattern.substring(starIdx + 3);
            listCleanSubdirs(prefix.isEmpty() ? root : root.resolve(prefix))
                .forEach(child -> addIfNodePackage(root, child.resolve(suffix), out));
        }
    }

    private static void scanBoundedNodeSubdirs(Path root, Set<String> out) {
        for (Path child : listCleanSubdirs(root)) {
            addIfNodePackage(root, child, out);
            if (MONOREPO_CONTAINER_DIRS.contains(child.getFileName().toString().toLowerCase(Locale.ROOT))) {
                listCleanSubdirs(child).forEach(sub -> addIfNodePackage(root, sub, out));
            }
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

    private static void splitPatterns(List<String> rawPatterns, List<String> includes, List<String> excludes) {
        for (String raw : rawPatterns) {
            String trimmed = raw == null ? "" : raw.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.startsWith("!")) {
                String negated = normalizePattern(trimmed.substring(1));
                if (!negated.isEmpty()) {
                    excludes.add(negated);
                }
            } else {
                includes.add(trimmed);
            }
        }
    }

    private static String normalizePattern(String raw) {
        String s = raw.replace('\\', '/').strip().replaceAll("^(?:\\./)++|/++$", "");
        return s.contains("..") ? "" : s;
    }

    private static boolean isExcludedRelPath(String relPath, List<String> excludes) {
        for (String pat : excludes) {
            boolean hit = !pat.contains("*") ? (relPath.equals(pat) || relPath.startsWith(pat + "/"))
                : compileGlobRegex(pat).matcher(relPath).matches();
            if (hit) {
                return true;
            }
        }
        return false;
    }

    private static Pattern compileGlobRegex(String glob) {
        StringBuilder regex = new StringBuilder("^");
        for (int idx = 0; idx < glob.length(); idx++) {
            if (glob.startsWith("/**", idx)) {
                regex.append("(?:/.*)?");
                idx += 2;
            } else if (glob.startsWith("**/", idx)) {
                regex.append("(?:.*/)?");
                idx += 2;
            } else if (glob.startsWith("**", idx)) {
                regex.append(".*");
                idx++;
            } else {
                char ch = glob.charAt(idx);
                regex.append(ch == '*' ? "[^/]*" : (ch == '?' ? "[^/]" : Pattern.quote(String.valueOf(ch))));
            }
        }
        return Pattern.compile(regex.append('$').toString());
    }

    private static int subprojectTier(String relPath) {
        String lower = relPath.toLowerCase(Locale.ROOT);
        return PRIORITY_APP_PREFIXES.stream().anyMatch(lower::startsWith) ? 0 : 1;
    }

    private static boolean isStandaloneCheckFileName(String fileName) {
        return STANDALONE_CHECK_FILE.matcher(fileName).matches();
    }

    private static boolean isTargetedCheckScript(String name) {
        String lower = name.strip().toLowerCase(Locale.ROOT);
        return !TYPECHECK_SCRIPTS.contains(lower)
            && (hasPrefixDelim(lower, "check") || hasPrefixDelim(lower, "verify") || hasPrefixDelim(lower, "test"));
    }

    private static boolean hasPrefixDelim(String lower, String prefix) {
        return lower.startsWith(prefix + ":") || lower.startsWith(prefix + "-") || lower.startsWith(prefix + "_");
    }

    private static int scriptPriority(String name) {
        String lower = name.strip().toLowerCase(Locale.ROOT);
        if (TYPECHECK_SCRIPTS.contains(lower)) {
            return PRIORITY_TYPECHECK;
        }
        if (TYPECHECK_PREFIXES.stream().anyMatch(p -> hasPrefixDelim(lower, p))) {
            return PRIORITY_TYPECHECK_VARIANT;
        }
        if (LINT_SCRIPTS.contains(lower)) {
            return PRIORITY_LINT;
        }
        if (LINT_PREFIXES.stream().anyMatch(p -> hasPrefixDelim(lower, p))) {
            return PRIORITY_LINT_VARIANT;
        }
        if (TEST_SCRIPTS.contains(lower)) {
            return PRIORITY_TEST;
        }
        if (BUILD_SCRIPTS.contains(lower)) {
            return PRIORITY_BUILD;
        }
        if (hasPrefixDelim(lower, "build")) {
            return PRIORITY_BUILD_VARIANT;
        }
        if (hasPrefixDelim(lower, "check")) {
            return PRIORITY_DOMAIN_CHECK;
        }
        if (hasPrefixDelim(lower, "verify")) {
            return PRIORITY_DOMAIN_VERIFY;
        }
        return hasPrefixDelim(lower, "test") ? PRIORITY_DOMAIN_TEST : PRIORITY_OTHER_KEY;
    }

    private static boolean isKeyNodeScript(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.strip().toLowerCase(Locale.ROOT);
        return KEY_SCRIPT_PREFIXES.stream().anyMatch(p -> lower.equals(p) || hasPrefixDelim(lower, p));
    }
}
