package com.pilot.core.tool.command;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.workspace.PathValidator;

/**
 * 单条命令（一个命令段）的静态判定：能不能跑、是不是只读、会不会写文件。
 *
 * <p>判定只看分词后的参数，不执行任何东西。三档结果：
 * <ul>
 *   <li>拒绝：返回错误文本（提权、越界删除、危险参数、路径越界）；</li>
 *   <li>只读：权限层在任何模式下都放行，且不需要文件变更追踪；</li>
 *   <li>其余：按权限档位审批。</li>
 * </ul>
 * 文件类工具（ls/cat/rg/mkdir…）的路径参数必须落在工作区内，因为它们不经过 {@code PathValidator}。
 */
final class CommandPolicy {
    /** 只读的查看类工具：不改任何文件。 */
    static final Set<String> INSPECTION = Set.of("ls", "cat", "head", "tail", "wc", "rg", "grep", "find", "tree", "pwd",
        "stat", "file", "du", "diff", "sort", "uniq", "which", "where", "echo", "printenv", "jq", "ps", "dirname",
        "basename", "cut", "tr", "uname", "nproc", "realpath", "md5sum", "shasum", "sha256sum",
        // 端口/进程观察：用于发现端口占用、确认自己启动的后台任务，不负责杀进程。
        "netstat", "lsof", "ss", "tasklist");
    /** 会写文件的基础工具：变更由命令前后快照追踪，路径同样限定在工作区内。 */
    static final Set<String> FILE_MUTATORS = Set.of("mkdir", "touch", "cp", "mv");
    /** 构建、测试、运行时、移动/云原生/数据库调试与本机服务探测。 */
    static final Set<String> DEVELOPMENT = Set.of("mvn", "mvnw", "gradle", "gradlew", "sbt", "bazel", "git", "gh",
        "java", "javac", "ktlint", "node", "npm", "npx", "pnpm", "yarn", "bun", "deno", "tsc", "biome", "eslint",
        "vitest", "playwright", "turbo", "nx", "python", "python3", "pip", "pip3", "uv", "poetry", "pytest", "ruff",
        "mypy", "ruby", "bundle", "php", "composer", "dotnet", "go", "cargo", "rustc", "make", "cmake", "ctest",
        "meson", "ninja", "just", "gcc", "g++", "clang", "clang++", "swift", "swiftc", "xcodebuild", "xcrun", "flutter",
        "dart", "adb", "docker", "kubectl", "helm", "terraform", "sqlite3", "psql", "mysql", "redis-cli", "grpcurl",
        "protoc", "buf", "openssl", "fd", "curl");

    static final Set<String> GIT_READONLY = Set.of("status", "diff", "log", "show", "branch", "rev-parse", "ls-files",
        "describe", "blame", "remote", "shortlog", "ls-tree", "cat-file", "rev-list", "grep", "merge-base", "show-ref",
        "for-each-ref", "name-rev", "check-ignore", "symbolic-ref", "count-objects", "diff-tree", "diff-index");
    static final Set<String> GIT_WRITE = Set.of("add", "commit");
    /**
     * 会改仓库或远程，但按 Codex 不算危险命令。完全放行时直接执行；
     * 逐次批准和自动改文件仍把它们当普通命令审批。
     */
    static final Set<String> GIT_MUTATING = Set.of("push", "reset", "clean", "checkout", "switch", "restore", "rebase",
        "merge", "pull", "fetch", "stash", "tag", "cherry-pick", "revert");
    static final Set<String> INSPECTION_FLAGS =
        Set.of("-v", "-V", "--version", "-version", "version", "-h", "--help", "help");
    private static final Set<String> INSPECTION_FLAG_DASHED_TOOLS =
        Set.of("git", "gh", "java", "javac", "mvn", "gradle", "sbt", "bazel", "node", "npm", "npx", "pnpm", "yarn",
            "bun", "deno", "tsc", "biome", "eslint", "turbo", "nx", "python", "python3", "pip", "pip3", "pipx", "uv",
            "poetry", "pytest", "ruff", "mypy", "ruby", "bundle", "php", "composer", "dotnet", "go", "cargo", "rustc",
            "make", "cmake", "ctest", "meson", "ninja", "just", "gcc", "g++", "clang", "clang++", "swift", "swiftc",
            "xcodebuild", "flutter", "dart", "adb", "docker", "kubectl", "helm", "terraform", "sqlite3", "psql",
            "mysql", "redis-cli", "grpcurl", "protoc", "buf", "openssl", "brew", "winget", "choco", "scoop");
    private static final Set<String> INSPECTION_SUBCOMMAND_TOOLS =
        Set.of("git", "gh", "mvn", "gradle", "bazel", "npm", "pnpm", "yarn", "bun", "deno", "pip", "pip3", "pipx", "uv",
            "poetry", "bundle", "composer", "dotnet", "go", "cargo", "rustc", "flutter", "dart", "docker", "kubectl",
            "helm", "terraform", "buf", "openssl", "brew", "winget", "choco", "scoop");
    private static final Set<String> BREW_MUTATING = Set.of("install", "reinstall", "upgrade", "uninstall", "remove",
        "rm", "tap", "untap", "update", "link", "unlink", "cleanup", "services", "cask", "pin", "unpin");
    private static final Set<String> WINDOWS_PKG_MUTATING = Set.of("install", "upgrade", "uninstall", "remove",
        "update", "reinstall", "bucket", "source", "pin", "unpin", "cleanup", "import");
    private static final Set<String> LINUX_PKG_MUTATING = Set.of("install", "reinstall", "upgrade", "dist-upgrade",
        "full-upgrade", "update", "remove", "purge", "autoremove", "add", "del", "refresh", "dup", "in", "rm");
    private static final Set<String> PIPX_MUTATING = Set.of("install", "reinstall", "reinstall-all", "upgrade",
        "upgrade-all", "uninstall", "uninstall-all", "inject", "uninject");
    private static final Set<String> BLOCKED_PREFIX_ENV = Set.of("PATH", "PATHEXT", "IFS", "BASH_ENV", "ENV", "ZDOTDIR",
        "PROMPT_COMMAND", "SHELLOPTS", "BASHOPTS", "PS4", "LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT");

    static boolean isBlockedPrefixEnv(String name) {
        return name != null && unsafeEnv(name.strip()) != null;
    }

    /** 要做路径检查的工具；echo / which / pwd 的参数不是路径。 */
    static final Set<String> PATH_CHECKED = Set.of("ls", "cat", "head", "tail", "wc", "rg", "grep", "find", "tree",
        "stat", "file", "du", "diff", "sort", "uniq", "jq", "mkdir", "touch", "cp", "mv");
    private static final Set<String> FIND_EXECUTING =
        Set.of("-exec", "-execdir", "-ok", "-okdir", "-delete", "-fprint", "-fprint0", "-fprintf", "-fls");
    private static final Set<String> GIT_BRANCH_READ_FLAGS =
        Set.of("-a", "--all", "-r", "--remotes", "-v", "-vv", "--verbose", "--show-current", "--list", "-l",
            "--no-color", "--color", "--merged", "--no-merged", "--contains", "--no-contains", "--sort");
    private static final Set<String> UNIQ_VALUED_FLAGS =
        Set.of("-f", "-s", "-w", "--skip-fields", "--skip-chars", "--check-chars");
    private static final Set<String> SEARCH_NON_PATH_VALUED_FLAGS = Set.of("-A", "-B", "-C", "-m", "--max-count",
        "--after-context", "--before-context", "--context", "-g", "--glob", "--iglob", "-t", "--type", "-T",
        "--type-not", "--color", "--colors", "-j", "--threads", "-d", "--directories", "-D", "--devices", "--include",
        "--exclude", "--exclude-dir", "--label", "-M", "--max-columns", "--max-depth", "--max-filesize", "--encoding",
        "-E", "--engine", "--sort", "--sortr", "--type-add", "--type-clear", "--field-match-separator",
        "--field-context-separator", "--context-separator", "--path-separator", "--binary-files");
    private static final Set<String> RG_ONLY_NON_PATH_VALUED_FLAGS = Set.of("-r", "--replace");
    private static final Set<String> SORT_NON_PATH_VALUED_FLAGS =
        Set.of("-t", "--field-separator", "-k", "--key", "-S", "--buffer-size");
    private static final Set<String> HEAD_TAIL_VALUED_FLAGS =
        Set.of("-n", "--lines", "-c", "--bytes", "-s", "--sleep-interval", "--pid");
    private static final Set<String> TREE_NON_PATH_VALUED_FLAGS =
        Set.of("-L", "-P", "-I", "--charset", "--timefmt", "--sort", "--filelimit");
    private static final Set<String> STAT_NON_PATH_VALUED_FLAGS = Set.of("-c", "--format", "--printf", "-f", "-t");
    private static final Set<String> DU_NON_PATH_VALUED_FLAGS =
        Set.of("-d", "--max-depth", "-B", "--block-size", "-t", "--threshold", "-I", "--exclude", "--time-style");
    private static final Set<String> DIFF_NON_PATH_VALUED_FLAGS = Set.of("-U", "--unified", "-C", "--context", "-I",
        "--ignore-matching-lines", "-x", "--exclude", "-S", "--starting-file", "-W", "--width", "--label", "-L",
        "--tabsize", "--horizon-lines", "--color", "--palette");
    private static final Set<String> LS_NON_PATH_VALUED_FLAGS =
        Set.of("-I", "--ignore", "--hide", "-w", "--width", "-T", "--tabsize", "--block-size", "--time-style", "--sort",
            "--time", "--format", "--color", "--quoting-style", "--indicator-style");
    private static final Set<String> COPY_MOVE_NON_PATH_VALUED_FLAGS = Set.of("-S", "--suffix", "--backup");
    /** {@code --flag=value} 形态下确实接收文件路径的长选项；其余长选项值不再误判为本地路径。 */
    private static final Set<String> PATH_VALUED_LONG_OPTIONS =
        Set.of("--target-directory", "--file", "--from-file", "--ignore-file", "--files-from", "--exclude-from",
            "--temporary-directory", "--output", "--reference", "--magic-file");

    private CommandPolicy() {
    }

    /** 策略只看文件名。带路径或 .exe 的命令仍按这个名字做提权、删除和发布判断。 */
    static String leaf(String executable) {
        String name = executable.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < name.length()) {
            name = name.substring(slash + 1);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        for (String suffix : List.of(".exe", ".cmd", ".bat")) {
            if (lower.endsWith(suffix) && lower.length() > suffix.length()) {
                return lower.substring(0, lower.length() - suffix.length());
            }
        }
        return lower;
    }

    /** 隔离容器子任务中禁止的动作：发布包、全局安装。返回错误文本，允许时返回 null。 */
    static String forbidden(List<String> tokens) {
        String publish = publishReason(tokens);
        if (publish != null) {
            return publish;
        }
        String executable = leaf(tokens.getFirst());
        List<String> args = tokens.subList(1, tokens.size());
        if (Set.of("npm", "pnpm", "yarn", "bun").contains(executable)
            && args.stream().anyMatch(arg -> arg.equals("-g") || arg.equals("--global") || arg.equals("global"))) {
            return "禁止全局安装或修改全局配置；依赖请安装到工作区内";
        }
        return null;
    }

    private static String publishReason(List<String> tokens) {
        String executable = leaf(tokens.getFirst());
        List<String> args = tokens.subList(1, tokens.size());
        if (Set.of("npm", "pnpm", "yarn", "bun", "cargo", "composer", "uv", "pip", "pip3").contains(executable)
            && args.stream().anyMatch(arg -> arg.equals("publish"))) {
            return "发布包到远程仓库（publish）需要用户明确确认后才执行";
        }
        return null;
    }

    /**
     * 识别需要写入宿主机/全局工具目录的包管理或全局安装命令（三平台通用）。
     * 这类命令不再写死禁止，而是走「单条命令临时脱离 OS 沙箱」逐次弹窗确认；用户同意后仅本条命令在真机执行。
     */
    static String hostInstallEscalationReason(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        String executable = leaf(tokens.getFirst());
        List<String> args = tokens.subList(1, tokens.size());
        if (args.isEmpty()) {
            return null;
        }
        String firstSub = firstNonFlag(args);
        if (Set.of("npm", "pnpm", "yarn", "bun").contains(executable)
            && args.stream().anyMatch(arg -> arg.equals("-g") || arg.equals("--global") || arg.equals("global"))) {
            return "全局包安装或全局配置修改（" + executable + " -g），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if (("brew".equals(executable) || "port".equals(executable)) && BREW_MUTATING.contains(firstSub)) {
            return "系统包管理器安装或变更（" + executable + " " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if (Set.of("winget", "choco", "scoop").contains(executable) && WINDOWS_PKG_MUTATING.contains(firstSub)) {
            return "Windows 包管理器安装或变更（" + executable + " " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if (Set.of("apt", "apt-get", "dnf", "yum", "zypper", "apk", "snap", "flatpak").contains(executable)
            && LINUX_PKG_MUTATING.contains(firstSub)) {
            return "Linux 包管理器安装或变更（" + executable + " " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("pacman".equals(executable) && isPacmanMutating(args)) {
            return "Linux 包管理器安装或变更（pacman），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("pipx".equals(executable) && PIPX_MUTATING.contains(firstSub)) {
            return "Python 全局工具安装或变更（pipx " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if (("pip".equals(executable) || "pip3".equals(executable))
            && ("install".equals(firstSub) || "uninstall".equals(firstSub))
            && args.stream().anyMatch(arg -> arg.equals("--user") || arg.equals("--break-system-packages"))) {
            return "Python 用户/系统级包安装（" + executable + " " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("uv".equals(executable) && "tool".equals(firstSub) && args.stream()
            .anyMatch(arg -> Set.of("install", "upgrade", "uninstall").contains(arg.toLowerCase(Locale.ROOT)))) {
            return "uv 全局工具安装或变更（uv tool），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("cargo".equals(executable) && ("install".equals(firstSub) || "uninstall".equals(firstSub))) {
            return "Rust 全局工具安装或卸载（cargo " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("go".equals(executable) && "install".equals(firstSub)) {
            return "Go 全局工具安装（go install），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("gem".equals(executable) && Set.of("install", "uninstall", "update").contains(firstSub)) {
            return "Ruby 全局包安装或变更（gem " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("composer".equals(executable) && "global".equals(firstSub)) {
            return "Composer 全局包安装或变更（composer global），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("dotnet".equals(executable) && "tool".equals(firstSub)
            && args.stream().anyMatch(arg -> arg.equals("-g") || arg.equals("--global")) && args.stream()
                .anyMatch(arg -> Set.of("install", "update", "uninstall").contains(arg.toLowerCase(Locale.ROOT)))) {
            return ".NET 全局工具安装或变更（dotnet tool -g），需要临时脱离 OS 沙箱在宿主机执行";
        }
        return null;
    }

    private static String firstNonFlag(List<String> args) {
        for (String arg : args) {
            if (!arg.startsWith("-")) {
                return arg.toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }

    private static boolean isPacmanMutating(List<String> args) {
        for (String arg : args) {
            if (!arg.startsWith("-") || arg.startsWith("--")) {
                continue;
            }
            if (arg.startsWith("-S") && !arg.contains("s") && !arg.contains("i") && !arg.contains("g")
                && !arg.contains("l")) {
                return true;
            }
            if (arg.startsWith("-R") || arg.startsWith("-U")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 完全放行也要先问的动作：发布包、全局/系统包安装、强推/远端删除受保护分支、敏感凭证外发。
     * 提权与删根目录/家目录/越界删除在 {@link #blocked} 里直接拒绝。
     */
    static boolean confirms(List<String> tokens) {
        return confirmReason(tokens) != null;
    }

    /** 返回不可绕过二次确认的原因；普通命令返回 null。 */
    static String confirmReason(List<String> tokens) {
        return confirmReason(tokens, null);
    }

    static String confirmReason(List<String> tokens, String stdinText) {
        String publish = publishReason(tokens);
        if (publish != null) {
            return publish;
        }
        String hostInstall = hostInstallEscalationReason(tokens);
        if (hostInstall != null) {
            return hostInstall;
        }
        return CommandRiskGuard.confirmReason(tokens, stdinText);
    }

    /** 参数中的危险选项与路径越界。返回错误文本，通过时返回 null。 */
    static String arguments(List<String> tokens, Path workdir, PathValidator paths) {
        String executable = leaf(tokens.getFirst());
        switch (executable) {
            case "find" -> {
                for (String token : tokens) {
                    if (FIND_EXECUTING.contains(token)) {
                        return "find 不允许 " + token + "（会执行其他程序或删改文件）；"
                            + "删除请用 apply_patch，批量处理请分步用 glob_files / search_text";
                    }
                }
            }
            case "rg" -> {
                for (String token : tokens) {
                    if (token.equals("--pre") || token.startsWith("--pre=") || token.equals("--hostname-bin")
                        || token.startsWith("--hostname-bin=")) {
                        return "rg 不允许 " + token + "（会执行外部程序）";
                    }
                }
            }
            case "sort" -> {
                for (int i = 1; i < tokens.size(); i++) {
                    String token = tokens.get(i);
                    if (token.equals("--")) {
                        break;
                    }
                    if (token.equals("-o") || token.startsWith("--output") || token.startsWith("--compress-program")
                        || (token.startsWith("-") && !token.startsWith("--") && !token.startsWith("-t")
                            && token.substring(1).contains("o"))) {
                        return "sort 不允许 " + token + "（会写文件或执行程序）";
                    }
                }
            }
            case "tree" -> {
                for (int i = 1; i < tokens.size(); i++) {
                    String token = tokens.get(i);
                    if (token.equals("--")) {
                        break;
                    }
                    if (token.equals("-o")
                        || (token.startsWith("-") && !token.startsWith("--") && token.substring(1).contains("o"))) {
                        return "tree 不允许 -o 写文件选项";
                    }
                }
            }
            case "git" -> {
                String problem = gitGlobalPathProblem(tokens, workdir, paths);
                if (problem != null) {
                    return problem;
                }
                String noIndexProblem = gitNoIndexPathProblem(tokens, workdir, paths);
                if (noIndexProblem != null) {
                    return noIndexProblem;
                }
            }
            case "uniq" -> {
                if (countUniqPositionals(tokens) > 1) {
                    return "uniq 只接受一个输入文件（第二个位置参数会被当作输出文件写入）";
                }
            }
            case "curl" -> {
                String problem = curl(tokens, workdir, paths);
                return problem == null ? null : "curl：" + problem;
            }
            default -> {
            }
        }
        if (!PATH_CHECKED.contains(executable)) {
            return null;
        }
        return pathProblem(tokens, workdir, paths);
    }

    private static String gitGlobalPathProblem(List<String> tokens, Path workdir, PathValidator paths) {
        int subIndex = CommandRiskGuard.gitSubcommandIndex(tokens);
        int limit = subIndex > 0 ? subIndex : tokens.size();
        for (int i = 1; i < limit; i++) {
            String token = tokens.get(i);
            String flag = null;
            String value = null;
            if (token.equals("-C") || token.equals("--git-dir") || token.equals("--work-tree")) {
                flag = token;
                if (++i >= limit) {
                    return "git " + flag + " 缺少路径参数";
                }
                value = tokens.get(i);
            } else if (token.startsWith("--git-dir=")) {
                flag = "--git-dir";
                value = token.substring("--git-dir=".length());
            } else if (token.startsWith("--work-tree=")) {
                flag = "--work-tree";
                value = token.substring("--work-tree=".length());
            }
            if (flag == null) {
                continue;
            }
            try {
                paths.resolve(workdir.resolve(value).toString());
            } catch (RuntimeException e) {
                return "git " + flag + " 的路径参数必须在工作区内：" + value;
            }
        }
        return null;
    }

    /** git diff / grep --no-index 允许直接读普通文件，必须把非选项路径参数限制在工作区内。 */
    private static String gitNoIndexPathProblem(List<String> tokens, Path workdir, PathValidator paths) {
        int subIndex = CommandRiskGuard.gitSubcommandIndex(tokens);
        if (subIndex <= 0) {
            return null;
        }
        String sub = tokens.get(subIndex);
        if (!"diff".equals(sub) && !"grep".equals(sub)) {
            return null;
        }
        List<String> args = tokens.subList(subIndex + 1, tokens.size());
        if (!args.contains("--no-index")) {
            return null;
        }
        boolean grep = "grep".equals(sub);
        boolean explicitPattern = grep && args.stream().anyMatch(
            arg -> arg.equals("-e") || arg.equals("-f") || arg.startsWith("--regexp") || arg.startsWith("--file"));
        boolean patternPending = grep && !explicitPattern;
        boolean skipNext = false;
        boolean pathNext = false;
        boolean afterSeparator = false;
        for (String arg : args) {
            if (pathNext) {
                pathNext = false;
                String problem = checkGitNoIndexPath(sub, arg, workdir, paths);
                if (problem != null) {
                    return problem;
                }
                continue;
            }
            if (skipNext) {
                skipNext = false;
                continue;
            }
            if (!afterSeparator) {
                if ("--".equals(arg)) {
                    afterSeparator = true;
                    continue;
                }
                if (grep && ("-f".equals(arg) || "--file".equals(arg))) {
                    pathNext = true;
                    continue;
                }
                if (grep && arg.startsWith("--file=")) {
                    String problem = checkGitNoIndexPath(sub, arg.substring("--file=".length()), workdir, paths);
                    if (problem != null) {
                        return problem;
                    }
                    continue;
                }
                if (Set.of("-e", "--regexp", "-U", "--unified", "-S", "-G", "-O", "--output", "--src-prefix",
                    "--dst-prefix", "--line-prefix", "-A", "-B", "-C", "--max-depth").contains(arg)) {
                    skipNext = true;
                    continue;
                }
                if (arg.startsWith("-")) {
                    continue;
                }
            }
            if (patternPending) {
                patternPending = false;
                continue;
            }
            String problem = checkGitNoIndexPath(sub, arg, workdir, paths);
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    private static String checkGitNoIndexPath(String sub, String raw, Path workdir, PathValidator paths) {
        if ("-".equals(raw) || "/dev/null".equals(raw) || "nul".equalsIgnoreCase(raw)) {
            return null;
        }
        if (raw.startsWith("~")) {
            return "git " + sub + " --no-index 的路径参数必须在工作区内：" + raw;
        }
        try {
            paths.resolve(workdir.resolve(raw).toString());
            return null;
        } catch (RuntimeException e) {
            return "git " + sub + " --no-index 的路径参数必须在工作区内：" + raw;
        }
    }

    private static int countUniqPositionals(List<String> tokens) {
        int count = 0;
        boolean skipNext = false;
        boolean afterDoubleDash = false;
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (skipNext) {
                skipNext = false;
                continue;
            }
            if (!afterDoubleDash) {
                if ("--".equals(token)) {
                    afterDoubleDash = true;
                    continue;
                }
                if (UNIQ_VALUED_FLAGS.contains(token)) {
                    skipNext = true;
                    continue;
                }
                if (token.startsWith("-")) {
                    continue;
                }
            }
            count++;
        }
        return count;
    }

    private static final class PathScanState {
        final String executable;
        final boolean searchTool;
        final boolean jqTool;
        final boolean sortTool;
        final boolean uniqTool;
        boolean patternPending;
        boolean pathValuePending;
        boolean afterDoubleDash;
        int skipValues;
        boolean expression;
        boolean findSeenPath;

        PathScanState(List<String> tokens) {
            this.executable = leaf(tokens.getFirst());
            this.searchTool = "grep".equals(executable) || "rg".equals(executable);
            this.jqTool = "jq".equals(executable);
            this.sortTool = "sort".equals(executable);
            this.uniqTool = "uniq".equals(executable);
            boolean explicitPattern =
                searchTool && tokens.stream().anyMatch(token -> token.equals("-e") || token.equals("-f")
                    || token.startsWith("--regexp") || token.startsWith("--file") || token.equals("--files"));
            boolean jqExplicitFilter = jqTool && tokens.stream().anyMatch(
                token -> token.equals("-f") || token.equals("--from-file") || token.startsWith("--from-file="));
            this.patternPending = (searchTool && !explicitPattern) || (jqTool && !jqExplicitFilter);
        }
    }

    private static String pathProblem(List<String> tokens, Path workdir, PathValidator paths) {
        PathScanState state = new PathScanState(tokens);
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (state.skipValues > 0) {
                state.skipValues--;
                continue;
            }
            if (state.pathValuePending) {
                state.pathValuePending = false;
                String problem = validateCheckedPath(state.executable, token, workdir, paths);
                if (problem != null) {
                    return problem;
                }
                continue;
            }
            if (!state.afterDoubleDash && "--".equals(token)) {
                state.afterDoubleDash = true;
                continue;
            }
            if (!state.afterDoubleDash) {
                String optionResult = consumeToolOption(state, token, workdir, paths);
                if (optionResult != null) {
                    return optionResult.isEmpty() ? null : optionResult;
                }
                if (state.skipValues > 0 || state.pathValuePending || isSkippedOptionToken(state, token)) {
                    continue;
                }
            }
            String value = extractCandidatePath(token, state.patternPending, state.afterDoubleDash);
            if ((state.afterDoubleDash || !token.startsWith("-")) && state.patternPending) {
                state.patternPending = false;
                continue;
            }
            if (value == null) {
                continue;
            }
            String problem = validateCheckedPath(state.executable, value, workdir, paths);
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    /** 处理工具专属的带值/路径选项；返回非空错误文本表示拒绝，返回 null 表示继续常规路径提取。 */
    private static String consumeToolOption(PathScanState state, String token, Path workdir, PathValidator paths) {
        if (state.searchTool) {
            if (token.equals("-e") || token.equals("--regexp") || SEARCH_NON_PATH_VALUED_FLAGS.contains(token)
                || ("rg".equals(state.executable) && RG_ONLY_NON_PATH_VALUED_FLAGS.contains(token))) {
                state.skipValues = 1;
                return null;
            }
            if (token.equals("-f") || token.equals("--file")
                || ("rg".equals(state.executable) && token.equals("--ignore-file"))) {
                state.pathValuePending = true;
                return null;
            }
        }
        if (state.sortTool && SORT_NON_PATH_VALUED_FLAGS.contains(token)) {
            state.skipValues = 1;
            return null;
        }
        if (state.uniqTool && UNIQ_VALUED_FLAGS.contains(token)) {
            state.skipValues = 1;
            return null;
        }
        if (state.jqTool) {
            return consumeJqOption(state, token, workdir, paths);
        }
        if ("find".equals(state.executable)) {
            consumeFindOption(state, token);
            return null;
        }
        if (("head".equals(state.executable) || "tail".equals(state.executable))
            && HEAD_TAIL_VALUED_FLAGS.contains(token)) {
            state.skipValues = 1;
            return null;
        }
        if ("tree".equals(state.executable) && TREE_NON_PATH_VALUED_FLAGS.contains(token)) {
            state.skipValues = 1;
            return null;
        }
        if ("stat".equals(state.executable) && STAT_NON_PATH_VALUED_FLAGS.contains(token)) {
            state.skipValues = 1;
            return null;
        }
        if ("du".equals(state.executable) && DU_NON_PATH_VALUED_FLAGS.contains(token)) {
            state.skipValues = 1;
            return null;
        }
        if ("diff".equals(state.executable) && DIFF_NON_PATH_VALUED_FLAGS.contains(token)) {
            state.skipValues = 1;
            return null;
        }
        if ("ls".equals(state.executable) && LS_NON_PATH_VALUED_FLAGS.contains(token)) {
            state.skipValues = 1;
            return null;
        }
        if ("cp".equals(state.executable) || "mv".equals(state.executable)) {
            if ("-t".equals(token) || "--target-directory".equals(token)) {
                state.pathValuePending = true;
                return null;
            }
            if (COPY_MOVE_NON_PATH_VALUED_FLAGS.contains(token)) {
                state.skipValues = 1;
                return null;
            }
        }
        return null;
    }

    private static String consumeJqOption(PathScanState state, String token, Path workdir, PathValidator paths) {
        int jqSkip = jqNonPathSkipCount(token);
        if (jqSkip > 0) {
            state.skipValues = jqSkip;
            return null;
        }
        if (token.equals("--rawfile") || token.equals("--slurpfile") || token.equals("--argfile")) {
            state.skipValues = 1;
            state.pathValuePending = true;
            return null;
        }
        if (token.equals("-f") || token.equals("--from-file") || token.equals("-L")) {
            state.pathValuePending = true;
            return null;
        }
        if (token.startsWith("--from-file=")) {
            return validateCheckedPath(state.executable, token.substring("--from-file=".length()), workdir, paths);
        }
        return null;
    }

    private static void consumeFindOption(PathScanState state, String token) {
        if (!state.findSeenPath && !state.expression) {
            if (Set.of("-H", "-L", "-P").contains(token) || token.matches("-O[0-9]+")) {
                return;
            }
            if (token.equals("-D")) {
                state.skipValues = 1;
                return;
            }
        }
        if (token.startsWith("-") || token.equals("(") || token.equals("!")) {
            state.expression = true;
        } else if (!state.expression) {
            state.findSeenPath = true;
        }
    }

    private static boolean isSkippedOptionToken(PathScanState state, String token) {
        if (state.searchTool && (token.startsWith("--regexp=") || (token.startsWith("-e") && token.length() > 2))) {
            return true;
        }
        if (state.jqTool && token.startsWith("--from-file=")) {
            return true;
        }
        if ("find".equals(state.executable)) {
            return state.expression
                || (!state.findSeenPath && (Set.of("-H", "-L", "-P").contains(token) || token.matches("-O[0-9]+")));
        }
        return false;
    }

    private static int jqNonPathSkipCount(String token) {
        if (token.equals("--arg") || token.equals("--argjson")) {
            return 2;
        }
        return token.equals("--indent") ? 1 : 0;
    }

    private static String extractCandidatePath(String token, boolean patternPending, boolean afterDoubleDash) {
        if (afterDoubleDash) {
            return patternPending ? null : token;
        }
        if (token.startsWith("--") && token.contains("=")) {
            int eq = token.indexOf('=');
            String flagName = token.substring(0, eq);
            return PATH_VALUED_LONG_OPTIONS.contains(flagName) ? token.substring(eq + 1) : null;
        }
        if (token.startsWith("-") && token.length() > 2 && token.charAt(1) != '-'
            && (token.charAt(2) == '/' || token.charAt(2) == '~')) {
            return token.substring(2);
        }
        if (!token.startsWith("-") && !patternPending) {
            return token;
        }
        return null;
    }

    private static String validateCheckedPath(String executable, String value, Path workdir, PathValidator paths) {
        if (INSPECTION.contains(executable)) {
            if ("/dev/null".equals(value) || "nul".equalsIgnoreCase(value) || CurlCommandPolicy.isSafeTempFile(value)) {
                return null;
            }
        }
        if (containsGlob(value)) {
            return validateGlobCheckedPath(executable, value, workdir, paths);
        }
        try {
            paths.resolve(workdir.resolve(value).toString());
            return null;
        } catch (RuntimeException e) {
            return executable + " 的路径参数必须在工作区内：" + value;
        }
    }

    static boolean containsGlob(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        return value.indexOf('*') >= 0 || value.indexOf('?') >= 0 || value.indexOf('[') >= 0 || value.indexOf('{') >= 0;
    }

    static boolean hasParentTraversalSegment(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        String normalized = value.replace('\\', '/');
        for (String segment : normalized.split("/")) {
            if ("..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    /** 提取 glob 通配符之前的最长字面目录前缀，避免把 {@code *}/{@code ?} 直接交给 Windows {@code Path.of} 抛异常。 */
    static String globLiteralDirectoryPrefix(String value) {
        String normalized = value.replace('\\', '/');
        int firstGlob = -1;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == '{') {
                firstGlob = i;
                break;
            }
        }
        if (firstGlob < 0) {
            return value;
        }
        String before = normalized.substring(0, firstGlob);
        int lastSlash = before.lastIndexOf('/');
        if (lastSlash < 0) {
            return "";
        }
        if (lastSlash == 0) {
            return "/";
        }
        if (lastSlash == 2 && before.charAt(1) == ':') {
            return before.substring(0, 3);
        }
        return before.substring(0, lastSlash);
    }

    private static String validateGlobCheckedPath(String executable, String value, Path workdir, PathValidator paths) {
        if (value.startsWith("~") || hasParentTraversalSegment(value)) {
            return executable + " 的路径参数必须在工作区内：" + value;
        }
        String prefix = globLiteralDirectoryPrefix(value);
        try {
            Path target = prefix.isEmpty() ? workdir : workdir.resolve(prefix);
            paths.resolve(target.toString());
            return null;
        } catch (RuntimeException e) {
            return executable + " 的路径参数必须在工作区内：" + value;
        }
    }

    private static final Set<String> SAFE_GIT_READONLY_CONFIG_KEYS = Set.of("core.quotepath", "core.abbrev", "color.ui",
        "color.diff", "color.status", "color.branch", "color.log", "color.grep", "i18n.logoutputencoding",
        "i18n.commitencoding", "advice.detachedhead", "status.showuntrackedfiles", "status.short", "status.branch",
        "log.date", "log.decorate", "log.abbrevcommit", "diff.algorithm", "diff.noprefix", "diff.renames",
        "diff.mnemonicprefix", "diff.colormoved", "diff.statgraphwidth", "grep.linenumber", "grep.patterntype");

    static boolean isSafeReadOnlyGitConfig(String entry) {
        if (entry == null) {
            return false;
        }
        int eq = entry.indexOf('=');
        if (eq <= 0) {
            return false;
        }
        String key = entry.substring(0, eq).strip().toLowerCase(Locale.ROOT);
        return SAFE_GIT_READONLY_CONFIG_KEYS.contains(key);
    }

    /** 命令段是否只读：不改文件、不改仓库状态、不触发网络写入或高危外发。 */
    static boolean readOnly(List<String> tokens) {
        if (confirms(tokens)) {
            return false;
        }
        String executable = leaf(tokens.getFirst());
        if (tokens.size() == 2 && INSPECTION_FLAGS.contains(tokens.get(1))) {
            return isSafeInspectionFlagCall(tokens.getFirst(), executable, tokens.get(1));
        }
        if (INSPECTION.contains(executable)) {
            return true;
        }
        if ("xargs".equals(executable)) {
            if (tokens.stream().skip(1).anyMatch(t -> "-p".equals(t) || "--interactive".equals(t))) {
                return false;
            }
            Unwrapped unwrapped = unwrapWrappers(tokens);
            if (unwrapped.error() != null) {
                return false;
            }
            return !unwrapped.viaXargs() || readOnly(unwrapped.tokens());
        }
        if (isSafeReadOnlyDiagnostic(tokens, executable)) {
            return true;
        }
        if (executable.equals("git")) {
            int subIndex = CommandRiskGuard.gitSubcommandIndex(tokens);
            if (subIndex <= 0) {
                return false;
            }
            for (int i = 1; i < subIndex; i++) {
                String globalFlag = tokens.get(i);
                if (globalFlag.equals("-c")) {
                    if (i + 1 >= subIndex || !isSafeReadOnlyGitConfig(tokens.get(i + 1))) {
                        return false;
                    }
                    i++;
                    continue;
                }
                if (globalFlag.startsWith("-c") && globalFlag.length() > 2) {
                    if (!isSafeReadOnlyGitConfig(globalFlag.substring(2))) {
                        return false;
                    }
                    continue;
                }
                if (globalFlag.equals("--config-env") || globalFlag.startsWith("--config-env=")
                    || globalFlag.equals("--exec-path") || globalFlag.startsWith("--exec-path=")
                    || globalFlag.equals("-p") || globalFlag.equals("--paginate")) {
                    return false;
                }
            }
            return GIT_READONLY.contains(tokens.get(subIndex)) && gitReadOnly(tokens, subIndex);
        }
        if (executable.equals("curl")) {
            return curl(tokens) == null && curlReadOnly(tokens);
        }
        return false;
    }

    static boolean isSafeInspectionFlagCall(String rawExecutable, String executable, String flag) {
        if (rawExecutable.contains("/") || rawExecutable.contains("\\")) {
            return false;
        }
        if (flag.startsWith("-")) {
            return INSPECTION.contains(executable) || INSPECTION_FLAG_DASHED_TOOLS.contains(executable);
        }
        return INSPECTION_SUBCOMMAND_TOOLS.contains(executable);
    }

    /** 识别不改文件、不执行任意脚本的安全环境诊断命令，使 RESEARCH 只读模式可正常核查工具链与依赖。 */
    private static boolean isSafeReadOnlyDiagnostic(List<String> tokens, String executable) {
        String rawHead = tokens.getFirst();
        if (rawHead.contains("/") || rawHead.contains("\\")) {
            return false;
        }
        if ("env".equals(executable)) {
            return tokens.size() == 1;
        }
        if ("command".equals(executable)) {
            return isCommandLookupOnly(tokens);
        }
        if ("python".equals(executable) || "python3".equals(executable)) {
            return isSafePythonModuleDiagnostic(tokens);
        }
        if ("pip".equals(executable) || "pip3".equals(executable)) {
            return isSafePipReadSubcommand(tokens, 1);
        }
        if ("uv".equals(executable)) {
            return isSafeUvReadSubcommand(tokens);
        }
        if (Set.of("npm", "pnpm", "yarn").contains(executable)) {
            return tokens.size() >= 2 && Set.of("ls", "list").contains(tokens.get(1).toLowerCase(Locale.ROOT));
        }
        return false;
    }

    private static boolean isCommandLookupOnly(List<String> tokens) {
        boolean sawLookupFlag = false;
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("-v".equals(tok) || "-V".equals(tok)) {
                sawLookupFlag = true;
            } else if ("--".equals(tok)) {
                return sawLookupFlag && i + 1 < tokens.size();
            } else if (tok.startsWith("-")) {
                return false;
            } else {
                return sawLookupFlag;
            }
        }
        return false;
    }

    private static boolean isSafePythonModuleDiagnostic(List<String> tokens) {
        if (tokens.size() < 3 || !"-m".equals(tokens.get(1))) {
            return false;
        }
        String module = tokens.get(2).toLowerCase(Locale.ROOT);
        if ("site".equals(module)) {
            return tokens.size() == 3;
        }
        if ("pytest".equals(module)) {
            return tokens.size() == 4 && Set.of("--version", "-V", "--help", "-h").contains(tokens.get(3));
        }
        if ("pip".equals(module)) {
            return (tokens.size() == 4 && Set.of("--version", "-V", "--help", "-h").contains(tokens.get(3)))
                || isSafePipReadSubcommand(tokens, 3);
        }
        return false;
    }

    private static boolean isSafePipReadSubcommand(List<String> tokens, int subIndex) {
        if (subIndex >= tokens.size()) {
            return false;
        }
        String sub = tokens.get(subIndex).toLowerCase(Locale.ROOT);
        return "list".equals(sub) || "freeze".equals(sub) || ("show".equals(sub) && subIndex + 1 < tokens.size());
    }

    private static boolean isSafeUvReadSubcommand(List<String> tokens) {
        if (tokens.size() < 3) {
            return false;
        }
        String first = tokens.get(1).toLowerCase(Locale.ROOT);
        if ("pip".equals(first)) {
            return isSafePipReadSubcommand(tokens, 2);
        }
        return "python".equals(first) && "list".equalsIgnoreCase(tokens.get(2));
    }

    /** git 的只读子命令里仍有会写东西的参数形态，这里逐个排除。 */
    private static boolean gitReadOnly(List<String> tokens, int subIndex) {
        String sub = tokens.get(subIndex);
        List<String> args = tokens.subList(subIndex + 1, tokens.size());
        for (String arg : args) {
            if (arg.equals("--no-index") || arg.equals("--output") || arg.startsWith("--output=") || arg.equals("-O")
                || arg.startsWith("--open-files-in-pager")) {
                return false;
            }
        }
        return switch (sub) {
            case "branch" -> args.stream()
                .allMatch(arg -> arg.startsWith("-")
                    ? GIT_BRANCH_READ_FLAGS.contains(arg) || arg.startsWith("--sort=") || arg.startsWith("--format=")
                    : args.contains("--list") || args.contains("-l") || args.contains("--contains")
                        || args.contains("--merged") || args.contains("--no-merged"));
            case "remote" -> args.isEmpty() || args.equals(List.of("-v"))
                || (args.size() == 2 && (args.getFirst().equals("show") || args.getFirst().equals("get-url")));
            case "symbolic-ref" -> isGitSymbolicRefReadOnly(args);
            default -> true;
        };
    }

    /** {@code git symbolic-ref} 仅在不带删除/更新标志且至多一个位置参数（读取指针）时为只读。 */
    private static boolean isGitSymbolicRefReadOnly(List<String> args) {
        int positionals = 0;
        for (String arg : args) {
            if ("-d".equals(arg) || "--delete".equals(arg) || "-m".equals(arg) || arg.startsWith("--message")) {
                return false;
            }
            if (arg.startsWith("-")) {
                continue;
            }
            positionals++;
            if (positionals > 1) {
                return false;
            }
        }
        return true;
    }

    // ---- curl：只允许访问本机服务，用来验证开发服务器 ----

    /** 返回 curl 命令的拒绝原因；符合「只访问本机、不读写任意本地文件、不跟随重定向、不访问 Pilot 控制端口」时返回 null。 */
    static String curl(List<String> tokens) {
        return CurlCommandPolicy.validate(tokens);
    }

    static String curl(List<String> tokens, Path workdir, PathValidator paths) {
        return CurlCommandPolicy.validate(tokens, workdir, paths);
    }

    private static boolean curlReadOnly(List<String> tokens) {
        return CurlCommandPolicy.isReadOnly(tokens);
    }

    /** 命令段开头的 {@code NAME=value}。危险覆盖直接拒绝，其余只保留清洗器允许的名字。 */
    record Prefix(Map<String, String> env, List<String> tokens, String error) {
        static Prefix error(String message) {
            return new Prefix(Map.of(), List.of(), message);
        }
    }

    static Prefix prefix(List<String> tokens) {
        Map<String, String> env = new LinkedHashMap<>();
        int index = 0;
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
        if (index == 0) {
            return new Prefix(Map.of(), tokens, null);
        }
        if (index == tokens.size()) {
            return Prefix.error("环境变量前缀后面缺少命令");
        }
        return new Prefix(Map.copyOf(env), List.copyOf(tokens.subList(index, tokens.size())), null);
    }

    static String unsafeEnv(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (BLOCKED_PREFIX_ENV.contains(upper) || upper.startsWith("DYLD_") || upper.startsWith("LD_")
            || upper.startsWith("BASH_FUNC_") || upper.startsWith("PILOT_")) {
            return "禁止通过命令前缀覆盖或设置 " + name;
        }
        return null;
    }

    private static final Set<String> XARGS_ALWAYS_BLOCKED = Set.of("rm", "rmdir", "del", "erase", "unlink", "rd",
        "remove-item", "ri", "kill", "pkill", "killall", "taskkill", "stop-process", "sudo", "su", "doas", "pkexec",
        "runas", "gsudo", "eval", "source", ".", "iex", "invoke-expression", "invoke-command", "icm",
        "invoke-scriptblock", "sh", "bash", "zsh", "dash", "fish", "cmd", "powershell", "pwsh", "mv", "cp", "chmod",
        "chown", "chgrp", "tee", "truncate", "dd", "ln", "install", "mkdir", "touch", "python", "python3", "node",
        "ruby", "perl", "php", "curl", "wget", "nc", "ncat", "socat", "ssh", "scp", "sftp", "rsync", "ftp");
    private static final Set<String> XARGS_TRUSTED_PATH_PRODUCERS =
        Set.of("find", "git", "rg", "grep", "egrep", "fgrep", "ls", "fd", "tree", "echo", "printf");

    /** 命令包装器剥离结果（处理 env/nohup/nice/timeout/command/builtin/xargs/time/stdbuf/exec），确保内层命令与 env/chdir/xargs 受同一套安全护栏约束。 */
    record Unwrapped(List<String> tokens, String error, boolean viaXargs, List<String> chdirs,
        List<String> xargsArgFiles) {
        Unwrapped(List<String> tokens, String error) {
            this(tokens, error, false, List.of(), List.of());
        }

        static Unwrapped error(String message) {
            return new Unwrapped(List.of(), message, false, List.of(), List.of());
        }
    }

    record ChdirResolution(Path workdir, String error) {
    }

    static Unwrapped unwrapWrappers(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return new Unwrapped(List.of(), null);
        }
        List<String> current = tokens;
        boolean viaXargs = false;
        List<String> chdirs = new ArrayList<>();
        List<String> xargsArgFiles = new ArrayList<>();
        for (int depth = 0; depth < 8 && !current.isEmpty(); depth++) {
            String exec = leaf(current.getFirst());
            int nextIdx = -1;
            switch (exec) {
                case "env" -> {
                    Unwrapped envResult = unwrapEnv(current);
                    if (envResult.error() != null) {
                        return envResult;
                    }
                    chdirs.addAll(envResult.chdirs());
                    if (envResult.tokens().equals(current)) {
                        return new Unwrapped(current, null, viaXargs, List.copyOf(chdirs), List.copyOf(xargsArgFiles));
                    }
                    current = envResult.tokens();
                    continue;
                }
                case "xargs" -> {
                    Unwrapped xargsResult = unwrapXargs(current);
                    if (xargsResult.error() != null) {
                        return xargsResult;
                    }
                    xargsArgFiles.addAll(xargsResult.xargsArgFiles());
                    if (!xargsResult.viaXargs()) {
                        return new Unwrapped(current, null, viaXargs, List.copyOf(chdirs), List.copyOf(xargsArgFiles));
                    }
                    viaXargs = true;
                    current = xargsResult.tokens();
                    continue;
                }
                case "nohup", "exec", "builtin" -> nextIdx = skipDoubleDash(current, 1);
                case "command" -> {
                    int idx = 1;
                    boolean queryOnly = false;
                    while (idx < current.size()) {
                        String t = current.get(idx);
                        if ("--".equals(t)) {
                            idx++;
                            break;
                        }
                        if ("-v".equals(t) || "-V".equals(t)) {
                            queryOnly = true;
                            idx++;
                            continue;
                        }
                        if (t.startsWith("-") && t.length() > 1) {
                            idx++;
                            continue;
                        }
                        break;
                    }
                    if (queryOnly) {
                        return new Unwrapped(current, null, viaXargs, List.copyOf(chdirs), List.copyOf(xargsArgFiles));
                    }
                    nextIdx = idx;
                }
                case "nice" -> {
                    int idx = 1;
                    while (idx < current.size()) {
                        String t = current.get(idx);
                        if ("--".equals(t)) {
                            idx++;
                            break;
                        }
                        if ("-n".equals(t) || "--adjustment".equals(t)) {
                            idx += 2;
                            continue;
                        }
                        if (t.startsWith("-")) {
                            idx++;
                            continue;
                        }
                        break;
                    }
                    nextIdx = idx;
                }
                case "time" -> {
                    int idx = 1;
                    while (idx < current.size()) {
                        String t = current.get(idx);
                        if ("--".equals(t)) {
                            idx++;
                            break;
                        }
                        if (t.startsWith("-") && t.length() > 1) {
                            idx++;
                            continue;
                        }
                        break;
                    }
                    nextIdx = idx;
                }
                case "timeout", "gtimeout" -> {
                    int idx = 1;
                    while (idx < current.size()) {
                        String t = current.get(idx);
                        if ("--".equals(t)) {
                            idx++;
                            break;
                        }
                        if (Set.of("-k", "--kill-after", "-s", "--signal").contains(t)) {
                            idx += 2;
                            continue;
                        }
                        if (t.startsWith("-")) {
                            idx++;
                            continue;
                        }
                        break;
                    }
                    // 跳过 timeout 的 duration 参数，进入被包装的真实命令
                    if (idx < current.size()) {
                        idx++;
                    }
                    nextIdx = idx;
                }
                case "stdbuf" -> {
                    int idx = 1;
                    while (idx < current.size()) {
                        String t = current.get(idx);
                        if ("--".equals(t)) {
                            idx++;
                            break;
                        }
                        if (Set.of("-i", "-o", "-e").contains(t)) {
                            idx += 2;
                            continue;
                        }
                        if (t.startsWith("-")) {
                            idx++;
                            continue;
                        }
                        break;
                    }
                    nextIdx = idx;
                }
                default -> {
                    return new Unwrapped(current, null, viaXargs, List.copyOf(chdirs), List.copyOf(xargsArgFiles));
                }
            }
            if (nextIdx <= 0 || nextIdx >= current.size()) {
                return new Unwrapped(current, null, viaXargs, List.copyOf(chdirs), List.copyOf(xargsArgFiles));
            }
            current = List.copyOf(current.subList(nextIdx, current.size()));
        }
        return new Unwrapped(current, null, viaXargs, List.copyOf(chdirs), List.copyOf(xargsArgFiles));
    }

    private static int skipDoubleDash(List<String> tokens, int start) {
        return start < tokens.size() && "--".equals(tokens.get(start)) ? start + 1 : start;
    }

    private static Unwrapped unwrapXargs(List<String> tokens) {
        int idx = 1;
        List<String> argFiles = new ArrayList<>();
        while (idx < tokens.size()) {
            String t = tokens.get(idx);
            if ("--".equals(t)) {
                idx++;
                break;
            }
            if (t.startsWith("--")) {
                if ("--arg-file".equals(t)) {
                    if (idx + 1 >= tokens.size()) {
                        return Unwrapped.error("xargs --arg-file 缺少文件路径参数");
                    }
                    argFiles.add(tokens.get(idx + 1));
                    idx += 2;
                    continue;
                }
                if (t.startsWith("--arg-file=")) {
                    argFiles.add(t.substring("--arg-file=".length()));
                    idx++;
                    continue;
                }
                if (Set.of("--max-args", "--max-procs", "--max-lines", "--replace", "--delimiter", "--eof",
                    "--max-chars", "--process-slot-var").contains(t)) {
                    idx += 2;
                    continue;
                }
                idx++;
                continue;
            }
            if (t.startsWith("-") && t.length() > 1) {
                boolean consumesNext = false;
                boolean argFileNext = false;
                for (int c = 1; c < t.length(); c++) {
                    char opt = t.charAt(c);
                    if ("nPLIJdEsaRS".indexOf(opt) >= 0) {
                        if (c + 1 == t.length()) {
                            consumesNext = true;
                            argFileNext = opt == 'a';
                        } else if (opt == 'a') {
                            argFiles.add(t.substring(c + 1));
                        }
                        break;
                    }
                    if (opt == 'e') {
                        break;
                    }
                }
                if (argFileNext) {
                    if (idx + 1 >= tokens.size()) {
                        return Unwrapped.error("xargs -a 缺少文件路径参数");
                    }
                    argFiles.add(tokens.get(idx + 1));
                }
                idx += consumesNext ? 2 : 1;
                continue;
            }
            break;
        }
        if (idx >= tokens.size()) {
            return new Unwrapped(tokens, null, false, List.of(), List.copyOf(argFiles));
        }
        return new Unwrapped(List.copyOf(tokens.subList(idx, tokens.size())), null, true, List.of(),
            List.copyOf(argFiles));
    }

    private static Unwrapped unwrapEnv(List<String> tokens) {
        int idx = 1;
        List<String> chdirs = new ArrayList<>();
        while (idx < tokens.size()) {
            String t = tokens.get(idx);
            if ("--".equals(t)) {
                idx++;
                break;
            }
            if ("-S".equals(t) || t.startsWith("-S") && t.length() > 2 || "--split-string".equals(t)
                || t.startsWith("--split-string=")) {
                return Unwrapped.error("禁止通过 env -S/--split-string 二次拆分执行命令");
            }
            if ("-C".equals(t) || "--chdir".equals(t)) {
                if (idx + 1 >= tokens.size()) {
                    return Unwrapped.error("env " + t + " 缺少目录参数");
                }
                chdirs.add(tokens.get(idx + 1));
                idx += 2;
                continue;
            }
            if (t.startsWith("-C") && t.length() > 2) {
                chdirs.add(t.substring(2));
                idx++;
                continue;
            }
            if (t.startsWith("--chdir=")) {
                chdirs.add(t.substring("--chdir=".length()));
                idx++;
                continue;
            }
            if (Set.of("-u", "--unset", "--block-signal", "--default-signal", "--ignore-signal").contains(t)) {
                idx += 2;
                continue;
            }
            if (t.startsWith("-") && t.length() > 1) {
                idx++;
                continue;
            }
            int eq = t.indexOf('=');
            if (eq > 0 && t.substring(0, eq).matches("[A-Za-z_][A-Za-z0-9_]*")) {
                String problem = unsafeEnv(t.substring(0, eq));
                if (problem != null) {
                    return Unwrapped.error(problem);
                }
                idx++;
                continue;
            }
            break;
        }
        if (idx >= tokens.size()) {
            return new Unwrapped(tokens, null, false, List.copyOf(chdirs), List.of());
        }
        return new Unwrapped(List.copyOf(tokens.subList(idx, tokens.size())), null, false, List.copyOf(chdirs),
            List.of());
    }

    /** 校验 {@code env -C/--chdir} 目录链必须全部落在工作区内，并返回最终生效的工作目录。 */
    static ChdirResolution resolveEnvChdirs(List<String> chdirs, Path baseWorkdir, PathValidator paths,
        Map<String, List<String>> bindings) {
        Path current = baseWorkdir;
        if (chdirs == null || chdirs.isEmpty()) {
            return new ChdirResolution(current, null);
        }
        for (String rawDir : chdirs) {
            if (rawDir == null || rawDir.isBlank()) {
                return new ChdirResolution(current, "env -C/--chdir 目录不能为空");
            }
            List<String> candidates;
            if (rawDir.indexOf('$') >= 0 || rawDir.indexOf('`') >= 0) {
                candidates = expandStaticVars(rawDir, bindings == null ? Map.of() : bindings);
                if (candidates == null || candidates.isEmpty()) {
                    return new ChdirResolution(current, "env -C/--chdir 禁止使用未静态绑定的动态目录：" + rawDir);
                }
            } else {
                candidates = List.of(rawDir);
            }
            Path nextDir = current;
            for (String candidate : candidates) {
                if (candidate.isBlank() || candidate.startsWith("~")) {
                    return new ChdirResolution(current, "env -C/--chdir 目录必须在工作区内：" + candidate);
                }
                try {
                    Path resolved = paths.resolve(current.resolve(candidate).toString());
                    if (Files.exists(resolved) && !Files.isDirectory(resolved)) {
                        return new ChdirResolution(current, "env -C/--chdir 目标不是目录：" + candidate);
                    }
                    nextDir = resolved;
                } catch (RuntimeException e) {
                    return new ChdirResolution(current, "env -C/--chdir 目录必须在工作区内：" + candidate);
                }
            }
            current = nextDir;
        }
        return new ChdirResolution(current, null);
    }

    /** 校验 {@code xargs} 的输入文件与解包后的内层命令：禁止向删除/提权/杀进程/eval/写文件传入动态 stdin，并防路径逃逸。 */
    static String checkXargs(Unwrapped unwrapped, Path workdir, PathValidator paths,
        List<List<String>> priorPipelineCommands) {
        if (unwrapped == null) {
            return null;
        }
        String argFileErr = validateXargsArgFiles(unwrapped.xargsArgFiles(), workdir, paths);
        if (argFileErr != null || !unwrapped.viaXargs() || unwrapped.tokens().isEmpty()) {
            return argFileErr;
        }
        String innerErr = validateXargsInnerCommand(unwrapped.tokens());
        if (innerErr != null) {
            return innerErr;
        }
        String innerLeaf = leaf(unwrapped.tokens().getFirst());
        if (!PATH_CHECKED.contains(innerLeaf)) {
            return null;
        }
        return validateXargsPipelineProducers(innerLeaf, !unwrapped.xargsArgFiles().isEmpty(), priorPipelineCommands,
            workdir, paths);
    }

    private static String validateXargsArgFiles(List<String> argFiles, Path workdir, PathValidator paths) {
        for (String argFile : argFiles) {
            if (argFile == null || argFile.isBlank() || argFile.startsWith("~")) {
                return "xargs -a/--arg-file 路径必须在工作区内：" + argFile;
            }
            if (SensitiveFileGuard.isSensitivePath(argFile)) {
                return "禁止通过 xargs -a/--arg-file 读取疑似敏感凭据文件：" + argFile;
            }
            try {
                paths.resolve(workdir.resolve(argFile).toString());
            } catch (RuntimeException e) {
                return "xargs -a/--arg-file 路径必须在工作区内：" + argFile;
            }
        }
        return null;
    }

    private static String validateXargsInnerCommand(List<String> tokens) {
        String innerLeaf = leaf(tokens.getFirst());
        if (XARGS_ALWAYS_BLOCKED.contains(innerLeaf)) {
            return "禁止通过 xargs 将动态输入传递给高危或变更命令：" + innerLeaf;
        }
        if ("sed".equals(innerLeaf) && tokens.stream().skip(1).anyMatch(t -> "-i".equals(t) || t.startsWith("-i"))) {
            return "禁止通过 xargs 执行原地修改 sed -i";
        }
        return null;
    }

    private static String validateXargsPipelineProducers(String innerLeaf, boolean hasArgFile,
        List<List<String>> priorPipelineCommands, Path workdir, PathValidator paths) {
        boolean hasTrustedProducer = hasArgFile;
        if (priorPipelineCommands != null) {
            for (List<String> prior : priorPipelineCommands) {
                if (prior == null || prior.isEmpty()) {
                    continue;
                }
                String priorLeaf = leaf(prior.getFirst());
                hasTrustedProducer |= XARGS_TRUSTED_PATH_PRODUCERS.contains(priorLeaf);
                if ("echo".equals(priorLeaf) || "printf".equals(priorLeaf)) {
                    String err = validateXargsEchoArgs(innerLeaf, prior, workdir, paths);
                    if (err != null) {
                        return err;
                    }
                }
            }
        }
        return hasTrustedProducer ? null : "xargs 将动态输入传给 " + innerLeaf + " 仅允许接在工作区内路径生成器（find/git/rg/grep/ls）之后";
    }

    private static final Set<String> SAFE_PATH_ENTRIES = Set.of("$java_home/bin", "${java_home}/bin",
        "$home/.cargo/bin", "~/.cargo/bin", "$home/.local/bin", "~/.local/bin", "$home/go/bin", "$gopath/bin",
        "$nvm_bin", "$pwd/node_modules/.bin", "${pwd}/node_modules/.bin", "./node_modules/.bin", "node_modules/.bin",
        "$pwd/.venv/bin", "${pwd}/.venv/bin", ".venv/bin", "./.venv/bin", ".venv/scripts", "./.venv/scripts",
        "venv/bin", "./venv/bin", "$pwd/bin", "${pwd}/bin", "./bin", "$home/.pyenv/shims", "~/.pyenv/shims",
        "$home/.mise/shims", "~/.mise/shims", "$home/.asdf/shims", "~/.asdf/shims", "$home/.volta/bin", "~/.volta/bin",
        "$home/.fnm/current/bin", "~/.fnm/current/bin", "$home/.bun/bin", "~/.bun/bin", "$home/.deno/bin",
        "~/.deno/bin", "$home/.pnpm", "~/.pnpm", "$home/.local/share/pnpm", "~/.local/share/pnpm", "/opt/homebrew/bin",
        "/opt/homebrew/sbin", "/usr/local/bin", "/usr/local/sbin", "/usr/bin", "/bin");
    private static final Set<String> PRESERVING_PATH_REFS = Set.of("$path", "${path}", "$env:path");
    private static final Pattern SAFE_TOOLCHAIN_PATH_PATTERN =
        Pattern.compile("^(?:/opt/homebrew/opt/[a-z0-9@._+-]+/s?bin|/usr/local/opt/[a-z0-9@._+-]+/s?bin|"
            + "(?:~|\\$home|\\$\\{home\\})/\\.nvm/versions/node/[a-z0-9._-]+/bin|"
            + "(?:~|\\$home|\\$\\{home\\})/\\.sdkman/candidates/[a-z0-9._-]+/[a-z0-9._-]+/bin|"
            + "(?:~|\\$home|\\$\\{home\\})/\\.local/share/mise/installs/[a-z0-9._/-]+/bin|"
            + "(?:~|\\$home|\\$\\{home\\})/\\.pyenv/versions/[a-z0-9._-]+/bin|"
            + "(?:~|\\$home|\\$\\{home\\})/\\.rustup/toolchains/[a-z0-9._-]+/bin)$");
    private static final Set<String> SEARCH_VALUE_FLAGS =
        Set.of("-A", "-B", "-C", "-m", "--max-count", "--after-context", "--before-context", "--context", "-g",
            "--glob", "--iglob", "-t", "--type", "-T", "--type-not");
    private static final Set<String> CD_FLAGS = Set.of("-L", "-P", "-e", "-@");
    private static final Set<String> POSIX_SHELLS = Set.of("sh", "bash", "zsh", "dash", "fish");

    static boolean isSafePathUpdate(String rawValue, Path workdir, PathValidator paths) {
        if (rawValue == null || rawValue.isBlank() || rawValue.contains("$(") || rawValue.contains("`")) {
            return false;
        }
        String sep = rawValue.contains(";") && !rawValue.contains(":") ? ";" : ":";
        boolean preservesPath = false;
        for (String part : rawValue.split(Pattern.quote(sep), -1)) {
            String rawEntry = CommandRiskGuard.stripQuotes(part);
            String cleaned = stripTrailingSlashes(rawEntry.replace('\\', '/').toLowerCase(Locale.ROOT));
            if (PRESERVING_PATH_REFS.contains(cleaned)) {
                preservesPath = true;
            } else if (cleaned.isEmpty() || (!SAFE_PATH_ENTRIES.contains(cleaned)
                && !isSafeToolchainOrWorkspacePathEntry(rawEntry, cleaned, workdir, paths))) {
                return false;
            }
        }
        return preservesPath;
    }

    private static String stripTrailingSlashes(String value) {
        String s = value;
        while (s.endsWith("/") && s.length() > 1) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static boolean isSafeToolchainOrWorkspacePathEntry(String rawEntry, String lowerNormalized, Path workdir,
        PathValidator paths) {
        if (lowerNormalized.contains("..")) {
            return false;
        }
        if (SAFE_TOOLCHAIN_PATH_PATTERN.matcher(lowerNormalized).matches()) {
            return true;
        }
        if (workdir == null || paths == null) {
            return false;
        }
        String candidate = stripPwdPrefix(rawEntry);
        if (candidate == null) {
            return false;
        }
        try {
            paths.resolve(workdir.resolve(candidate).toString());
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String stripPwdPrefix(String rawEntry) {
        if (rawEntry.startsWith("$PWD/")) {
            return rawEntry.substring("$PWD/".length());
        }
        if (rawEntry.startsWith("${PWD}/")) {
            return rawEntry.substring("${PWD}/".length());
        }
        return rawEntry.indexOf('$') >= 0 || rawEntry.startsWith("~") ? null : rawEntry;
    }

    /** 提取 {@code cd [--|-L|-P] <dir>} 中目标目录的索引；非法形态返回 -1。 */
    static int extractCdTargetIndex(List<String> argv) {
        if (argv == null || argv.size() < 2) {
            return -1;
        }
        int i = 1;
        while (i < argv.size()) {
            String tok = argv.get(i);
            if ("--".equals(tok)) {
                i++;
                break;
            }
            if (!CD_FLAGS.contains(tok)) {
                break;
            }
            i++;
        }
        return i == argv.size() - 1 ? i : -1;
    }

    /** 标记 grep/rg/jq/sed/awk 中属于正则、过滤表达式或内联变量值的非路径参数索引，避免误拦。 */
    static boolean[] nonPathExpressionMask(String leaf, List<String> tokens) {
        boolean[] mask = new boolean[tokens.size()];
        if (Set.of("grep", "egrep", "fgrep", "rg").contains(leaf)) {
            markSearchExpressionArgs(tokens, mask);
        } else if ("jq".equals(leaf)) {
            markJqExpressionArgs(tokens, mask);
        } else if ("sed".equals(leaf)) {
            markSedExpressionArgs(tokens, mask);
        } else if ("awk".equals(leaf)) {
            markAwkExpressionArgs(tokens, mask);
        }
        return mask;
    }

    private static void markSearchExpressionArgs(List<String> tokens, boolean[] mask) {
        boolean explicit = markValuedFlags(tokens, mask, Set.of("-e", "--regexp"), SEARCH_VALUE_FLAGS, Set.of());
        explicit |= tokens.stream().anyMatch(
            t -> t.startsWith("--regexp=") || "-f".equals(t) || t.startsWith("--file") || "--files".equals(t));
        markFirstPositionalIf(!explicit, tokens, mask, SEARCH_VALUE_FLAGS, Set.of());
    }

    private static void markJqExpressionArgs(List<String> tokens, boolean[] mask) {
        boolean explicit =
            tokens.stream().anyMatch(t -> "-f".equals(t) || "--from-file".equals(t) || t.startsWith("--from-file="));
        markValuedFlags(tokens, mask, Set.of(), Set.of("--indent"), Set.of("--arg", "--argjson"));
        markFirstPositionalIf(!explicit, tokens, mask, Set.of("--indent", "-L"), Set.of("--arg", "--argjson"));
    }

    private static void markSedExpressionArgs(List<String> tokens, boolean[] mask) {
        boolean explicit = markValuedFlags(tokens, mask, Set.of("-e", "--expression"), Set.of(), Set.of());
        explicit |=
            tokens.stream().anyMatch(t -> t.startsWith("--expression=") || "-f".equals(t) || t.startsWith("--file"));
        markFirstPositionalIf(!explicit, tokens, mask, Set.of(), Set.of());
    }

    private static void markAwkExpressionArgs(List<String> tokens, boolean[] mask) {
        boolean explicit = tokens.stream().anyMatch(t -> "-f".equals(t) || t.startsWith("--file"));
        markValuedFlags(tokens, mask, Set.of(), Set.of("-v", "-F"), Set.of());
        markFirstPositionalIf(!explicit, tokens, mask, Set.of("-v", "-F"), Set.of());
    }

    private static boolean markValuedFlags(List<String> tokens, boolean[] mask, Set<String> exprOneFlags,
        Set<String> otherOneFlags, Set<String> twoFlags) {
        boolean sawExprFlag = false;
        int skip = 0;
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (skip > 0) {
                mask[i] = true;
                skip--;
                continue;
            }
            if (exprOneFlags.contains(tok)) {
                sawExprFlag = true;
                skip = 1;
            } else if (twoFlags.contains(tok)) {
                skip = 2;
            } else if (otherOneFlags.contains(tok)) {
                skip = 1;
            }
        }
        return sawExprFlag;
    }

    private static void markFirstPositionalIf(boolean condition, List<String> tokens, boolean[] mask,
        Set<String> skipOne, Set<String> skipTwo) {
        if (!condition) {
            return;
        }
        int skip = 0;
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (skip > 0) {
                skip--;
                continue;
            }
            if ("--".equals(tok)) {
                if (i + 1 < tokens.size()) {
                    mask[i + 1] = true;
                }
                return;
            }
            if (skipTwo.contains(tok)) {
                skip = 2;
            } else if (skipOne.contains(tok)) {
                skip = 1;
            } else if (!tok.startsWith("-")) {
                mask[i] = true;
                return;
            }
        }
    }

    record InlineRuntimeMatch(int tokenIndex, String script) {
    }

    record InlineShellExtract(String script, boolean invalidEncoded) {
        static final InlineShellExtract EMPTY = new InlineShellExtract(null, false);
    }

    static InlineRuntimeMatch extractInlineRuntimeScript(List<String> tokens) {
        if (tokens == null || tokens.size() < 2) {
            return null;
        }
        String executable = leaf(tokens.getFirst());
        Set<String> flags = runtimeScriptFlags(executable);
        if (flags.isEmpty()) {
            return null;
        }
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("--".equals(tok)) {
                break;
            }
            if (flags.contains(tok)) {
                return i + 1 < tokens.size() ? new InlineRuntimeMatch(i + 1, tokens.get(i + 1)) : null;
            }
            String attached = extractAttachedRuntimeScript(executable, flags, tok);
            if (attached != null) {
                return new InlineRuntimeMatch(i, attached);
            }
        }
        return null;
    }

    private static Set<String> runtimeScriptFlags(String executable) {
        return switch (executable) {
            case "python", "python3" -> Set.of("-c");
            case "node" -> Set.of("-e", "--eval", "-p", "--print");
            case "ruby", "perl" -> Set.of("-e", "-E");
            case "php" -> Set.of("-r");
            default -> Set.of();
        };
    }

    private static String extractAttachedRuntimeScript(String executable, Set<String> flags, String tok) {
        for (String flag : flags) {
            if (flag.startsWith("--")) {
                if (tok.startsWith(flag + "=")) {
                    return tok.substring(flag.length() + 1);
                }
            } else if (tok.startsWith(flag) && tok.length() > flag.length()) {
                String rest = tok.substring(flag.length());
                return "node".equals(executable) && rest.startsWith("=") ? rest.substring(1) : rest;
            }
        }
        return null;
    }

    static InlineShellExtract extractInlineShellScript(List<String> tokens) {
        if (tokens == null || tokens.size() < 2) {
            return InlineShellExtract.EMPTY;
        }
        String executable = leaf(tokens.getFirst());
        if (POSIX_SHELLS.contains(executable)) {
            return extractPosixShellScript(tokens);
        }
        if ("powershell".equals(executable) || "pwsh".equals(executable)) {
            return extractPowerShellScript(tokens);
        }
        if ("cmd".equals(executable)) {
            return extractCmdShellScript(tokens);
        }
        return InlineShellExtract.EMPTY;
    }

    private static InlineShellExtract extractPosixShellScript(List<String> tokens) {
        int i = 1;
        boolean sawCommandFlag = false;
        while (i < tokens.size()) {
            String tok = tokens.get(i);
            String lower = tok.toLowerCase(Locale.ROOT);
            if ("--".equals(tok)) {
                i++;
                break;
            }
            if ("-o".equals(lower) || "+o".equals(lower)) {
                i += 2;
                continue;
            }
            if ("-c".equals(lower) || isPosixMergedCommandFlag(lower)) {
                sawCommandFlag = true;
                i++;
                continue;
            }
            if (!tok.startsWith("-") && !tok.startsWith("+")) {
                break;
            }
            i++;
        }
        return sawCommandFlag && i < tokens.size() ? new InlineShellExtract(tokens.get(i), false)
            : InlineShellExtract.EMPTY;
    }

    private static InlineShellExtract extractPowerShellScript(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String flag = tokens.get(i).toLowerCase(Locale.ROOT);
            if (flag.length() >= 2 && "-command".startsWith(flag)) {
                return i + 1 < tokens.size() ? new InlineShellExtract(tokens.get(i + 1), false)
                    : InlineShellExtract.EMPTY;
            }
            if ("-ec".equals(flag) || (flag.length() >= 2 && "-encodedcommand".startsWith(flag))) {
                if (i + 1 >= tokens.size()) {
                    return new InlineShellExtract(null, true);
                }
                String decoded = decodePowerShellEncodedCommand(tokens.get(i + 1));
                return decoded == null ? new InlineShellExtract(null, true) : new InlineShellExtract(decoded, false);
            }
        }
        return InlineShellExtract.EMPTY;
    }

    private static InlineShellExtract extractCmdShellScript(List<String> tokens) {
        for (int i = 1; i < tokens.size() - 1; i++) {
            String flag = tokens.get(i).toLowerCase(Locale.ROOT);
            if ("/c".equals(flag) || "/k".equals(flag)) {
                return new InlineShellExtract(tokens.get(i + 1), false);
            }
        }
        return InlineShellExtract.EMPTY;
    }

    private static boolean isPosixMergedCommandFlag(String flag) {
        if (flag.length() < 3 || flag.charAt(0) != '-' || flag.charAt(1) == '-' || flag.indexOf('c', 1) < 0) {
            return false;
        }
        for (int i = 1; i < flag.length(); i++) {
            char ch = flag.charAt(i);
            if (ch < 'a' || ch > 'z') {
                return false;
            }
        }
        return true;
    }

    static String decodePowerShellEncodedCommand(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return null;
        }
        String cleaned = CommandRiskGuard.stripQuotes(encoded).replaceAll("\\s+", "");
        if (cleaned.isEmpty() || cleaned.length() % 4 != 0) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(cleaned);
            if (raw.length == 0 || raw.length % 2 != 0) {
                return null;
            }
            String decoded = new String(raw, StandardCharsets.UTF_16LE);
            return decoded.indexOf('\0') >= 0 ? null : decoded;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String validateXargsEchoArgs(String innerLeaf, List<String> echoTokens, Path workdir,
        PathValidator paths) {
        int start = 1;
        String head = leaf(echoTokens.getFirst());
        while (start < echoTokens.size() && "echo".equals(head) && echoTokens.get(start).matches("-[neE]+")) {
            start++;
        }
        if ("printf".equals(head) && start < echoTokens.size() && echoTokens.get(start).contains("%")) {
            start++;
        }
        for (int i = start; i < echoTokens.size(); i++) {
            String raw = CommandRiskGuard.stripQuotes(echoTokens.get(i));
            for (String part : raw.split("[\\s\\u0000]+")) {
                if (part.isEmpty()) {
                    continue;
                }
                if (part.indexOf('$') >= 0 || part.indexOf('`') >= 0 || part.startsWith("~")) {
                    return "禁止通过 xargs 向 " + innerLeaf + " 传递动态或工作区外路径：" + part;
                }
                if (SensitiveFileGuard.isSensitivePath(part)) {
                    return "禁止通过 xargs 向 " + innerLeaf + " 传递疑似敏感凭据文件：" + part;
                }
                try {
                    paths.resolve(workdir.resolve(part).toString());
                } catch (RuntimeException e) {
                    return "禁止通过 xargs 向 " + innerLeaf + " 传递工作区外路径：" + part;
                }
            }
        }
        return null;
    }

    static final int MAX_STATIC_EXPANDED = 32;
    private static final Pattern SHELL_VAR_REF =
        Pattern.compile("\\$(?:\\{([A-Za-z_][A-Za-z0-9_]*)\\}|([A-Za-z_][A-Za-z0-9_]*))");

    static List<String> expandStaticVars(String raw, Map<String, List<String>> bindings) {
        if (raw == null || raw.contains("$(") || raw.contains("`")) {
            return null;
        }
        Matcher matcher = SHELL_VAR_REF.matcher(raw);
        List<String> current = List.of("");
        int lastEnd = 0;
        while (matcher.find()) {
            List<String> values = bindings.get(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
            if (values == null || values.isEmpty()) {
                return null;
            }
            current = appendExpanded(current, raw.substring(lastEnd, matcher.start()), values);
            if (current == null) {
                return null;
            }
            lastEnd = matcher.end();
        }
        String tail = raw.substring(lastEnd);
        List<String> done = new ArrayList<>(current.size());
        for (String item : current) {
            if (hasDynamicSyntax(item + tail)) {
                return null;
            }
            done.add(item + tail);
        }
        return done;
    }

    private static List<String> appendExpanded(List<String> prefixes, String literal, List<String> values) {
        List<String> next = new ArrayList<>();
        for (String prefix : prefixes) {
            for (String val : values) {
                if (hasDynamicSyntax(val) || next.size() >= MAX_STATIC_EXPANDED) {
                    return null;
                }
                next.add(prefix + literal + val);
            }
        }
        return next;
    }

    static boolean hasDynamicSyntax(String value) {
        return value != null && (value.indexOf('$') >= 0 || value.indexOf('`') >= 0);
    }

    /** 提权、删根目录/家目录/工作区根与越界删除先拒绝，错误原因对着具体动作，不提命令名单。 */
    static String blocked(List<String> tokens, Path workdir, PathValidator paths) {
        return blocked(tokens, workdir, paths, null);
    }

    static String blocked(List<String> tokens, Path workdir, PathValidator paths, String stdinText) {
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        String executable = leaf(tokens.getFirst());
        if (Set.of("sudo", "su", "doas", "pkexec", "runas", "gsudo").contains(executable)) {
            return "禁止提权，请在工作区内直接运行命令";
        }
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
