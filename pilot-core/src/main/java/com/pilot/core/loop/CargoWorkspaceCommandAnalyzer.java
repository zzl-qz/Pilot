package com.pilot.core.loop;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.quality.VerificationCheck;

/**
 * Cargo 测试命令作用域解析工具：切分命令链与环境变量前缀，判断已通过测试是局部 crate 还是全仓/根集成回归。
 */
final class CargoWorkspaceCommandAnalyzer {

    private static final String MANIFEST_NAME = "Cargo.toml";
    private static final Set<String> ENV_WRAPPERS = Set.of("env", "cross-env");
    private static final Set<String> CARGO_GLOBAL_VALUE_FLAGS = Set.of("--color", "-z", "--config", "-c");
    private static final Set<String> CARGO_SKIP_TEST_FLAGS = Set.of("--no-run", "--list");

    private enum CargoTestScope {
        NONE, SCOPED, WORKSPACE_OR_ROOT
    }

    private CargoWorkspaceCommandAnalyzer() {
    }

    static boolean onlyRanScopedCrateTests(Path workspaceRoot, List<String> passingTestChecks) {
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
}
