package com.pilot.core.tool.command;

import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.exec.OsSandbox;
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
        "stat", "file", "du", "diff", "sort", "uniq", "which", "echo", "jq", "ps", "dirname", "basename",
        // 端口/进程观察：用于发现端口占用、确认自己启动的后台任务，不负责杀进程。
        "netstat", "lsof", "ss", "tasklist");
    /** 会写文件的基础工具：变更由命令前后快照追踪，路径同样限定在工作区内。 */
    static final Set<String> FILE_MUTATORS = Set.of("mkdir", "touch", "cp", "mv");
    /** 构建、测试、运行时与本机服务探测。 */
    static final Set<String> DEVELOPMENT = Set.of("mvn", "mvnw", "gradle", "gradlew", "git", "java", "javac", "node",
        "npm", "npx", "pnpm", "yarn", "bun", "deno", "python", "python3", "pip", "pip3", "uv", "pytest", "ruby",
        "bundle", "php", "composer", "dotnet", "go", "cargo", "rustc", "tsc", "make", "cmake", "ctest", "curl");

    static final Set<String> GIT_READONLY = Set.of("status", "diff", "log", "show", "branch", "rev-parse", "ls-files",
        "describe", "blame", "remote", "shortlog", "ls-tree", "cat-file", "rev-list", "grep");
    static final Set<String> GIT_WRITE = Set.of("add", "commit");
    /**
     * 会改仓库或远程，但按 Codex 不算危险命令。完全放行时直接执行；
     * 逐次批准和自动改文件仍把它们当普通命令审批。
     */
    static final Set<String> GIT_MUTATING = Set.of("push", "reset", "clean", "checkout", "switch", "restore", "rebase",
        "merge", "pull", "fetch", "stash", "tag", "cherry-pick", "revert");
    static final Set<String> INSPECTION_FLAGS =
        Set.of("-v", "--version", "-version", "version", "-h", "--help", "help");
    private static final Set<String> INSPECTION_FLAG_DASHED_TOOLS =
        Set.of("git", "java", "javac", "mvn", "gradle", "node", "npm", "npx", "pnpm", "yarn", "bun", "deno", "python",
            "python3", "pip", "pip3", "pipx", "uv", "pytest", "ruby", "bundle", "php", "composer", "dotnet", "go",
            "cargo", "rustc", "tsc", "make", "cmake", "ctest", "brew", "winget", "choco", "scoop");
    private static final Set<String> INSPECTION_SUBCOMMAND_TOOLS =
        Set.of("git", "mvn", "gradle", "npm", "pnpm", "yarn", "bun", "deno", "pip", "pip3", "pipx", "uv", "bundle",
            "composer", "dotnet", "go", "cargo", "rustc", "brew", "winget", "choco", "scoop");
    private static final Set<String> BREW_MUTATING = Set.of("install", "reinstall", "upgrade", "uninstall", "remove",
        "rm", "tap", "untap", "update", "link", "unlink", "cleanup", "services", "cask", "pin", "unpin");
    private static final Set<String> WINDOWS_PKG_MUTATING = Set.of("install", "upgrade", "uninstall", "remove",
        "update", "reinstall", "bucket", "source", "pin", "unpin", "cleanup", "import");
    private static final Set<String> LINUX_PKG_MUTATING = Set.of("install", "reinstall", "upgrade", "dist-upgrade",
        "full-upgrade", "update", "remove", "purge", "autoremove", "add", "del", "refresh", "dup", "in", "rm");
    private static final Set<String> PIPX_MUTATING = Set.of("install", "reinstall", "reinstall-all", "upgrade",
        "upgrade-all", "uninstall", "uninstall-all", "inject", "uninject");
    private static final Set<String> BLOCKED_PREFIX_ENV = Set.of("PATH", "PATHEXT", "HOME", "USERPROFILE", "HOMEDRIVE",
        "HOMEPATH", "XDG_CONFIG_HOME", "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NO_PROXY", "SSL_CERT_FILE",
        "SSL_CERT_DIR", "NODE_EXTRA_CA_CERTS", "IFS", "BASH_ENV", "ENV", "ZDOTDIR", "CDPATH", "FPATH", "SHELLOPTS",
        "BASHOPTS", "PS4", "LD_PRELOAD", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "MAVEN_OPTS",
        "GRADLE_OPTS", "NODE_OPTIONS", "NODE_PATH", "PYTHONSTARTUP", "PYTHONHOME", "CARGO_HOME", "RUSTC_WRAPPER",
        "MAKEFLAGS", "PERL5OPT", "PERL5LIB", "RUBYOPT", "RUBYLIB", "PHPRC", "GIT_CONFIG_GLOBAL", "GIT_CONFIG_SYSTEM",
        "GIT_CONFIG_PARAMETERS", "GIT_CONFIG_COUNT", "GIT_SSH_COMMAND", "GIT_SSH", "GIT_EXEC_PATH", "GIT_TEMPLATE_DIR",
        "GIT_EXTERNAL_DIFF", "GIT_PAGER", "GIT_ASKPASS", "SSH_ASKPASS", "EDITOR", "VISUAL", "BROWSER");

    static boolean isBlockedPrefixEnv(String name) {
        return name != null && BLOCKED_PREFIX_ENV.contains(name.strip().toUpperCase(Locale.ROOT));
    }

    /** 要做路径检查的工具；echo / which / pwd 的参数不是路径。 */
    private static final Set<String> PATH_CHECKED = Set.of("ls", "cat", "head", "tail", "wc", "rg", "grep", "find",
        "tree", "stat", "file", "du", "diff", "sort", "uniq", "jq", "mkdir", "touch", "cp", "mv");
    private static final Set<String> FIND_EXECUTING =
        Set.of("-exec", "-execdir", "-ok", "-okdir", "-delete", "-fprint", "-fprint0", "-fprintf", "-fls");
    private static final Set<String> GIT_BRANCH_READ_FLAGS =
        Set.of("-a", "--all", "-r", "--remotes", "-v", "-vv", "--verbose", "--show-current", "--list", "-l",
            "--no-color", "--color", "--merged", "--no-merged", "--contains", "--no-contains", "--sort");
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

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
                if (tokens.subList(1, tokens.size()).stream().filter(token -> !token.startsWith("-")).count() > 1) {
                    return "uniq 只接受一个输入文件（第二个位置参数会被当作输出文件写入）";
                }
            }
            case "curl" -> {
                String problem = curl(tokens);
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

    private static String pathProblem(List<String> tokens, Path workdir, PathValidator paths) {
        String executable = leaf(tokens.getFirst());
        boolean searchTool = executable.equals("grep") || executable.equals("rg");
        boolean jqTool = executable.equals("jq");
        // grep / rg 的第一个位置参数是正则，不是路径；用 -e/-f 给出模式时则全部位置参数都是路径
        boolean explicitPattern =
            searchTool && tokens.stream().anyMatch(token -> token.equals("-e") || token.equals("-f")
                || token.startsWith("--regexp") || token.startsWith("--file") || token.equals("--files"));
        boolean jqExplicitFilter = jqTool && tokens.stream()
            .anyMatch(token -> token.equals("-f") || token.equals("--from-file") || token.startsWith("--from-file="));
        boolean patternPending = (searchTool && !explicitPattern) || (jqTool && !jqExplicitFilter);
        boolean regexpValuePending = false;
        boolean pathValuePending = false;
        int skipValues = 0;
        boolean expression = false;
        boolean findSeenPath = false;
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (skipValues > 0) {
                skipValues--;
                continue;
            }
            if (pathValuePending) {
                pathValuePending = false;
                try {
                    paths.resolve(workdir.resolve(token).toString());
                } catch (RuntimeException e) {
                    return executable + " 的路径参数必须在工作区内：" + token;
                }
                continue;
            }
            if (regexpValuePending) {
                regexpValuePending = false;
                continue;
            }
            if (searchTool && (token.equals("-e") || token.equals("--regexp"))) {
                regexpValuePending = true;
                continue;
            }
            if (searchTool && (token.startsWith("--regexp=") || token.startsWith("-e") && token.length() > 2)) {
                continue;
            }
            if (jqTool) {
                if (token.equals("--arg") || token.equals("--argjson")) {
                    skipValues = 2;
                    continue;
                }
                if (token.equals("--rawfile") || token.equals("--slurpfile") || token.equals("--argfile")) {
                    skipValues = 1;
                    pathValuePending = true;
                    continue;
                }
                if (token.equals("-f") || token.equals("--from-file")) {
                    pathValuePending = true;
                    continue;
                }
                if (token.startsWith("--from-file=")) {
                    String value = token.substring("--from-file=".length());
                    try {
                        paths.resolve(workdir.resolve(value).toString());
                    } catch (RuntimeException e) {
                        return executable + " 的路径参数必须在工作区内：" + value;
                    }
                    continue;
                }
            }
            if (executable.equals("find")) {
                if (!findSeenPath && !expression) {
                    if (Set.of("-H", "-L", "-P").contains(token) || token.matches("-O[0-9]+")) {
                        continue;
                    }
                    if (token.equals("-D")) {
                        skipValues = 1;
                        continue;
                    }
                }
                if (token.startsWith("-") || token.equals("(") || token.equals("!")) {
                    expression = true;
                }
                if (expression) {
                    continue;
                }
                findSeenPath = true;
            }
            String value = null;
            if (token.startsWith("--") && token.contains("=")) {
                value = token.substring(token.indexOf('=') + 1);
            } else if (token.startsWith("-") && token.length() > 2 && token.charAt(1) != '-'
                && (token.charAt(2) == '/' || token.charAt(2) == '~')) {
                value = token.substring(2);
            } else if (!token.startsWith("-")) {
                if (patternPending) {
                    patternPending = false;
                    continue;
                }
                value = token;
            }
            if (value == null) {
                continue;
            }
            try {
                paths.resolve(workdir.resolve(value).toString());
            } catch (RuntimeException e) {
                return executable + " 的路径参数必须在工作区内：" + value;
            }
        }
        return null;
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
        if (executable.equals("git")) {
            int subIndex = CommandRiskGuard.gitSubcommandIndex(tokens);
            if (subIndex <= 0) {
                return false;
            }
            for (int i = 1; i < subIndex; i++) {
                String globalFlag = tokens.get(i);
                if (globalFlag.equals("-c") || globalFlag.equals("--config-env")
                    || globalFlag.startsWith("--config-env=") || globalFlag.equals("--exec-path")
                    || globalFlag.startsWith("--exec-path=") || globalFlag.equals("-p")
                    || globalFlag.equals("--paginate")) {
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
            default -> true;
        };
    }

    // ---- curl：只允许访问本机服务，用来验证开发服务器 ----

    private static final Set<String> CURL_BARE = Set.of("-s", "-S", "-i", "-I", "-v", "-f", "--silent", "--show-error",
        "--include", "--head", "--verbose", "--fail", "--compressed", "--fail-with-body");
    private static final Set<String> CURL_VALUED =
        Set.of("-m", "--max-time", "--connect-timeout", "-H", "--header", "-X", "--request", "-w", "--write-out", "-d",
            "--data", "--data-raw", "--data-binary", "--data-urlencode", "--json");

    /** 返回 curl 命令的拒绝原因；符合「只访问本机、不读写本地文件、不跟随重定向、不访问 Pilot 控制端口」时返回 null。 */
    static String curl(List<String> tokens) {
        boolean sawUrl = false;
        Set<Integer> protectedPorts = OsSandbox.protectedLocalPorts();
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (CURL_BARE.contains(token)) {
                continue;
            }
            if (token.startsWith("-") && !token.startsWith("--") && token.length() > 2
                && token.chars().skip(1).allMatch(ch -> "sSiIvf".indexOf(ch) >= 0)) {
                continue;
            }
            if (isCurlOutputOption(token)) {
                boolean separate = token.equals("-o") || token.equals("--output");
                String outputError = curlOutputError(token, tokens, separate ? ++i : i);
                if (outputError != null) {
                    return outputError;
                }
                continue;
            }
            if (CURL_VALUED.contains(token)) {
                if (++i >= tokens.size()) {
                    return token + " 缺少参数值";
                }
                String value = tokens.get(i);
                boolean data = token.startsWith("-d") || token.startsWith("--data") || token.equals("--json");
                if (data && value.startsWith("@")) {
                    return "不允许用 @文件 作为请求体，请把内容直接写在参数里";
                }
                continue;
            }
            if (token.startsWith("-")) {
                return "不支持选项 " + token + "（只开放访问本机服务所需的常用选项，不能读写本地文件、跟随重定向或使用代理）";
            }
            String host;
            int port;
            try {
                URI uri = URI.create(token.contains("://") ? token : "http://" + token);
                if (uri.getUserInfo() != null) {
                    return "URL 不能带用户信息";
                }
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if (!scheme.equals("http") && !scheme.equals("https")) {
                    return "只支持 http/https";
                }
                host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
                port = uri.getPort() > 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
            } catch (IllegalArgumentException e) {
                return "URL 格式不合法：" + token;
            }
            if (!LOOPBACK_HOSTS.contains(host)) {
                return "只允许访问本机地址（localhost / 127.0.0.1 / [::1]），外部网页请用 web_fetch：" + token;
            }
            if (protectedPorts.contains(port)) {
                return "禁止访问 Pilot 控制面或桌面调试端口（" + port + "）";
            }
            sawUrl = true;
        }
        return sawUrl ? null : "缺少 URL";
    }

    private static boolean isCurlOutputOption(String token) {
        return token.equals("-o") || token.equals("--output") || token.startsWith("--output=")
            || (token.startsWith("-o") && token.length() > 2);
    }

    private static String curlOutputError(String token, List<String> tokens, int valueIndex) {
        String value;
        if (token.equals("-o") || token.equals("--output")) {
            if (valueIndex >= tokens.size()) {
                return token + " 缺少参数值";
            }
            value = tokens.get(valueIndex);
        } else if (token.startsWith("--output=")) {
            value = token.substring("--output=".length());
        } else {
            value = token.substring(2);
        }
        return "/dev/null".equals(value) || "nul".equalsIgnoreCase(value) ? null
            : "选项 " + token + " 仅允许丢弃到 /dev/null 或 NUL，禁止写入本地文件：" + value;
    }

    private static boolean curlReadOnly(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (token.startsWith("-d") || token.startsWith("--data") || token.equals("--json")) {
                return false;
            }
            if (token.equals("-X") || token.equals("--request")) {
                String method = i + 1 < tokens.size() ? tokens.get(i + 1).toUpperCase(Locale.ROOT) : "";
                if (!method.equals("GET") && !method.equals("HEAD")) {
                    return false;
                }
            }
        }
        return true;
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
            || upper.startsWith("GIT_CONFIG_") || upper.startsWith("BASH_FUNC_") || upper.startsWith("PILOT_")) {
            return "禁止通过命令前缀覆盖或设置 " + name;
        }
        return null;
    }

    /** 命令包装器剥离结果（处理 env/nohup/nice/timeout/command/time/stdbuf/exec），确保内层命令与 env 赋值受同一套安全护栏约束。 */
    record Unwrapped(List<String> tokens, String error) {
        static Unwrapped error(String message) {
            return new Unwrapped(List.of(), message);
        }
    }

    static Unwrapped unwrapWrappers(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return new Unwrapped(List.of(), null);
        }
        List<String> current = tokens;
        for (int depth = 0; depth < 8 && !current.isEmpty(); depth++) {
            String exec = leaf(current.getFirst());
            int nextIdx = -1;
            switch (exec) {
                case "env" -> {
                    Unwrapped envResult = unwrapEnv(current);
                    if (envResult.error() != null) {
                        return envResult;
                    }
                    if (envResult.tokens().equals(current)) {
                        return new Unwrapped(current, null);
                    }
                    current = envResult.tokens();
                    continue;
                }
                case "nohup", "exec" -> nextIdx = skipDoubleDash(current, 1);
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
                        return new Unwrapped(current, null);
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
                    return new Unwrapped(current, null);
                }
            }
            if (nextIdx <= 0 || nextIdx >= current.size()) {
                return new Unwrapped(current, null);
            }
            current = List.copyOf(current.subList(nextIdx, current.size()));
        }
        return new Unwrapped(current, null);
    }

    private static int skipDoubleDash(List<String> tokens, int start) {
        return start < tokens.size() && "--".equals(tokens.get(start)) ? start + 1 : start;
    }

    private static Unwrapped unwrapEnv(List<String> tokens) {
        int idx = 1;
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
            if (Set.of("-u", "--unset", "-C", "--chdir", "--block-signal", "--default-signal", "--ignore-signal")
                .contains(t)) {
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
            return new Unwrapped(tokens, null);
        }
        return new Unwrapped(List.copyOf(tokens.subList(idx, tokens.size())), null);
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
        if (Set.of("sudo", "su", "doas", "pkexec", "runas").contains(executable)) {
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
