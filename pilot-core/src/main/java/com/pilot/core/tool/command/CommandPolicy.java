package com.pilot.core.tool.command;

import com.pilot.core.workspace.PathValidator;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 单条命令段的静态安全策略门面：统一调度禁止红线、二次确认、参数与工作区边界、
 * 只读分类、命令包装器剥离与 Shell 静态分析
 */
final class CommandPolicy {

    /** 只读查看类工具：不改文件，支持端口与进程状态观察 */
    static final Set<String> INSPECTION = Set.of(
            "ls", "cat", "head", "tail", "wc", "rg", "grep", "find", "tree", "pwd", "stat", "file", "du", "diff",
            "sort", "uniq", "which", "where", "echo", "printenv", "jq", "ps", "dirname", "basename", "cut", "tr",
            "uname", "nproc", "realpath", "md5sum", "shasum", "sha256sum", "netstat", "lsof", "ss", "tasklist");
    /** 会写文件的基础工具：路径同样限定在工作区内，变更由前后快照追踪 */
    static final Set<String> FILE_MUTATORS = Set.of("mkdir", "touch", "cp", "mv");
    /** 构建、测试、运行时、移动/云原生/数据库调试与本机服务探测工具 */
    static final Set<String> DEVELOPMENT = Set.of(
            "mvn", "mvnw", "gradle", "gradlew", "sbt", "bazel", "git", "gh", "java", "javac", "ktlint", "node",
            "npm", "npx", "pnpm", "yarn", "bun", "deno", "tsc", "biome", "eslint", "vitest", "playwright", "turbo",
            "nx", "python", "python3", "pip", "pip3", "uv", "poetry", "pytest", "ruff", "mypy", "ruby", "bundle",
            "php", "composer", "dotnet", "go", "cargo", "rustc", "make", "cmake", "ctest", "meson", "ninja", "just",
            "gcc", "g++", "clang", "clang++", "swift", "swiftc", "xcodebuild", "xcrun", "flutter", "dart", "adb",
            "docker", "kubectl", "helm", "terraform", "sqlite3", "psql", "mysql", "redis-cli", "grpcurl", "protoc",
            "buf", "openssl", "fd", "curl");
    static final Set<String> GIT_READONLY = Set.of(
            "status", "diff", "log", "show", "branch", "rev-parse", "ls-files", "describe", "blame", "remote",
            "shortlog", "ls-tree", "cat-file", "rev-list", "grep", "merge-base", "show-ref", "for-each-ref",
            "name-rev", "check-ignore", "symbolic-ref", "count-objects", "diff-tree", "diff-index");
    static final Set<String> GIT_WRITE = Set.of("add", "commit");
    static final Set<String> GIT_MUTATING = Set.of(
            "push", "reset", "clean", "checkout", "switch", "restore", "rebase", "merge", "pull", "fetch", "stash",
            "tag", "cherry-pick", "revert");
    static final Set<String> INSPECTION_FLAGS = Set.of(
            "-v", "-V", "--version", "-version", "version", "-h", "--help", "help");
    /** 需要强制做工作区路径边界检查的工具 */
    static final Set<String> PATH_CHECKED = Set.of(
            "ls", "cat", "head", "tail", "wc", "rg", "grep", "find", "tree", "stat", "file", "du", "diff", "sort",
            "uniq", "jq", "mkdir", "touch", "cp", "mv");
    static final int MAX_STATIC_EXPANDED = 32; // 静态变量笛卡尔展开结果上限

    private static final Set<String> BLOCKED_PREFIX_ENV = Set.of(
            "PATH", "PATHEXT", "IFS", "BASH_ENV", "ENV", "ZDOTDIR", "PROMPT_COMMAND", "SHELLOPTS", "BASHOPTS",
            "PS4", "LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT");
    private static final Set<String> ELEVATION_TOOLS = Set.of("sudo", "su", "doas", "pkexec", "runas", "gsudo");
    private static final List<String> WINDOWS_EXEC_SUFFIXES = List.of(".exe", ".cmd", ".bat");

    /** 命令段开头的 NAME=value 环境变量前缀提取结果 */
    record Prefix(Map<String, String> env, List<String> tokens, String error) {
        static Prefix error(String message) {
            return new Prefix(Map.of(), List.of(), message);
        }
    }

    /** 命令包装器剥离结果（处理 env/nohup/nice/timeout/command/builtin/xargs/time/stdbuf/exec） */
    record Unwrapped(List<String> tokens, String error, boolean viaXargs, List<String> chdirs,
                     List<String> xargsArgFiles) {
        Unwrapped(List<String> tokens, String error) {
            this(tokens, error, false, List.of(), List.of());
        }

        static Unwrapped error(String message) {
            return new Unwrapped(List.of(), message, false, List.of(), List.of());
        }
    }

    /** env -C/--chdir 目录链解析结果 */
    record ChdirResolution(Path workdir, String error) {
    }

    private CommandPolicy() {
    }

    /**
     * 提取可执行文件末级名称并归一化小写、去除 Windows 可执行扩展名
     */
    static String leaf(String executable) {
        String name = executable.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < name.length()) {
            name = name.substring(slash + 1);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        for (String suffix : WINDOWS_EXEC_SUFFIXES) {
            if (lower.endsWith(suffix) && lower.length() > suffix.length()) {
                return lower.substring(0, lower.length() - suffix.length());
            }
        }
        return lower;
    }

    static boolean isBlockedPrefixEnv(String name) {
        return name != null && unsafeEnv(name.strip()) != null;
    }

    // 检查环境变量名是否命中禁止覆盖的高危列表（动态库注入、shell 钩子、Pilot 内部配置等）
    static String unsafeEnv(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (BLOCKED_PREFIX_ENV.contains(upper) || upper.startsWith("DYLD_") || upper.startsWith("LD_")
                || upper.startsWith("BASH_FUNC_") || upper.startsWith("PILOT_")) {
            return "禁止通过命令前缀覆盖或设置 " + name;
        }
        return null;
    }

    /**
     * 解析命令段开头的环境变量前缀，拦截危险环境变量覆盖
     */
    static Prefix prefix(List<String> tokens) {
        Map<String, String> env = new LinkedHashMap<>();
        int index = 0;

        // 从头扫描连续的 NAME=value 赋值，遇到首个非合法变量赋值就停下作为真正的命令入口
        while (index < tokens.size()) {
            String token = tokens.get(index);
            int split = token.indexOf('=');
            if (split <= 0) {
                break;
            }
            String name = token.substring(0, split);
            if (!name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                break;
            }
            String problem = unsafeEnv(name);
            if (problem != null) {
                return Prefix.error(problem);
            }
            env.put(name, token.substring(split + 1));
            index++;
        }

        // 没有前缀原样返回；只有变量赋值后面没跟命令则直接报错
        if (index == 0) {
            return new Prefix(Map.of(), tokens, null);
        }
        if (index == tokens.size()) {
            return Prefix.error("环境变量前缀后面缺少命令");
        }
        return new Prefix(Map.copyOf(env), List.copyOf(tokens.subList(index, tokens.size())), null);
    }

    static String forbidden(List<String> tokens) {
        return CommandPolicyPackageRules.forbidden(tokens);
    }

    static String hostInstallEscalationReason(List<String> tokens) {
        return CommandPolicyPackageRules.hostInstallEscalationReason(tokens);
    }

    static boolean confirms(List<String> tokens) {
        return confirmReason(tokens) != null;
    }

    static String confirmReason(List<String> tokens) {
        return confirmReason(tokens, null);
    }

    /**
     * 返回不可绕过二次确认的原因；普通命令返回 null
     */
    static String confirmReason(List<String> tokens, String stdinText) {
        String publish = CommandPolicyPackageRules.publishReason(tokens);
        if (publish != null) {
            return publish;
        }
        String hostInstall = CommandPolicyPackageRules.hostInstallEscalationReason(tokens);
        if (hostInstall != null) {
            return hostInstall;
        }
        return CommandRiskGuard.confirmReason(tokens, stdinText);
    }

    static String arguments(List<String> tokens, Path workdir, PathValidator paths) {
        return CommandPolicyArgumentValidator.arguments(tokens, workdir, paths);
    }

    static boolean containsGlob(String value) {
        return CommandPolicyPathScanner.containsGlob(value);
    }

    static boolean hasParentTraversalSegment(String value) {
        return CommandPolicyPathScanner.hasParentTraversalSegment(value);
    }

    static String globLiteralDirectoryPrefix(String value) {
        return CommandPolicyPathScanner.globLiteralDirectoryPrefix(value);
    }

    static boolean isSafeReadOnlyGitConfig(String entry) {
        return CommandPolicyReadOnlyRules.isSafeReadOnlyGitConfig(entry);
    }

    static boolean readOnly(List<String> tokens) {
        return CommandPolicyReadOnlyRules.readOnly(tokens);
    }

    static boolean isSafeInspectionFlagCall(String rawExecutable, String executable, String flag) {
        return CommandPolicyReadOnlyRules.isSafeInspectionFlagCall(rawExecutable, executable, flag);
    }

    static String curl(List<String> tokens) {
        return CurlCommandPolicy.validate(tokens);
    }

    static String curl(List<String> tokens, Path workdir, PathValidator paths) {
        return CurlCommandPolicy.validate(tokens, workdir, paths);
    }

    static Unwrapped unwrapWrappers(List<String> tokens) {
        return CommandPolicyWrapperAnalyzer.unwrapWrappers(tokens);
    }

    static ChdirResolution resolveEnvChdirs(List<String> chdirs, Path baseWorkdir, PathValidator paths,
                                            Map<String, List<String>> bindings) {
        return CommandPolicyWrapperAnalyzer.resolveEnvChdirs(chdirs, baseWorkdir, paths, bindings);
    }

    static String checkXargs(Unwrapped unwrapped, Path workdir, PathValidator paths,
                             List<List<String>> priorPipelineCommands) {
        return CommandPolicyWrapperAnalyzer.checkXargs(unwrapped, workdir, paths, priorPipelineCommands);
    }

    static boolean isSafePathUpdate(String rawValue, Path workdir, PathValidator paths) {
        return CommandPolicyPathExprRules.isSafePathUpdate(rawValue, workdir, paths);
    }

    static int extractCdTargetIndex(List<String> argv) {
        return CommandPolicyPathExprRules.extractCdTargetIndex(argv);
    }

    static boolean[] nonPathExpressionMask(String leaf, List<String> tokens) {
        return CommandPolicyPathExprRules.nonPathExpressionMask(leaf, tokens);
    }

    static CommandPolicyShellAnalyzer.InlineRuntimeMatch extractInlineRuntimeScript(List<String> tokens) {
        return CommandPolicyShellAnalyzer.extractInlineRuntimeScript(tokens);
    }

    static CommandPolicyShellAnalyzer.InlineShellExtract extractInlineShellScript(List<String> tokens) {
        return CommandPolicyShellAnalyzer.extractInlineShellScript(tokens);
    }

    static String decodePowerShellEncodedCommand(String encoded) {
        return CommandPolicyShellAnalyzer.decodePowerShellEncodedCommand(encoded);
    }

    static List<String> expandStaticVars(String raw, Map<String, List<String>> bindings) {
        return CommandPolicyShellAnalyzer.expandStaticVars(raw, bindings);
    }

    static boolean hasDynamicSyntax(String value) {
        return CommandPolicyShellAnalyzer.hasDynamicSyntax(value);
    }

    /**
     * 硬红线拒绝：提权、内联高危脚本与越界/根目录删除
     */
    static String blocked(List<String> tokens, Path workdir, PathValidator paths) {
        return blocked(tokens, workdir, paths, null);
    }

    // 依次检查四条不可绕过的硬红线：提权工具、高危内联 shell、高危内联脚本和越界删除
    static String blocked(List<String> tokens, Path workdir, PathValidator paths, String stdinText) {
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        String executable = leaf(tokens.getFirst());
        if (ELEVATION_TOOLS.contains(executable)) {
            return "禁止提权，请在工作区内直接运行命令";
        }

        // 先查嵌套 shell（sh -c / powershell -ec）和脚本运行时（python -c / node -e），最后查删除类命令
        String shellBlocked = CommandRiskGuard.blockedShellInline(tokens, stdinText);
        if (shellBlocked != null) {
            return shellBlocked;
        }
        String scriptBlocked = CommandRiskGuard.blockedScriptInline(tokens, stdinText);
        if (scriptBlocked != null) {
            return scriptBlocked;
        }
        return CommandRiskGuard.blockedDelete(tokens, workdir, paths);
    }
}
