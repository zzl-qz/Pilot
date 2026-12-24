package com.pilot.core.permission;

import com.pilot.core.permission.WorkspaceIgnoreRules.Rule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 敏感凭据与密钥文件检测守卫，并组合工作区级 {@code .pilotignore}（兼容 {@code .cursorignore} / {@code .aiexclude}）
 * <p>
 * 内置硬敏感规则始终 fail-closed：无论忽略文件中是否出现否定规则（{@code !...}），
 * {@code .env}、{@code *.pem}、{@code *.key}、{@code id_rsa}、{@code .ssh/}、{@code *credentials*} 等路径均不可被放行。
 */
public final class SensitiveFileGuard {

    /** 按优先级从低到高加载，使 {@code .pilotignore} 可覆盖前两者的普通忽略规则（硬敏感规则永远不可被覆盖） */
    public static final List<String> IGNORE_FILE_NAMES = List.of(".aiexclude", ".cursorignore", ".pilotignore");

    private static final Set<String> SAFE_ENV_TEMPLATES = Set.of(
            ".env.example", ".env.sample", ".env.template", ".env.dist"); // 允许访问的环境变量模板文件名
    private static final Set<String> SENSITIVE_EXACT_NAMES = Set.of(
            ".env", ".netrc", ".npmrc", ".pypirc", ".git-credentials",
            "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa", "authorized_keys"); // 内置硬敏感精确文件名
    private static final Set<String> SENSITIVE_DIRECTORIES = Set.of(".ssh", ".aws", ".gnupg"); // 内置硬敏感目录名
    private static final Set<String> SENSITIVE_EXTENSIONS = Set.of(
            ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".kdbx"); // 内置硬敏感凭据与密钥后缀
    private static final Set<String> NON_SECRET_SOURCE_EXTENSIONS = Set.of(
            ".java", ".kt", ".kts", ".groovy", ".scala", ".ts", ".tsx", ".mts", ".cts",
            ".js", ".jsx", ".mjs", ".cjs", ".py", ".go", ".rs", ".c", ".cc", ".cpp", ".h", ".hpp",
            ".cs", ".rb", ".php", ".swift", ".md", ".rst", ".adoc", ".html", ".htm", ".css", ".scss", ".less"); // 不触发名称启发式的普通源码与文档后缀

    /**
     * 文件或目录拦截原因分类
     */
    public enum BlockReason {
        NONE, SENSITIVE_BUILTIN, WORKSPACE_IGNORE
    }

    /**
     * 敏感文件守卫判定结果
     */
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

    /**
     * 判断文件路径是否命中内置硬敏感凭据或密钥规则
     */
    public static boolean isSensitivePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }

        // 先查目录段，只要路径穿过 .ssh / .aws / .gnupg 就直接拦
        String normalized = normalizeRaw(rawPath);
        if (containsSensitiveDirectorySegment(normalized)) {
            return true;
        }

        // 放行 .env.example 这类公开模板文件，拦截真正的 .env.* 和已知敏感文件名
        int slash = normalized.lastIndexOf('/');
        String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        if (name.isEmpty() || SAFE_ENV_TEMPLATES.contains(name)) {
            return false;
        }
        if (SENSITIVE_EXACT_NAMES.contains(name) || name.startsWith(".env.")) {
            return true;
        }

        // 命中私钥/证书后缀直接拦；普通源码/文档文件不做关键字启发式，避免误杀 SecretScrubber.java 之类源码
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

    /**
     * 检查目录路径本身或其祖先目录是否命中内置敏感目录（如 {@code .ssh} / {@code .aws} / {@code .gnupg}）
     */
    public static boolean isSensitiveDirectory(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }

        // 统一正斜杠并去掉末尾多余斜杠，再逐段比对内置敏感目录名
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

    /**
     * 判断路径集合中是否存在任意命中内置硬敏感规则的路径
     */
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

    /**
     * 从工作区根目录加载忽略规则文件并与内置硬敏感守卫组合
     */
    public static WorkspaceGuard forWorkspace(Path workspaceRoot) {
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
            return WorkspaceGuard.BUILTIN_ONLY;
        }
        Path root = resolveRoot(workspaceRoot);
        List<Rule> rules = WorkspaceIgnoreRules.load(root);
        return new WorkspaceGuard(root, rules);
    }

    /**
     * 快捷检查路径文本是否受内置敏感规则或工作区忽略规则拦截
     */
    public static boolean isBlocked(Path workspaceRoot, String rawPath) {
        return forWorkspace(workspaceRoot).isBlocked(rawPath);
    }

    /**
     * 快捷检查文件对象是否受内置敏感规则或工作区忽略规则拦截
     */
    public static boolean isBlocked(Path workspaceRoot, Path target) {
        return forWorkspace(workspaceRoot).isFileBlocked(target);
    }

    /**
     * 组合内置硬敏感规则与工作区忽略规则的不可变守卫，供单次扫描或工具执行复用
     */
    public static class WorkspaceGuard {

        private static final WorkspaceGuard BUILTIN_ONLY = new WorkspaceGuard(null, List.of()); // 仅启用内置硬敏感规则的兜底守卫

        private final Path root; // 规范化后的工作区真实根目录
        private final List<Rule> rules; // 已编译的工作区忽略规则列表

        private WorkspaceGuard(Path root, List<Rule> rules) {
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

        /**
         * 统一入口：先跑硬敏感规则，再按候选路径和真实路径跑忽略规则，最后拿原始相对文本兜底
         */
        private Decision check(String rawPath, Path candidate, boolean directory) {
            // 1. 内置硬敏感规则永远优先且不可被忽略文件否定规则覆盖
            if (hitsBuiltin(rawPath, candidate, directory)) return Decision.sensitive();
            if (rules.isEmpty()) return Decision.ALLOW;

            // 2. 同时校验候选路径与符号链接解析后的真实路径，防止链接绕过
            Decision candidateDecision = checkCandidatePath(candidate, directory);
            if (candidateDecision.blocked()) return candidateDecision;

            // 3. 兜底按调用方提供的相对路径文本匹配
            if (rawPath == null || rawPath.isBlank()) return Decision.ALLOW;
            String rel = WorkspaceIgnoreRules.normalizeRelativeCandidate(root, rawPath);
            return rel.isEmpty() ? Decision.ALLOW : WorkspaceIgnoreRules.matchRelative(rules, rel, directory);
        }

        /**
         * 同时校验路径本身和符号链接解析后的真实路径，堵住建个软链绕过 .pilotignore 的漏洞
         */
        private Decision checkCandidatePath(Path candidate, boolean directory) {
            if (candidate == null) return Decision.ALLOW;
            Decision direct = WorkspaceIgnoreRules.matchRelative(rules, relativeOf(candidate), directory);
            if (direct.blocked()) return direct;
            Path real = resolveRealPath(candidate);
            if (real == null || real.equals(candidate)) return Decision.ALLOW;
            return WorkspaceIgnoreRules.matchRelative(rules, relativeOf(real), directory);
        }

        /**
         * 从原始路径、绝对路径、相对路径、软链真实路径四个视角轮番过内置敏感规则，任一命中即拦
         */
        private boolean hitsBuiltin(String rawPath, Path candidate, boolean directory) {
            if (rawPath != null && !rawPath.isBlank() && matchesBuiltin(rawPath, directory)) return true;
            if (candidate == null) return false;
            if (matchesBuiltin(candidate.toString(), directory)) return true;
            String rel = relativeOf(candidate);
            if (!rel.isEmpty() && matchesBuiltin(rel, directory)) return true;
            Path real = resolveRealPath(candidate);
            if (real == null || real.equals(candidate)) return false;
            if (matchesBuiltin(real.toString(), directory)) return true;
            String realRel = relativeOf(real);
            return !realRel.isEmpty() && matchesBuiltin(realRel, directory);
        }

        /**
         * 把工作区内的绝对路径转成正斜杠相对路径；不在工作区下或就是根目录本身时返回空串
         */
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
    }

    private static boolean matchesBuiltin(String path, boolean directory) {
        return directory ? isSensitiveDirectory(path) : isSensitivePath(path);
    }

    /**
     * 判断路径中间或开头是否经过 .ssh / .aws / .gnupg 这类敏感目录
     */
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

    /**
     * 判断文件名后缀是不是普通代码或文档（用来豁免 *secret* / *credentials* 的文件名启发式）
     */
    private static boolean isSourceOrDocExtension(String lowerFileName) {
        for (String ext : NON_SECRET_SOURCE_EXTENSIONS) {
            if (lowerFileName.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 尽量解析工作区根目录的真实路径（消掉 macOS /var -> /private/var 这类软链差异）
     */
    private static Path resolveRoot(Path workspaceRoot) {
        Path normalized = workspaceRoot.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (IOException ignored) {
            // 根目录真实路径解析失败时回落为规范化绝对路径
            return normalized;
        }
    }

    /**
     * 尽量还原目标文件的真实路径；文件还没创建时则解析父目录真实路径再拼回文件名
     */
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
            // 符号链接或悬空路径无法解析真实路径时跳过真实路径补充检查
            return null;
        }
        return null;
    }
}
