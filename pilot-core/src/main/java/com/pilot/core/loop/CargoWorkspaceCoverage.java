package com.pilot.core.loop;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import com.pilot.core.quality.VerificationCheck;

/**
 * 校验 Cargo Workspace 在修改成员 crate 源码后，是否仅运行了局部 {@code -p/--package} 测试而遗漏全仓或根 {@code tests/} 集成回归。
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
    private static final Set<String> ENV_WRAPPERS = Set.of("env", "cross-env");
    private static final Set<String> CARGO_GLOBAL_VALUE_FLAGS = Set.of("--color", "-z", "--config", "-c");
    private static final Set<String> CARGO_SKIP_TEST_FLAGS = Set.of("--no-run", "--list");

    private record WorkspaceLayout(boolean workspace, boolean hasRootPackage, boolean hasRootTests,
        List<String> members) {
    }

    private enum CargoTestScope {
        NONE, SCOPED, WORKSPACE_OR_ROOT
    }

    private CargoWorkspaceCoverage() {
    }

    /**
     * 判断当前工作区是否命中“Cargo Workspace 成员 crate 改动后仅运行了局部 crate 测试”的覆盖缺口。
     */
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
        return onlyRanScopedCrateTests(workspaceRoot, passingTestChecks);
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
        if (!layout.workspace()) {
            return false;
        }
        if (layout.hasRootTests()) {
            return true;
        }
        int crateCount = layout.hasRootPackage() ? 1 : 0;
        for (String rawMember : layout.members()) {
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
        if (!layout.members().isEmpty()) {
            for (String rawMember : layout.members()) {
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

    private static boolean onlyRanScopedCrateTests(Path workspaceRoot, List<String> passingTestChecks) {
        boolean sawScoped = false;
        boolean sawWorkspaceOrRoot = false;
        Path normalizedRoot = workspaceRoot.toAbsolutePath().normalize();
        for (String entry : passingTestChecks) {
            String command = VerificationCheck.commandKey(entry);
            if (command.isBlank()) {
                continue;
            }
            Path cwd = normalizedRoot;
            for (String segment : splitAndSegments(command)) {
                List<String> tokens = stripEnvPrefix(tokenize(segment));
                if (tokens.isEmpty()) {
                    continue;
                }
                String executable = bareExecutable(tokens.getFirst());
                if ("cd".equals(executable)) {
                    cwd = resolveCdTarget(cwd, tokens);
                    continue;
                }
                if (!"cargo".equals(executable)) {
                    continue;
                }
                CargoTestScope scope = classifyCargoTestSegment(normalizedRoot, cwd, tokens);
                if (scope == CargoTestScope.WORKSPACE_OR_ROOT) {
                    sawWorkspaceOrRoot = true;
                } else if (scope == CargoTestScope.SCOPED) {
                    sawScoped = true;
                }
            }
        }
        return sawScoped && !sawWorkspaceOrRoot;
    }

    private static CargoTestScope classifyCargoTestSegment(Path root, Path cwd, List<String> tokens) {
        int argsStart = findCargoTestArgsStart(tokens);
        if (argsStart < 0) {
            return CargoTestScope.NONE;
        }
        boolean workspaceWide = false;
        boolean scopedPackage = false;
        boolean memberManifest = false;
        for (int i = argsStart; i < tokens.size(); i++) {
            String arg = tokens.get(i);
            if ("--".equals(arg)) {
                break;
            }
            String lower = arg.toLowerCase(Locale.ROOT);
            if (CARGO_SKIP_TEST_FLAGS.contains(lower)) {
                return CargoTestScope.NONE;
            }
            if ("--workspace".equals(lower) || "--all".equals(lower)) {
                workspaceWide = true;
            } else if ("-p".equals(lower) || "--package".equals(lower)) {
                scopedPackage = true;
                i++;
            } else if (isInlinePackageFlag(lower)) {
                scopedPackage = true;
            } else if ("--manifest-path".equals(lower) && i + 1 < tokens.size()) {
                memberManifest |= isNonRootManifest(root, cwd, tokens.get(++i));
            } else if (lower.startsWith("--manifest-path=")) {
                memberManifest |= isNonRootManifest(root, cwd, arg.substring("--manifest-path=".length()));
            }
        }
        if (workspaceWide) {
            return CargoTestScope.WORKSPACE_OR_ROOT;
        }
        return (scopedPackage || memberManifest || !cwd.equals(root)) ? CargoTestScope.SCOPED
            : CargoTestScope.WORKSPACE_OR_ROOT;
    }

    private static int findCargoTestArgsStart(List<String> tokens) {
        int subIndex = findCargoSubcommandIndex(tokens);
        if (subIndex < 0) {
            return -1;
        }
        String sub = tokens.get(subIndex).toLowerCase(Locale.ROOT);
        if ("test".equals(sub)) {
            return subIndex + 1;
        }
        if ("nextest".equals(sub) && subIndex + 1 < tokens.size() && "run".equalsIgnoreCase(tokens.get(subIndex + 1))) {
            return subIndex + 2;
        }
        return -1;
    }

    private static boolean isInlinePackageFlag(String lower) {
        return lower.startsWith("--package=") || lower.startsWith("-p=")
            || (lower.startsWith("-p") && lower.length() > 2 && !lower.startsWith("--"));
    }

    private static int findCargoSubcommandIndex(List<String> tokens) {
        int i = 1;
        if (i < tokens.size() && tokens.get(i).startsWith("+")) {
            i++;
        }
        while (i < tokens.size() && tokens.get(i).startsWith("-")) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            if (CARGO_GLOBAL_VALUE_FLAGS.contains(lower) && i + 1 < tokens.size()) {
                i += 2;
            } else {
                i++;
            }
        }
        return i < tokens.size() ? i : -1;
    }

    private static boolean isNonRootManifest(Path root, Path cwd, String rawManifest) {
        String normalized = rawManifest.strip().replace('\\', '/');
        if (normalized.isEmpty()) {
            return false;
        }
        try {
            Path resolved = cwd.resolve(normalized).normalize();
            return !resolved.equals(root.resolve(MANIFEST_NAME));
        } catch (RuntimeException ignored) {
            return !MANIFEST_NAME.equalsIgnoreCase(normalized) && !("./" + MANIFEST_NAME).equalsIgnoreCase(normalized);
        }
    }

    private static Path resolveCdTarget(Path cwd, List<String> tokens) {
        if (tokens.size() < 2) {
            return cwd;
        }
        String raw = tokens.get(1).replace('\\', '/');
        try {
            return cwd.resolve(raw).normalize();
        } catch (RuntimeException ignored) {
            return cwd;
        }
    }

    private static List<String> splitAndSegments(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (quote != 0) {
                current.append(ch);
                if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                current.append(ch);
            } else if (ch == '&' && i + 1 < command.length() && command.charAt(i + 1) == '&') {
                segments.add(current.toString().strip());
                current.setLength(0);
                i++;
            } else {
                current.append(ch);
            }
        }
        if (!current.isEmpty()) {
            segments.add(current.toString().strip());
        }
        return segments;
    }

    private static List<String> tokenize(String segment) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean inToken = false;
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
                inToken = true;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                inToken = true;
            } else if (Character.isWhitespace(ch)) {
                if (inToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    inToken = false;
                }
            } else {
                current.append(ch);
                inToken = true;
            }
        }
        if (inToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static List<String> stripEnvPrefix(List<String> tokens) {
        int i = 0;
        if (i < tokens.size() && ENV_WRAPPERS.contains(bareExecutable(tokens.get(i)))) {
            i++;
        }
        while (i < tokens.size() && isEnvAssignment(tokens.get(i))) {
            i++;
        }
        return tokens.subList(i, tokens.size());
    }

    private static boolean isEnvAssignment(String token) {
        int eq = token.indexOf('=');
        if (eq <= 0) {
            return false;
        }
        for (int i = 0; i < eq; i++) {
            char ch = token.charAt(i);
            boolean valid =
                (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_' || (i > 0 && ch >= '0' && ch <= '9');
            if (!valid) {
                return false;
            }
        }
        return true;
    }

    private static String bareExecutable(String raw) {
        String normalized = raw.replace('\\', '/').toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        String leaf = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        return leaf.endsWith(".exe") ? leaf.substring(0, leaf.length() - 4) : leaf;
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
