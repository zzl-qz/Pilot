package com.pilot.core.loop;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import lombok.Getter;

/**
 * 校验 Cargo Workspace 在修改成员 crate 源码后，是否仅运行了局部 -p/--package 测试而遗漏全仓或根 tests/ 集成回归。
 */
final class CargoWorkspaceCoverage {

    private static final String MANIFEST_NAME = "Cargo.toml"; // 根目录清单名
    private static final String ROOT_TESTS_DIR = "tests"; // 根集成测试目录名
    private static final String WORKSPACE_HEADER = "[workspace]"; // TOML 工作区段头
    private static final String WORKSPACE_SUBTABLE = "[workspace."; // 工作区子表前缀（如 [workspace.dependencies]）
    private static final String PACKAGE_HEADER = "[package]"; // 根包段头
    private static final String RUST_SUFFIX = ".rs"; // Rust 源码后缀
    private static final int MAX_MANIFEST_BYTES = 64 * 1024; // 最多读清单前 64KB，防超大文件拖慢校验
    private static final Set<String> ROOT_NON_MEMBER_DIRS = Set.of("tests", "src", "benches", "examples", "target"); // 根目录自带的标准非成员目录

    /** 解析根目录 Cargo.toml 得到的工作区结构快照 */
    @Getter
    private static class WorkspaceLayout {

        private final boolean workspace; // 是否声明了 [workspace]
        private final boolean hasRootPackage; // 根目录是否同时是根包
        private final boolean hasRootTests; // 根目录是否存在 tests/ 集成测试目录
        private final List<String> members; // members 列表原始模式

        WorkspaceLayout(boolean workspace, boolean hasRootPackage, boolean hasRootTests, List<String> members) {
            this.workspace = workspace;
            this.hasRootPackage = hasRootPackage;
            this.hasRootTests = hasRootTests;
            this.members = members;
        }
    }

    private CargoWorkspaceCoverage() {
    }

    /** 判断当前工作区是否命中“Cargo Workspace 成员 crate 改动后仅运行了局部 crate 测试”的覆盖缺口 */
    static boolean hasScopedMemberTestGap(Path workspaceRoot, Collection<String> changedFiles,
        List<String> passingTestChecks) {
        if (workspaceRoot == null || changedFiles == null || changedFiles.isEmpty() || passingTestChecks == null
            || passingTestChecks.isEmpty()) {
            return false;
        }
        WorkspaceLayout layout = detectWorkspace(workspaceRoot);
        if (layout == null || !qualifiesForCrossCrateCheck(workspaceRoot, layout)) {
            return false;
        }
        if (!touchesMemberCrateRustSource(workspaceRoot, layout, changedFiles)) {
            return false;
        }
        return CargoWorkspaceCommandAnalyzer.onlyRanScopedCrateTests(workspaceRoot, passingTestChecks);
    }

    /** 轻量解析根目录 Cargo.toml，识别是不是多 crate workspace 以及声明了哪些 members */
    private static WorkspaceLayout detectWorkspace(Path root) {
        // 先读根目录 Cargo.toml 前 64KB，没有或读空说明不是 Cargo 仓库
        Path manifest = root.resolve(MANIFEST_NAME);
        if (!Files.isRegularFile(manifest)) {
            return null;
        }
        String content = readManifestHead(manifest);
        if (content.isEmpty()) {
            return null;
        }

        // 逐行扫描段头与 [workspace].members 数组（支持跨多行书写）
        boolean workspace = false;
        boolean hasPackage = false;
        boolean inWorkspaceTable = false;
        boolean readingMembers = false;
        Set<String> members = new LinkedHashSet<>();
        for (String rawLine : content.lines().toList()) {
            String line = stripTomlComment(rawLine);
            if (line.isEmpty()) {
                continue;
            }
            if (!readingMembers && line.startsWith("[")) {
                inWorkspaceTable = WORKSPACE_HEADER.equals(line);
                workspace |= inWorkspaceTable || line.startsWith(WORKSPACE_SUBTABLE);
                hasPackage |= PACKAGE_HEADER.equals(line);
                continue;
            }
            if (!inWorkspaceTable) continue;
            String source = readingMembers ? line : extractKeyValue(line, "members");
            if (source == null) continue;
            collectQuotedStrings(source, members);
            readingMembers = source.indexOf(']') < 0;
        }

        // 顺带看一眼根目录有没有 tests/ 集成测试目录
        boolean hasRootTests = Files.isDirectory(root.resolve(ROOT_TESTS_DIR));
        return new WorkspaceLayout(workspace, hasPackage, hasRootTests, List.copyOf(members));
    }

    /** 判断这个 workspace 是否有跨 crate 回归风险：有根 tests/ 或至少 2 个 crate 才需要拦 */
    private static boolean qualifiesForCrossCrateCheck(Path root, WorkspaceLayout layout) {
        if (!layout.isWorkspace()) {
            return false;
        }
        // 根目录挂着集成测试时，只跑单个子 crate 测试一定会漏掉根 tests/
        if (layout.isHasRootTests()) {
            return true;
        }

        // 否则数一数总 crate 数，凑够 2 个就立刻返回，避免遍历大型目录
        int crateCount = layout.isHasRootPackage() ? 1 : 0;
        for (String rawMember : layout.getMembers()) {
            String member = normalizeRelPath(rawMember);
            if (member.isEmpty() || ".".equals(member)) {
                continue;
            }
            crateCount += countMatchingMemberCrates(root, member);
            if (crateCount >= 2) {
                return true;
            }
        }
        return false;
    }

    /** 估算单条 members 规则匹配到几个 crate（遇到通配符最多只数到 2 个就够判定） */
    private static int countMatchingMemberCrates(Path root, String memberPattern) {
        if (!memberPattern.contains("*") || !memberPattern.endsWith("/*")) return 1;
        String prefix = memberPattern.substring(0, memberPattern.length() - 2);
        Path base = prefix.isEmpty() ? root : root.resolve(prefix);
        if (!Files.isDirectory(base)) return 0;
        try (Stream<Path> children = Files.list(base)) {
            return (int)children.filter(Files::isDirectory)
                .filter(dir -> !dir.getFileName().toString().startsWith("."))
                .filter(dir -> !"target".equals(dir.getFileName().toString())).limit(2).count();
        } catch (IOException ignored) {
            return 0;
        }
    }

    /** 检查本次改动列表里有没有动到任意成员 crate 的 .rs 源码 */
    private static boolean touchesMemberCrateRustSource(Path root, WorkspaceLayout layout,
        Collection<String> changedFiles) {
        for (String rawPath : changedFiles) {
            String normalized = normalizeRelPath(rawPath);
            if (isMemberCrateRustSource(root, layout, normalized)) {
                return true;
            }
        }
        return false;
    }

    /** 判断单个改动路径是不是落在某个成员 crate 下的 Rust 源码文件 */
    private static boolean isMemberCrateRustSource(Path root, WorkspaceLayout layout, String path) {
        // 先排除非 .rs 文件、根目录直属文件以及根包标准目录（src/tests/target 等）
        if (path.isEmpty() || !path.toLowerCase(Locale.ROOT).endsWith(RUST_SUFFIX)) {
            return false;
        }
        int firstSlash = path.indexOf('/');
        if (firstSlash < 0) {
            return false;
        }
        String topDir = path.substring(0, firstSlash).toLowerCase(Locale.ROOT);
        if (ROOT_NON_MEMBER_DIRS.contains(topDir)) {
            return false;
        }

        // 清单里没写 members 时按嵌套 Cargo.toml 或 /src/ 兜底识别；写了就精确匹配 members 模式
        if (layout.getMembers().isEmpty()) {
            return hasNestedCargoManifest(root, path) || path.toLowerCase(Locale.ROOT).contains("/src/");
        }
        return layout.getMembers().stream().anyMatch(rawMember -> matchesMemberPattern(path, normalizeRelPath(rawMember)));
    }

    /** 判断文件路径是否命中 Cargo.toml 里写的一条 members 模式（支持字面路径、*、dir/*、dir/**） */
    private static boolean matchesMemberPattern(String path, String member) {
        if (member.isEmpty() || ".".equals(member)) {
            return false;
        }

        // 1. 精确子目录名直接按前缀匹配
        if (!member.contains("*")) {
            return path.startsWith(member + "/");
        }

        // 2. 常见 glob 写法：一级目录 *、前缀下一级 prefix/*、递归子树 prefix/**
        if ("*".equals(member)) {
            return path.indexOf('/') > 0;
        }
        if (member.endsWith("/*")) {
            String prefix = member.substring(0, member.length() - 2);
            if (!path.startsWith(prefix + "/")) {
                return false;
            }
            return path.indexOf('/', prefix.length() + 1) > 0;
        }
        if (member.endsWith("/**")) {
            String prefix = member.substring(0, member.length() - 3);
            return path.startsWith(prefix + "/") && path.indexOf('/', prefix.length() + 1) > 0;
        }
        return false;
    }

    /** 沿着文件父目录向上找嵌套的 Cargo.toml（停在根目录之前，不包含根清单本身） */
    private static boolean hasNestedCargoManifest(Path root, String normalizedPath) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path current = normalizedRoot.resolve(normalizedPath).normalize().getParent();
        while (current != null && current.startsWith(normalizedRoot) && !current.equals(normalizedRoot)) {
            if (Files.isRegularFile(current.resolve(MANIFEST_NAME))) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    /** 读取 Cargo.toml 开头最多 64KB 内容，读取失败返回空串 */
    private static String readManifestHead(Path manifest) {
        try (InputStream in = Files.newInputStream(manifest)) {
            return new String(in.readNBytes(MAX_MANIFEST_BYTES), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }

    /** 去掉 TOML 行内 # 注释并裁剪首尾空白 */
    private static String stripTomlComment(String line) {
        int hash = line.indexOf('#');
        return (hash >= 0 ? line.substring(0, hash) : line).strip();
    }

    /** 提取形如 key = value 的右值，键名不匹配返回 null */
    private static String extractKeyValue(String line, String key) {
        int eq = line.indexOf('=');
        if (eq < 0 || !key.equals(line.substring(0, eq).strip())) {
            return null;
        }
        return line.substring(eq + 1);
    }

    /** 从 TOML 数组片段里捞出所有单引号或双引号包着的字符串项 */
    private static void collectQuotedStrings(String line, Set<String> out) {
        int idx = 0;
        // 成对找引号，没找到闭合引号说明这一行不完整，直接结束
        while (idx < line.length()) {
            char ch = line.charAt(idx);
            if (ch != '"' && ch != '\'') {
                idx++;
                continue;
            }
            int end = line.indexOf(ch, idx + 1);
            if (end < 0) {
                return;
            }
            String value = line.substring(idx + 1, end).strip();
            if (!value.isEmpty()) {
                out.add(value);
            }
            idx = end + 1;
        }
    }

    /** 统一路径为不带前导 ./ 或 /、不带尾部 / 的正斜杠相对路径 */
    private static String normalizeRelPath(String raw) {
        if (raw == null) {
            return "";
        }
        // 统一斜杠方向，避免 Windows 反斜杠导致前缀匹配失效
        String normalized = raw.strip().replace('\\', '/');

        // 剥掉多余的开头 ./、/ 和末尾 /，让后续 startsWith 比较干净一致
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }
}
