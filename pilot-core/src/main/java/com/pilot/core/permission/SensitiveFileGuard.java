package com.pilot.core.permission;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 敏感凭据与密钥文件检测守卫，并支持工作区级 {@code .pilotignore}（兼容 {@code .cursorignore} / {@code .aiexclude}）。
 *
 * <p>内置硬敏感规则始终 fail-closed：无论 {@code .pilotignore} 中是否出现否定规则（{@code !...}），
 * {@code .env}、{@code *.pem}、{@code *.key}、{@code id_rsa}、{@code .ssh/}、{@code *credentials*} 等硬敏感路径均不可被放行。
 */
public final class SensitiveFileGuard {
    private static final Logger LOGGER = LoggerFactory.getLogger(SensitiveFileGuard.class);
    /** 按优先级从低到高加载，使 {@code .pilotignore} 可覆盖前两者的普通忽略规则（硬敏感规则永远不可被覆盖）。 */
    public static final List<String> IGNORE_FILE_NAMES = List.of(".aiexclude", ".cursorignore", ".pilotignore");
    private static final long MAX_IGNORE_FILE_BYTES = 256L * 1024L;

    private static final Set<String> SAFE_ENV_TEMPLATES =
        Set.of(".env.example", ".env.sample", ".env.template", ".env.dist");
    private static final Set<String> SENSITIVE_EXACT_NAMES = Set.of(".env", ".netrc", ".npmrc", ".pypirc",
        ".git-credentials", "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa", "authorized_keys");
    private static final Set<String> SENSITIVE_DIRECTORIES = Set.of(".ssh", ".aws", ".gnupg");
    private static final Set<String> SENSITIVE_EXTENSIONS =
        Set.of(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".kdbx");
    /** 普通源码与文档后缀不触发 credentials/secret 名称启发式，避免误伤 SecretScrubber.java 等业务源码。 */
    private static final Set<String> NON_SECRET_SOURCE_EXTENSIONS = Set.of(".java", ".kt", ".kts", ".groovy", ".scala",
        ".ts", ".tsx", ".mts", ".cts", ".js", ".jsx", ".mjs", ".cjs", ".py", ".go", ".rs", ".c", ".cc", ".cpp", ".h",
        ".hpp", ".cs", ".rb", ".php", ".swift", ".md", ".rst", ".adoc", ".html", ".htm", ".css", ".scss", ".less");

    public enum BlockReason {
        NONE, SENSITIVE_BUILTIN, WORKSPACE_IGNORE
    }

    public record Decision(boolean blocked, BlockReason reason, String source) {
        public static final Decision ALLOW = new Decision(false, BlockReason.NONE, "");

        static Decision sensitive() {
            return new Decision(true, BlockReason.SENSITIVE_BUILTIN, "SensitiveFileGuard");
        }

        static Decision ignored(String source) {
            return new Decision(true, BlockReason.WORKSPACE_IGNORE, source == null ? ".pilotignore" : source);
        }
    }

    private SensitiveFileGuard() {
    }

    public static boolean isSensitivePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        String normalized = normalizeRaw(rawPath);
        if (containsSensitiveDirectorySegment(normalized)) {
            return true;
        }
        int slash = normalized.lastIndexOf('/');
        String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        if (name.isEmpty() || SAFE_ENV_TEMPLATES.contains(name)) {
            return false;
        }
        if (SENSITIVE_EXACT_NAMES.contains(name) || name.startsWith(".env.")) {
            return true;
        }
        for (String ext : SENSITIVE_EXTENSIONS) {
            if (name.endsWith(ext)) {
                return true;
            }
        }
        if (isSourceOrDocExtension(name)) {
            return false;
        }
        return name.contains("credentials") || name.contains("secret");
    }

    /** 检查目录路径本身（或其祖先目录）是否命中内置敏感目录（如 {@code .ssh} / {@code .aws} / {@code .gnupg}）。 */
    public static boolean isSensitiveDirectory(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        String normalized = normalizeRaw(rawPath);
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty()) {
            return false;
        }
        for (String segment : normalized.split("/")) {
            if (SENSITIVE_DIRECTORIES.contains(segment)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsSensitiveDirectorySegment(String normalized) {
        for (String dir : SENSITIVE_DIRECTORIES) {
            if (normalized.contains("/" + dir + "/") || normalized.startsWith(dir + "/")) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeRaw(String rawPath) {
        return rawPath.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    private static boolean isSourceOrDocExtension(String lowerFileName) {
        for (String ext : NON_SECRET_SOURCE_EXTENSIONS) {
            if (lowerFileName.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    public static boolean containsSensitivePath(Collection<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return false;
        }
        for (String path : paths) {
            if (isSensitivePath(path)) {
                return true;
            }
        }
        return false;
    }

    /** 从工作区根目录加载 {@code .aiexclude}/{@code .cursorignore}/{@code .pilotignore} 规则并组合内置硬敏感守卫。 */
    public static WorkspaceGuard forWorkspace(Path workspaceRoot) {
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
            return WorkspaceGuard.BUILTIN_ONLY;
        }
        Path root = resolveRoot(workspaceRoot);
        List<IgnoreRule> rules = new ArrayList<>();
        for (String fileName : IGNORE_FILE_NAMES) {
            Path ignoreFile = root.resolve(fileName);
            if (!Files.isRegularFile(ignoreFile, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try {
                if (Files.size(ignoreFile) > MAX_IGNORE_FILE_BYTES) {
                    LOGGER.warn("忽略规则文件过大，已跳过：{}", ignoreFile);
                    continue;
                }
                String content = Files.readString(ignoreFile, StandardCharsets.UTF_8);
                for (String rawLine : content.lines().toList()) {
                    IgnoreRule parsed = parseIgnoreRule(rawLine, fileName);
                    if (parsed != null) {
                        rules.add(parsed);
                    }
                }
            } catch (IOException exception) {
                LOGGER.warn("读取工作区忽略规则文件失败：{}", ignoreFile, exception);
            }
        }
        return new WorkspaceGuard(root, List.copyOf(rules));
    }

    /** 快捷检查路径是否受内置敏感规则或工作区忽略规则拦截。 */
    public static boolean isBlocked(Path workspaceRoot, String rawPath) {
        return forWorkspace(workspaceRoot).isBlocked(rawPath);
    }

    /** 快捷检查文件是否受内置敏感规则或工作区忽略规则拦截。 */
    public static boolean isBlocked(Path workspaceRoot, Path target) {
        return forWorkspace(workspaceRoot).isFileBlocked(target);
    }

    private static Path resolveRoot(Path workspaceRoot) {
        Path normalized = workspaceRoot.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (IOException ignored) {
            return normalized;
        }
    }

    /** 组合内置硬敏感规则与工作区忽略规则的不可变守卫，供单次扫描或工具执行复用。 */
    public static final class WorkspaceGuard {
        private static final WorkspaceGuard BUILTIN_ONLY = new WorkspaceGuard(null, List.of());

        private final Path root;
        private final List<IgnoreRule> rules;

        private WorkspaceGuard(Path root, List<IgnoreRule> rules) {
            this.root = root;
            this.rules = rules;
        }

        public boolean hasIgnoreRules() {
            return !rules.isEmpty();
        }

        public boolean isBlocked(String rawPath) {
            return checkFile(rawPath, null).blocked();
        }

        public boolean isFileBlocked(Path candidate) {
            return checkFile(null, candidate).blocked();
        }

        public boolean isDirectoryBlocked(Path candidate) {
            return checkDirectory(null, candidate).blocked();
        }

        public Decision checkFile(Path candidate) {
            return checkFile(null, candidate);
        }

        public Decision checkFile(String rawPath, Path candidate) {
            return check(rawPath, candidate, false);
        }

        public Decision checkDirectory(Path candidate) {
            return checkDirectory(null, candidate);
        }

        public Decision checkDirectory(String rawPath, Path candidate) {
            return check(rawPath, candidate, true);
        }

        private Decision check(String rawPath, Path candidate, boolean directory) {
            if (hitsBuiltin(rawPath, candidate, directory)) {
                return Decision.sensitive();
            }
            if (rules.isEmpty()) {
                return Decision.ALLOW;
            }
            if (candidate != null) {
                Decision direct = matchRelative(relativeOf(candidate), directory);
                if (direct.blocked()) {
                    return direct;
                }
                Path real = resolveRealPath(candidate);
                if (real != null && !real.equals(candidate)) {
                    Decision realDecision = matchRelative(relativeOf(real), directory);
                    if (realDecision.blocked()) {
                        return realDecision;
                    }
                }
            }
            if (rawPath != null && !rawPath.isBlank()) {
                String rel = normalizeRelativeCandidate(rawPath);
                if (!rel.isEmpty()) {
                    return matchRelative(rel, directory);
                }
            }
            return Decision.ALLOW;
        }

        private boolean hitsBuiltin(String rawPath, Path candidate, boolean directory) {
            if (rawPath != null && !rawPath.isBlank()
                && (directory ? isSensitiveDirectory(rawPath) : isSensitivePath(rawPath))) {
                return true;
            }
            if (candidate == null) {
                return false;
            }
            if (directory ? isSensitiveDirectory(candidate.toString()) : isSensitivePath(candidate.toString())) {
                return true;
            }
            String rel = relativeOf(candidate);
            if (!rel.isEmpty() && (directory ? isSensitiveDirectory(rel) : isSensitivePath(rel))) {
                return true;
            }
            Path real = resolveRealPath(candidate);
            if (real != null && !real.equals(candidate)) {
                if (directory ? isSensitiveDirectory(real.toString()) : isSensitivePath(real.toString())) {
                    return true;
                }
                String realRel = relativeOf(real);
                return !realRel.isEmpty() && (directory ? isSensitiveDirectory(realRel) : isSensitivePath(realRel));
            }
            return false;
        }

        private String relativeOf(Path candidate) {
            if (root == null || candidate == null) {
                return "";
            }
            Path normalized = candidate.toAbsolutePath().normalize();
            if (!normalized.startsWith(root) || normalized.equals(root)) {
                return "";
            }
            return root.relativize(normalized).toString().replace('\\', '/');
        }

        private String normalizeRelativeCandidate(String rawPath) {
            String text = rawPath.strip().replace('\\', '/');
            if (root != null) {
                String rootStr = root.toString().replace('\\', '/');
                if (text.length() > rootStr.length() && text.regionMatches(true, 0, rootStr, 0, rootStr.length())
                    && text.charAt(rootStr.length()) == '/') {
                    text = text.substring(rootStr.length() + 1);
                }
            }
            while (text.startsWith("./")) {
                text = text.substring(2);
            }
            while (text.startsWith("/")) {
                text = text.substring(1);
            }
            while (text.endsWith("/")) {
                text = text.substring(0, text.length() - 1);
            }
            if (text.isEmpty() || ".".equals(text)) {
                return "";
            }
            Deque<String> segments = new ArrayDeque<>();
            for (String segment : text.split("/")) {
                if (segment.isEmpty() || ".".equals(segment)) {
                    continue;
                }
                if ("..".equals(segment)) {
                    if (!segments.isEmpty()) {
                        segments.removeLast();
                    }
                    continue;
                }
                segments.addLast(segment);
            }
            return String.join("/", segments);
        }

        private Decision matchRelative(String relativePath, boolean directory) {
            if (relativePath == null || relativePath.isEmpty()) {
                return Decision.ALLOW;
            }
            String[] segments = relativePath.split("/");
            // 祖先目录一旦被忽略规则排除，其内部文件/子目录同样不可访问（与 gitignore 语义一致）
            if (segments.length > 1) {
                StringBuilder prefix = new StringBuilder();
                for (int i = 0; i < segments.length - 1; i++) {
                    if (i > 0) {
                        prefix.append('/');
                    }
                    prefix.append(segments[i]);
                    Decision ancestorDecision = evaluateSingle(prefix.toString(), segments[i], true);
                    if (ancestorDecision.blocked()) {
                        return ancestorDecision;
                    }
                }
            }
            String basename = segments[segments.length - 1];
            return evaluateSingle(relativePath, basename, directory);
        }

        private Decision evaluateSingle(String relativePath, String basename, boolean directory) {
            boolean ignored = false;
            String matchedSource = "";
            for (IgnoreRule rule : rules) {
                if (rule.matches(relativePath, basename, directory)) {
                    if (rule.negated()) {
                        ignored = false;
                        matchedSource = "";
                    } else {
                        ignored = true;
                        matchedSource = rule.source();
                    }
                }
            }
            return ignored ? Decision.ignored(matchedSource) : Decision.ALLOW;
        }
    }

    private static Path resolveRealPath(Path candidate) {
        try {
            if (Files.exists(candidate)) {
                return candidate.toRealPath();
            }
            Path parent = candidate.getParent();
            Path leaf = candidate.getFileName();
            if (parent != null && leaf != null && Files.exists(parent)) {
                return parent.toRealPath().resolve(leaf).normalize();
            }
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
        return null;
    }

    private record IgnoreRule(boolean negated, boolean dirOnly, boolean anchored, Pattern pattern, String source) {
        boolean matches(String relativePath, String basename, boolean directory) {
            if (dirOnly && !directory) {
                return false;
            }
            if (anchored) {
                return pattern.matcher(relativePath).matches();
            }
            return pattern.matcher(basename).matches() || pattern.matcher(relativePath).matches();
        }
    }

    private static IgnoreRule parseIgnoreRule(String rawLine, String source) {
        if (rawLine == null) {
            return null;
        }
        String line = stripTrailingUnescapedSpaces(rawLine.stripLeading());
        if (line.isEmpty() || line.startsWith("#")) {
            return null;
        }
        boolean negated = false;
        if (line.startsWith("!")) {
            negated = true;
            line = line.substring(1).strip();
        } else if (line.startsWith("\\#") || line.startsWith("\\!")) {
            line = line.substring(1);
        }
        if (line.isEmpty()) {
            return null;
        }
        line = line.replace('\\', '/');
        while (line.startsWith("./")) {
            line = line.substring(2);
        }
        boolean dirOnly = line.endsWith("/");
        while (line.endsWith("/")) {
            line = line.substring(0, line.length() - 1);
        }
        if (line.isEmpty()) {
            return null;
        }
        boolean anchored = line.startsWith("/") || line.contains("/");
        while (line.startsWith("/")) {
            line = line.substring(1);
        }
        if (line.isEmpty()) {
            return null;
        }
        return new IgnoreRule(negated, dirOnly, anchored, compileIgnoreGlob(line), source);
    }

    private static String stripTrailingUnescapedSpaces(String text) {
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            if (end >= 2 && text.charAt(end - 2) == '\\') {
                return text.substring(0, end - 2) + text.charAt(end - 1);
            }
            end--;
        }
        return text.substring(0, end);
    }

    private static Pattern compileIgnoreGlob(String pattern) {
        StringBuilder regex = new StringBuilder("^");
        int len = pattern.length();
        for (int i = 0; i < len; i++) {
            char ch = pattern.charAt(i);
            if (ch == '*') {
                i = appendWildcard(pattern, i, regex);
            } else if (ch == '?') {
                regex.append("[^/]");
            } else if (ch == '[') {
                i = appendCharacterClass(pattern, i, regex);
            } else if ("\\.[]{}()+-^$|".indexOf(ch) >= 0) {
                regex.append('\\').append(ch);
            } else {
                regex.append(ch);
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static int appendWildcard(String pattern, int index, StringBuilder regex) {
        int next = index + 1;
        if (next >= pattern.length() || pattern.charAt(next) != '*') {
            regex.append("[^/]*");
            return index;
        }
        int afterDoubleStar = next + 1;
        if (afterDoubleStar < pattern.length() && pattern.charAt(afterDoubleStar) == '/') {
            regex.append("(?:.*/)?");
            return afterDoubleStar;
        }
        regex.append(".*");
        return next;
    }

    private static int appendCharacterClass(String pattern, int openIndex, StringBuilder regex) {
        int close = pattern.indexOf(']', openIndex + 1);
        if (close < 0) {
            regex.append("\\[");
            return openIndex;
        }
        String content = pattern.substring(openIndex + 1, close);
        regex.append('[');
        if (content.startsWith("!") || content.startsWith("^")) {
            regex.append('^');
            content = content.substring(1);
        }
        regex.append(content.replace("\\", "\\\\")).append(']');
        return close;
    }
}
