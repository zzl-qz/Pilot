package com.pilot.server.agent;

import java.io.IOException;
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

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Monorepo 与多语言子项目发现辅助：解析 pnpm-workspace.yaml、package.json#workspaces、
 * 浅层子项目目录以及关键验证脚本，供仓库摘要与预定位模块复用。
 */
@Slf4j
final class MonorepoWorkspaceScanner {

    static final int MAX_BASE_SCRIPTS = MonorepoWorkspaceScripts.MAX_BASE_SCRIPTS; // 基础门禁脚本上限
    static final int MAX_TARGETED_SCRIPTS = MonorepoWorkspaceScripts.MAX_TARGETED_SCRIPTS; // 定向检查脚本上限
    static final int MAX_CHILD_NODE_PROJECTS = 16; // 摘要中最多展示的 Node 子项目数量
    private static final int MAX_STANDALONE_CHECK_SCRIPTS = 8; // 单包独立检查脚本展示上限
    private static final int MAX_OTHER_SUBPROJECTS = 8; // 其他语言子项目展示上限
    private static final Pattern LEADING_DOT_OR_TRAILING_SLASH = Pattern.compile("^(?:\\./)++|/++$");

    private static final List<String> PRIORITY_APP_PREFIXES = List.of("apps/", "services/", "web/"); // 业务应用优先前缀
    private static final Set<String> MONOREPO_CONTAINER_DIRS =
        Set.of("apps", "packages", "services", "libs", "modules", "workspaces", "frontend", "backend", "web", "server");
    private static final List<String> ROOT_FINGERPRINT_FILES =
        List.of("package.json", "pnpm-workspace.yaml", "pnpm-lock.yaml", "yarn.lock", "bun.lock", "bun.lockb",
            "pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "pyproject.toml",
            "requirements.txt", "uv.lock", "poetry.lock", "Cargo.toml", "go.mod", "go.work", "tsconfig.json",
            "biome.json", "biome.jsonc", "config/checkstyle/checkstyle.xml", ".pilot/rules");
    private static final List<String> SUBPROJECT_MANIFESTS = List.of("package.json", "pom.xml", "build.gradle",
        "build.gradle.kts", "pyproject.toml", "Cargo.toml", "go.mod");
    private static final Set<String> IGNORED_ENTRIES = Set.of(".git", ".pilot", ".idea", ".vscode", ".gradle", ".venv",
        "__pycache__", "node_modules", "target", "build", "dist", "out");

    @Getter
    static class NodeSubprojectDiscovery {

        private final List<Path> shown; // 截断后的展示子包路径列表
        private final int totalCount; // 发现的子包总数

        NodeSubprojectDiscovery(List<Path> shown, int totalCount) {
            this.shown = shown;
            this.totalCount = totalCount;
        }
    }

    @Getter
    static class PackageScriptsSummary {

        static final PackageScriptsSummary EMPTY = new PackageScriptsSummary(List.of(), List.of(), 0, false);

        private final List<String> baseScripts; // 基础门禁脚本（typecheck / lint / test / build）
        private final List<String> targetedScripts; // 领域定向脚本（check:* / verify:* / test:*）
        private final int omittedCount; // 超配额被省略的关键脚本数量
        private final boolean slowFullTest; // test 脚本是否含慢速全量套件

        PackageScriptsSummary(List<String> baseScripts, List<String> targetedScripts, int omittedCount,
            boolean slowFullTest) {
            this.baseScripts = baseScripts;
            this.targetedScripts = targetedScripts;
            this.omittedCount = omittedCount;
            this.slowFullTest = slowFullTest;
        }

        List<String> allScripts() {
            return Stream.concat(baseScripts.stream(), targetedScripts.stream()).toList();
        }

        boolean isEmpty() {
            return baseScripts.isEmpty() && targetedScripts.isEmpty();
        }
    }

    private MonorepoWorkspaceScanner() {
    }

    /** 发现 monorepo（含 !negation）及容器目录中的 Node 子包。 */
    static List<Path> discoverNodeSubprojects(Path root) {
        return discoverNodeSubprojectsWithTotal(root).getShown();
    }

    /** 提示里只列前几个子项目，但总数要按实际找到的算。 */
    static NodeSubprojectDiscovery discoverNodeSubprojectsWithTotal(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        List<String> sorted = discoverAllNodeSubprojectRelPaths(normalizedRoot);
        List<Path> shown = sorted.stream().limit(MAX_CHILD_NODE_PROJECTS).map(normalizedRoot::resolve).toList();
        return new NodeSubprojectDiscovery(shown, sorted.size());
    }

    /** 全量发现并按 apps/services/web 优先排序的 Node 子包相对路径。 */
    static List<String> discoverAllNodeSubprojectRelPaths(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        List<String> includes = new ArrayList<>();
        List<String> excludes = new ArrayList<>();
        // 仓库可能同时在 pnpm 和 package.json 里声明了子包，先合并规则。
        splitPatterns(MonorepoWorkspaceScripts.readPnpmWorkspacePatterns(normalizedRoot), includes, excludes);
        splitPatterns(MonorepoWorkspaceScripts.readPackageJsonWorkspaces(normalizedRoot), includes, excludes);

        Set<String> relPaths = new TreeSet<>();
        for (String pattern : includes) {
            collectMatchingNodePackages(normalizedRoot, pattern, relPaths);
        }
        // 没写进清单的浅层子项目也找一遍，最后统一应用排除规则。
        scanBoundedNodeSubdirs(normalizedRoot, relPaths);
        return relPaths.stream().filter(rel -> !isExcludedRelPath(rel, excludes))
            .sorted(Comparator.comparingInt(MonorepoWorkspaceScanner::subprojectTier).thenComparing(String::compareTo))
            .toList();
    }

    /** 提醒模型到哪个子目录运行脚本，避免在仓库根目录用错配置。 */
    static String formatChildNodeProjectsHint(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        NodeSubprojectDiscovery discovery = discoverNodeSubprojectsWithTotal(normalizedRoot);
        List<Path> subprojects = discovery.getShown();
        if (subprojects.isEmpty()) {
            return "";
        }
        List<String> entries = new ArrayList<>(subprojects.size());
        // 提示里用相对路径，复制到其他机器也能看出项目位置。
        for (Path sub : subprojects) {
            String rel = normalizedRoot.relativize(sub).toString().replace('\\', '/');
            entries.add(formatSingleNodeSubproject(rel, sub));
        }
        // 列不完时给出总数，避免模型以为仓库只有这几个子项目。
        String totalSuffix =
            discovery.getTotalCount() > subprojects.size() ? "等共 " + discovery.getTotalCount() + " 个子包" : "";
        return "；Node 子项目：" + String.join("、", entries) + totalSuffix
            + "（在子项目 workdir 运行脚本；`tsc` 勿传文件路径参数以免忽略 tsconfig.json，勿对未改文件跑 `--write` 格式化）";
    }

    /** 补充根目录清单里看不出的其他语言项目。 */
    static String formatOtherSubprojectsHint(Path root, boolean hasRootMaven, boolean hasRootGradle,
        boolean hasRootPython, boolean hasRootRust, boolean hasRootGo) {
        Map<String, String> found = new LinkedHashMap<>();
        for (Path child : listCleanSubdirs(root)) {
            if (found.size() >= MAX_OTHER_SUBPROJECTS) break;
            String name = child.getFileName().toString();
            // 先看这个目录本身是不是项目，再决定要不要找里面的子项目。
            String stack = detectOtherStack(child, hasRootMaven, hasRootGradle, hasRootPython, hasRootRust, hasRootGo);
            if (stack != null) {
                found.put(name, stack);
                continue;
            }
            collectContainerSubprojects(child, name, found);
        }
        if (found.isEmpty()) {
            return "";
        }
        String listed =
            found.entrySet().stream().map(e -> e.getKey() + "(" + e.getValue() + ")").collect(Collectors.joining("、"));
        return "；其他语言子项目：" + listed;
    }

    static List<String> extractKeyPackageScripts(Path packageJson) {
        return MonorepoWorkspaceScripts.extractKeyPackageScripts(packageJson,
            MonorepoWorkspaceScripts.MAX_PACKAGE_SCRIPTS);
    }

    static List<String> extractKeyPackageScripts(Path packageJson, int maxCount) {
        return MonorepoWorkspaceScripts.extractKeyPackageScripts(packageJson, maxCount);
    }

    static PackageScriptsSummary inspectPackageScripts(Path packageJson) {
        return MonorepoWorkspaceScripts.inspectPackageScripts(packageJson);
    }

    static List<String> discoverStandaloneCheckScripts(Path projectDir) {
        return MonorepoWorkspaceScripts.discoverStandaloneCheckScripts(projectDir);
    }

    /** 基于 stat 元数据（mtime+size，不读文件内容）计算根与子包清单指纹，供缓存快速命中。 */
    static String manifestMtimeSignature(Path root, boolean includeTopDirMtime) {
        if (root == null) {
            return "";
        }
        Path normalized = root.toAbsolutePath().normalize();
        StringBuilder sb = new StringBuilder(256);
        // 需要感知新增或删除顶层目录时，把根目录的修改时间也带上。
        if (includeTopDirMtime) {
            appendFileStat(sb, ".", normalized);
        }
        for (String rel : ROOT_FINGERPRINT_FILES) {
            appendFileStat(sb, rel, normalized.resolve(rel));
        }
        // 常见的多项目目录还得往下看一层，里面的清单变了也要刷新提示。
        for (Path child : listCleanSubdirs(normalized)) {
            String name = child.getFileName().toString();
            appendChildManifestStats(sb, name, child);
            appendContainerManifestStats(sb, name, child);
        }
        return sb.toString();
    }

    /** 快速判断工作区声明是否变化，只查根目录和两个常见清单。 */
    static String quickWorkspaceManifestSig(Path root) {
        StringBuilder sb = new StringBuilder(64);
        appendFileStat(sb, "pnpm-workspace.yaml", root.resolve("pnpm-workspace.yaml"));
        appendFileStat(sb, "package.json", root.resolve("package.json"));
        appendFileStat(sb, ".", root);
        return sb.toString();
    }

    /** 子包可能既有包管理器脚本，也有能直接运行的检查文件。 */
    private static String formatSingleNodeSubproject(String rel, Path sub) {
        PackageScriptsSummary summary = inspectPackageScripts(sub.resolve("package.json"));
        List<String> standalone = discoverStandaloneCheckScripts(sub);
        if (summary.isEmpty() && standalone.isEmpty()) return rel;
        List<String> parts = new ArrayList<>();
        appendPackageScriptsPart(rel, summary, parts);
        appendStandaloneScriptsPart(standalone, parts);
        return rel + "（" + String.join("；", parts) + "）";
    }

    /** 列不完的脚本告诉模型去哪里找完整定义。 */
    private static void appendPackageScriptsPart(String rel, PackageScriptsSummary summary, List<String> parts) {
        List<String> scripts = summary.allScripts();
        if (scripts.isEmpty()) return;
        String joined = scripts.stream().map(s -> "`" + s + "`").collect(Collectors.joining("、"));
        if (summary.getOmittedCount() > 0) {
            joined = joined + "、+" + summary.getOmittedCount() + " 条见 " + rel + "/package.json";
        }
        parts.add(joined);
    }

    private static void appendStandaloneScriptsPart(List<String> standalone, List<String> parts) {
        if (standalone.isEmpty()) return;
        int show = Math.min(standalone.size(), MAX_STANDALONE_CHECK_SCRIPTS);
        String joinedFiles =
            standalone.subList(0, show).stream().map(s -> "`" + s + "`").collect(Collectors.joining("、"));
        String extra = standalone.size() > show ? "、+" + (standalone.size() - show) : "";
        parts.add("独立脚本 " + joinedFiles + extra);
    }

    /** 只有常见的项目集合目录才多找一层，避免把普通源码目录翻个遍。 */
    private static void collectContainerSubprojects(Path container, String containerName, Map<String, String> found) {
        if (!MONOREPO_CONTAINER_DIRS.contains(containerName.toLowerCase(Locale.ROOT))) return;
        for (Path sub : listCleanSubdirs(container)) {
            if (found.size() >= MAX_OTHER_SUBPROJECTS) return;
            String subStack = detectOtherStack(sub, false, false, false, false, false);
            if (subStack != null) found.put(containerName + "/" + sub.getFileName(), subStack);
        }
    }

    private static void appendContainerManifestStats(StringBuilder sb, String name, Path child) {
        if (!MONOREPO_CONTAINER_DIRS.contains(name.toLowerCase(Locale.ROOT))) return;
        for (Path sub : listCleanSubdirs(child)) {
            appendChildManifestStats(sb, name + "/" + sub.getFileName(), sub);
        }
    }

    /** 按项目清单辨认语言或构建方式，调用方可以跳过根项目已有的类型。 */
    private static String detectOtherStack(Path dir, boolean skipMaven, boolean skipGradle, boolean skipPython,
        boolean skipRust, boolean skipGo) {
        // 同一目录有多个清单时，按下面的顺序取第一个符合的。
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

    /** 脚本目录里的文件增删也会改变推荐命令，和清单一起记录。 */
    private static void appendChildManifestStats(StringBuilder sb, String relDir, Path dir) {
        for (String manifest : SUBPROJECT_MANIFESTS) {
            appendFileStat(sb, relDir + "/" + manifest, dir.resolve(manifest));
        }
        appendFileStat(sb, relDir + "/scripts", dir.resolve("scripts"));
    }

    /** 用修改时间和文件大小判断提示是否需要重建，不读文件正文。 */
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

    /** 枚举下一层可能放子项目的目录，跳过符号链接和生成目录。 */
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

    /** 只展开这里支持的几种常见子包写法，不做无限深度搜索。 */
    private static void collectMatchingNodePackages(Path root, String rawPattern, Set<String> out) {
        String pattern = normalizePattern(rawPattern);
        if (pattern.isEmpty()) {
            return;
        }
        if (!pattern.contains("*")) {
            addIfNodePackage(root, root.resolve(pattern), out);
            return;
        }
        // 即使写了递归通配符，也只查下面两层目录。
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
        // 通配符在路径中间时，先列出这一层，再接上后面的固定目录。
        int starIdx = pattern.indexOf("/*/");
        if (starIdx < 0) return;
        String prefix = pattern.substring(0, starIdx);
        String suffix = pattern.substring(starIdx + 3);
        listCleanSubdirs(prefix.isEmpty() ? root : root.resolve(prefix))
            .forEach(child -> addIfNodePackage(root, child.resolve(suffix), out));
    }

    /** 清单没写全时补查第一层和常见子项目集合目录。 */
    private static void scanBoundedNodeSubdirs(Path root, Set<String> out) {
        for (Path child : listCleanSubdirs(root)) {
            addIfNodePackage(root, child, out);
            if (MONOREPO_CONTAINER_DIRS.contains(child.getFileName().toString().toLowerCase(Locale.ROOT))) {
                listCleanSubdirs(child).forEach(sub -> addIfNodePackage(root, sub, out));
            }
        }
    }

    /** 必须是根目录下真正带 package.json 的子目录，项目自己不算。 */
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

    /** 带感叹号的是排除项，等候选收齐后再统一过滤。 */
    private static void splitPatterns(List<String> rawPatterns, List<String> includes, List<String> excludes) {
        for (String raw : rawPatterns) {
            String trimmed = raw == null ? "" : raw.strip();
            if (trimmed.isEmpty()) continue;
            if (!trimmed.startsWith("!")) {
                includes.add(trimmed);
                continue;
            }
            String negated = normalizePattern(trimmed.substring(1));
            if (!negated.isEmpty()) excludes.add(negated);
        }
    }

    private static String normalizePattern(String raw) {
        String s = LEADING_DOT_OR_TRAILING_SLASH.matcher(raw.replace('\\', '/').strip()).replaceAll("");
        return s.contains("..") ? "" : s;
    }

    /** 明确写出的目录连子目录一起排除，带星号时按路径规则匹配。 */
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

    /** 把排除规则转换成匹配整条相对路径的表达式。 */
    private static Pattern compileGlobRegex(String glob) {
        StringBuilder regex = new StringBuilder("^");
        for (int idx = 0; idx < glob.length(); idx++) {
            // 双星号允许跨层，旁边的斜杠也要考虑中间一层目录都没有的情况。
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
                // 单星号和问号不能跨目录，其他字符按原文匹配。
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
}
