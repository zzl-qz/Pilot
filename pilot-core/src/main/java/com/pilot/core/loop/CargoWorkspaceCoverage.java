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

    private static final String MANIFEST_NAME = "Cargo.toml";
    private static final String ROOT_TESTS_DIR = "tests";
    private static final String WORKSPACE_HEADER = "[workspace]";
    private static final String WORKSPACE_SUBTABLE = "[workspace.";
    private static final String PACKAGE_HEADER = "[package]";
    private static final String RUST_SUFFIX = ".rs";
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final Set<String> ROOT_NON_MEMBER_DIRS = Set.of("tests", "src", "benches", "examples", "target");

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

    private static WorkspaceLayout detectWorkspace(Path root) {
        Path manifest = root.resolve(MANIFEST_NAME);
        if (!Files.isRegularFile(manifest)) {
            return null;
        }
        String content = readManifestHead(manifest);
        if (content.isEmpty()) {
            return null;
        }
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
            if (!inWorkspaceTable) {
                continue;
            }
            if (!readingMembers) {
                String rhs = extractKeyValue(line, "members");
                if (rhs == null) {
                    continue;
                }
                readingMembers = true;
                collectQuotedStrings(rhs, members);
                if (rhs.indexOf(']') >= 0) {
                    readingMembers = false;
                }
                continue;
            }
            collectQuotedStrings(line, members);
            if (line.indexOf(']') >= 0) {
                readingMembers = false;
            }
        }
        boolean hasRootTests = Files.isDirectory(root.resolve(ROOT_TESTS_DIR));
        return new WorkspaceLayout(workspace, hasPackage, hasRootTests, List.copyOf(members));
    }

    private static boolean qualifiesForCrossCrateCheck(Path root, WorkspaceLayout layout) {
        if (!layout.isWorkspace()) {
            return false;
        }
        if (layout.isHasRootTests()) {
            return true;
        }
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

    private static int countMatchingMemberCrates(Path root, String memberPattern) {
        if (!memberPattern.contains("*")) {
            return 1;
        }
        if (memberPattern.endsWith("/*")) {
            String prefix = memberPattern.substring(0, memberPattern.length() - 2);
            Path base = prefix.isEmpty() ? root : root.resolve(prefix);
            if (!Files.isDirectory(base)) {
                return 0;
            }
            try (Stream<Path> children = Files.list(base)) {
                return (int)children.filter(Files::isDirectory)
                    .filter(dir -> !dir.getFileName().toString().startsWith("."))
                    .filter(dir -> !"target".equals(dir.getFileName().toString())).limit(2).count();
            } catch (IOException ignored) {
                return 0;
            }
        }
        return 1;
    }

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

    private static boolean isMemberCrateRustSource(Path root, WorkspaceLayout layout, String path) {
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
        if (!layout.getMembers().isEmpty()) {
            for (String rawMember : layout.getMembers()) {
                if (matchesMemberPattern(path, normalizeRelPath(rawMember))) {
                    return true;
                }
            }
            return false;
        }
        return hasNestedCargoManifest(root, path) || path.toLowerCase(Locale.ROOT).contains("/src/");
    }

    private static boolean matchesMemberPattern(String path, String member) {
        if (member.isEmpty() || ".".equals(member)) {
            return false;
        }
        if (!member.contains("*")) {
            return path.startsWith(member + "/");
        }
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

    private static String readManifestHead(Path manifest) {
        try (InputStream in = Files.newInputStream(manifest)) {
            return new String(in.readNBytes(MAX_MANIFEST_BYTES), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }

    private static String stripTomlComment(String line) {
        int hash = line.indexOf('#');
        return (hash >= 0 ? line.substring(0, hash) : line).strip();
    }

    private static String extractKeyValue(String line, String key) {
        int eq = line.indexOf('=');
        if (eq < 0 || !key.equals(line.substring(0, eq).strip())) {
            return null;
        }
        return line.substring(eq + 1);
    }

    private static void collectQuotedStrings(String line, Set<String> out) {
        int idx = 0;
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

    private static String normalizeRelPath(String raw) {
        if (raw == null) {
            return "";
        }
        String normalized = raw.strip().replace('\\', '/');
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
