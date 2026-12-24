package com.pilot.core.tool.code;

import com.pilot.core.tool.file.SearchTool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 多生态模块布局发现器：零外部命令地解析 Maven、Gradle、Node/pnpm、Cargo、Go 与 Python 清单中的子模块目录
 */
final class RepoArchitectureModuleDiscovery {

    private static final long MAX_MANIFEST_BYTES = 128 * 1024; // 单个构建清单读取上限
    private static final Set<String> NODE_CONTAINER_DIRS = Set.of(
            "apps", "packages", "services", "libs", "modules", "workspaces", "frontend", "backend", "web", "server");

    private RepoArchitectureModuleDiscovery() {
    }

    /**
     * 按严格字典序汇总根目录下所有生态声明的候选子模块相对路径
     */
    static TreeSet<String> discoverRawModules(Path root) {
        TreeSet<String> modules = new TreeSet<>();
        discoverMavenModules(root, modules);
        discoverGradleModules(root, modules);
        discoverNodeWorkspaces(root, modules);
        discoverCargoModules(root, modules);
        discoverGoModules(root, modules);
        discoverPythonModules(root, modules);
        return modules;
    }

    /** 从根 pom.xml 扫出所有 <module>...</module> 子模块相对路径 */
    private static void discoverMavenModules(Path root, Set<String> modules) {
        String pom = readSmallFile(root.resolve("pom.xml"));
        if (pom.isEmpty()) {
            return;
        }

        // 线性扫 <module> 标签，跳过空白和含 .. 的非法路径
        int pos = 0;
        while ((pos = pom.indexOf("<module>", pos)) >= 0) {
            int end = pom.indexOf("</module>", pos + 8);
            if (end < 0) {
                break;
            }
            String mod = normalizeModulePath(pom.substring(pos + 8, end));
            if (!mod.isEmpty()) {
                modules.add(mod);
            }
            pos = end + 9;
        }
    }

    /** 从 settings.gradle(.kts) 的 include 语句里提取 Gradle 子模块 */
    private static void discoverGradleModules(Path root, Set<String> modules) {
        String settings = readSmallFile(root.resolve("settings.gradle.kts"));
        if (settings.isEmpty()) settings = readSmallFile(root.resolve("settings.gradle"));
        if (settings.isEmpty()) return;
        for (String line : settings.split("\\R")) {
            addGradleIncludeModules(line.strip(), modules);
        }
    }

    private static void addGradleIncludeModules(String trimmed, Set<String> modules) {
        if (!trimmed.startsWith("include")) return;
        for (String lit : extractAllQuotedLiterals(trimmed)) {
            String normalized = normalizeModulePath(lit.replace(':', '/'));
            if (!normalized.isEmpty()) modules.add(normalized);
        }
    }

    private static void discoverNodeWorkspaces(Path root, Set<String> modules) {
        List<String> includes = new ArrayList<>();
        List<String> excludes = new ArrayList<>();
        collectPnpmWorkspacePatterns(readSmallFile(root.resolve("pnpm-workspace.yaml")), includes, excludes);
        collectPackageJsonWorkspaces(readSmallFile(root.resolve("package.json")), includes, excludes);

        // 展开显式 workspace 模式并补充常见顶层与容器目录下的 package.json
        Set<String> candidates = new TreeSet<>();
        for (String inc : includes) {
            expandWorkspaceGlob(root, inc, true, candidates);
        }
        for (Path child : RepoArchitectureScanner.listSortedChildren(root)) {
            String name = child.getFileName().toString();
            if (!Files.isDirectory(child) || name.startsWith(".") || SearchTool.SKIPPED_DIRECTORIES.contains(name)) {
                continue;
            }
            if (Files.isRegularFile(child.resolve("package.json"))) {
                candidates.add(name);
            } else if (Files.isRegularFile(child.resolve("frontend/package.json"))) {
                candidates.add(name + "/frontend");
            }
            collectContainerNodeModules(child, name, candidates);
        }

        for (String candidate : candidates) {
            if (!isExcludedByNegation(candidate, excludes)) modules.add(candidate);
        }
    }

    private static void collectPackageJsonWorkspaces(String pkg, List<String> includes, List<String> excludes) {
        int wsIdx = pkg.indexOf("\"workspaces\"");
        if (wsIdx < 0) return;
        int open = pkg.indexOf('[', wsIdx);
        int close = open >= 0 ? pkg.indexOf(']', open) : -1;
        if (open < 0 || close <= open) return;
        for (String pattern : extractAllQuotedLiterals(pkg.substring(open + 1, close))) {
            classifyWorkspacePattern(pattern, includes, excludes);
        }
    }

    private static void collectContainerNodeModules(Path container, String containerName, Set<String> candidates) {
        if (!NODE_CONTAINER_DIRS.contains(containerName.toLowerCase(Locale.ROOT))) return;
        for (Path sub : RepoArchitectureScanner.listSortedChildren(container)) {
            if (!isValidSubdir(sub) || !Files.isRegularFile(sub.resolve("package.json"))) continue;
            candidates.add(containerName + "/" + sub.getFileName());
        }
    }

    /** 解析 pnpm-workspace.yaml 的 packages 列表，把 ! 开头条目分流到排除集合 */
    private static void collectPnpmWorkspacePatterns(String yaml, List<String> includes, List<String> excludes) {
        if (yaml.isEmpty()) {
            return;
        }

        // 遇到顶格非缩进行切换区块：只收集 packages: 下方的缩进 "- ..." 列表项
        boolean inPackages = false;
        for (String raw : yaml.split("\\R")) {
            String stripped = raw.strip();
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            if (!Character.isWhitespace(raw.charAt(0))) {
                inPackages = stripped.startsWith("packages:");
                continue;
            }
            if (inPackages && stripped.startsWith("-")) {
                classifyWorkspacePattern(stripYamlItem(stripped.substring(1)), includes, excludes);
            }
        }
    }

    /** 按是否以 '!' 开头把 workspace 模式归类到 includes 或 excludes */
    private static void classifyWorkspacePattern(String raw, List<String> includes, List<String> excludes) {
        String s = raw == null ? "" : raw.strip();
        if (s.isEmpty()) {
            return;
        }
        if (s.startsWith("!")) {
            String negated = normalizeModulePath(s.substring(1));
            if (!negated.isEmpty()) {
                excludes.add(negated);
            }
        } else {
            includes.add(s);
        }
    }

    private static String stripYamlItem(String raw) {
        String s = raw.strip();
        if (s.isEmpty()) {
            return "";
        }
        char q = s.charAt(0);
        if (q == '\'' || q == '"') {
            int end = s.indexOf(q, 1);
            return end > 0 ? s.substring(1, end).strip() : s.substring(1).strip();
        }
        int hash = s.indexOf(" #");
        return (hash >= 0 ? s.substring(0, hash) : s).strip();
    }

    private static boolean isExcludedByNegation(String relPath, List<String> excludes) {
        for (String pattern : excludes) {
            if (matchesNegationPattern(relPath, pattern)) return true;
        }
        return false;
    }

    private static boolean matchesNegationPattern(String relPath, String pattern) {
        if (!pattern.contains("*")) return relPath.equals(pattern) || relPath.startsWith(pattern + "/");
        return matchesGlob(relPath, pattern);
    }

    /** 把简单的 workspace glob（支持 /**、** /、*、?）翻译成锚定正则并匹配相对路径 */
    private static boolean matchesGlob(String path, String glob) {
        // 逐字符转义正则元字符，专门区分 /**、**/、单层 * 与单字符 ?
        StringBuilder rx = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '/' && i + 2 < glob.length() && glob.charAt(i + 1) == '*' && glob.charAt(i + 2) == '*') {
                rx.append("(?:/.*)?");
                i += 2;
            } else if (c == '*' && i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                boolean slashAfter = i + 2 < glob.length() && glob.charAt(i + 2) == '/';
                rx.append(slashAfter ? "(?:.*/)?" : ".*");
                i += slashAfter ? 2 : 1;
            } else if (c == '*') {
                rx.append("[^/]*");
            } else if (c == '?') {
                rx.append("[^/]");
            } else if ("\\.+[]{}()^$|".indexOf(c) >= 0) {
                rx.append('\\').append(c);
            } else {
                rx.append(c);
            }
        }
        return Pattern.compile(rx.append("$").toString()).matcher(path).matches();
    }

    /** 解析 Cargo.toml [workspace] 的 members 列表并展开通配成员 crate */
    private static void discoverCargoModules(Path root, Set<String> modules) {
        String toml = readSmallFile(root.resolve("Cargo.toml"));
        if (toml.isEmpty() || !toml.contains("[workspace]")) return;
        int membersIdx = toml.indexOf("members");
        if (membersIdx < 0) return;
        int open = toml.indexOf('[', membersIdx);
        int close = open >= 0 ? toml.indexOf(']', open) : -1;
        if (open < 0 || close <= open) return;
        for (String pattern : extractAllQuotedLiterals(toml.substring(open + 1, close))) {
            expandWorkspaceGlob(root, pattern, false, modules);
        }
    }

    private static void discoverGoModules(Path root, Set<String> modules) {
        collectGoWorkModules(root, modules);
        collectGoCmdModules(root, modules);
    }

    private static void collectGoWorkModules(Path root, Set<String> modules) {
        String goWork = readSmallFile(root.resolve("go.work"));
        if (goWork.isEmpty()) return;
        for (String line : goWork.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.startsWith("./")) continue;
            String mod = normalizeModulePath(trimmed);
            if (!mod.isEmpty()) modules.add(mod);
        }
    }

    private static void collectGoCmdModules(Path root, Set<String> modules) {
        if (!Files.isRegularFile(root.resolve("go.mod")) || !Files.isDirectory(root.resolve("cmd"))) return;
        for (Path child : RepoArchitectureScanner.listSortedChildren(root.resolve("cmd"))) {
            if (Files.isDirectory(child) && !child.getFileName().toString().startsWith(".")) {
                modules.add("cmd/" + child.getFileName());
            }
        }
    }

    /** 识别根目录下含 __init__.py 或子 pyproject.toml 的顶层 Python 包，排除 tests/docs 等非业务目录 */
    private static void discoverPythonModules(Path root, Set<String> modules) {
        if (!Files.isRegularFile(root.resolve("pyproject.toml"))
                && !Files.isRegularFile(root.resolve("requirements.txt"))) {
            return;
        }

        // 只扫根下一层，跳过隐藏目录、构建缓存和测试/文档目录
        for (Path child : RepoArchitectureScanner.listSortedChildren(root)) {
            String name = child.getFileName().toString();
            if (!Files.isDirectory(child) || name.startsWith(".") || SearchTool.SKIPPED_DIRECTORIES.contains(name)
                    || "tests".equals(name) || "test".equals(name) || "docs".equals(name)) {
                continue;
            }
            if (Files.isRegularFile(child.resolve("__init__.py"))
                    || Files.isRegularFile(child.resolve("pyproject.toml"))) {
                modules.add(name);
            }
        }
    }

    /** 展开单层 /*、双层 /** 或字面路径的 workspace 声明，防越出 root 目录 */
    private static void expandWorkspaceGlob(Path root, String pattern, boolean requirePkgJson, Set<String> modules) {
        String clean = normalizeModulePath(pattern);
        if (clean.isEmpty()) {
            return;
        }

        // 以 /* 或 /** 结尾时按 1 层或 2 层枚举真实子目录；否则直接校验字面路径
        if (clean.endsWith("/**") || clean.endsWith("/*")) {
            boolean deep = clean.endsWith("/**");
            String parentRel = clean.substring(0, clean.length() - (deep ? 3 : 2));
            Path parent = parentRel.isEmpty() ? root : root.resolve(parentRel).normalize();
            if (parent.startsWith(root) && Files.isDirectory(parent)) {
                expandChildDirs(parent, parentRel, deep, requirePkgJson, modules);
            }
            return;
        }
        if (!clean.contains("*")
                && (!requirePkgJson || Files.isRegularFile(root.resolve(clean).resolve("package.json")))) {
            modules.add(clean);
        }
    }

    private static void expandChildDirs(Path parent, String parentRel, boolean deep, boolean requirePkgJson,
                                        Set<String> modules) {
        String prefix = parentRel.isEmpty() ? "" : parentRel + "/";
        for (Path child : RepoArchitectureScanner.listSortedChildren(parent)) {
            if (!isValidSubdir(child)) continue;
            String rel1 = prefix + child.getFileName();
            if (hasRequiredManifest(child, requirePkgJson)) modules.add(rel1);
            expandGrandchildDirs(child, rel1, deep, requirePkgJson, modules);
        }
    }

    private static void expandGrandchildDirs(Path child, String rel1, boolean deep, boolean requirePkgJson,
                                             Set<String> modules) {
        if (!deep) return;
        for (Path grand : RepoArchitectureScanner.listSortedChildren(child)) {
            if (isValidSubdir(grand) && hasRequiredManifest(grand, requirePkgJson)) {
                modules.add(rel1 + "/" + grand.getFileName());
            }
        }
    }

    private static boolean hasRequiredManifest(Path dir, boolean requirePkgJson) {
        return !requirePkgJson || Files.isRegularFile(dir.resolve("package.json"));
    }

    private static boolean isValidSubdir(Path dir) {
        String name = dir.getFileName().toString();
        return Files.isDirectory(dir) && !name.startsWith(".") && !SearchTool.SKIPPED_DIRECTORIES.contains(name);
    }

    /** 统一模块路径为无前导 ./、无首尾斜杠的相对斜杠路径，包含 .. 直接拒收防越界 */
    private static String normalizeModulePath(String raw) {
        if (raw == null) {
            return "";
        }

        // 剥掉 ./ 和首尾多余斜杠，含上级跳转 .. 视为非法路径直接丢弃
        String s = raw.strip().replace('\\', '/');
        while (s.startsWith("./")) {
            s = s.substring(2);
        }
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty() || s.contains("..")) {
            return "";
        }
        return s;
    }

    /** 提取文本中所有单引号或双引号字面量 */
    private static List<String> extractAllQuotedLiterals(String text) {
        List<String> out = new ArrayList<>();
        int i = 0;
        int len = text.length();
        while (i < len) {
            char quote = text.charAt(i);
            if (quote != '"' && quote != '\'') {
                i++;
                continue;
            }
            i = readQuotedLiteral(text, i + 1, quote, out);
        }
        return out;
    }

    /** 从引号后读取到配对闭合引号（处理反斜杠转义），把内容写入 out 并返回下一个扫描下标 */
    private static int readQuotedLiteral(String text, int from, char quote, List<String> out) {
        // 遇到 \x 跳过转义字符，遇到同类引号收束并返回闭合后的位置
        StringBuilder sb = new StringBuilder();
        int j = from;
        int len = text.length();
        while (j < len) {
            char c = text.charAt(j);
            if (c == '\\' && j + 1 < len) {
                sb.append(text.charAt(j + 1));
                j += 2;
                continue;
            }
            if (c == quote) {
                out.add(sb.toString());
                return j + 1;
            }
            sb.append(c);
            j++;
        }
        return j;
    }

    private static String readSmallFile(Path file) {
        if (!Files.isRegularFile(file)) {
            return "";
        }
        try {
            return Files.size(file) > MAX_MANIFEST_BYTES ? "" : Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }
}
