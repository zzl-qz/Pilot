package com.pilot.core.tool.command;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 命令只读白名单判定规则：识别查看类工具、安全版本/帮助探测、环境诊断与只读 Git/curl 形态
 */
final class CommandPolicyReadOnlyRules {

    private static final Set<String> INSPECTION_FLAG_DASHED_TOOLS = Set.of(
            "git", "gh", "java", "javac", "mvn", "gradle", "sbt", "bazel", "node", "npm", "npx", "pnpm", "yarn",
            "bun", "deno", "tsc", "biome", "eslint", "turbo", "nx", "python", "python3", "pip", "pip3", "pipx", "uv",
            "poetry", "pytest", "ruff", "mypy", "ruby", "bundle", "php", "composer", "dotnet", "go", "cargo", "rustc",
            "make", "cmake", "ctest", "meson", "ninja", "just", "gcc", "g++", "clang", "clang++", "swift", "swiftc",
            "xcodebuild", "flutter", "dart", "adb", "docker", "kubectl", "helm", "terraform", "sqlite3", "psql",
            "mysql", "redis-cli", "grpcurl", "protoc", "buf", "openssl", "brew", "winget", "choco", "scoop");
    private static final Set<String> INSPECTION_SUBCOMMAND_TOOLS = Set.of(
            "git", "gh", "mvn", "gradle", "bazel", "npm", "pnpm", "yarn", "bun", "deno", "pip", "pip3", "pipx", "uv",
            "poetry", "bundle", "composer", "dotnet", "go", "cargo", "rustc", "flutter", "dart", "docker", "kubectl",
            "helm", "terraform", "buf", "openssl", "brew", "winget", "choco", "scoop");
    private static final Set<String> GIT_BRANCH_READ_FLAGS = Set.of(
            "-a", "--all", "-r", "--remotes", "-v", "-vv", "--verbose", "--show-current", "--list", "-l",
            "--no-color", "--color", "--merged", "--no-merged", "--contains", "--no-contains", "--sort");
    private static final Set<String> SAFE_GIT_READONLY_CONFIG_KEYS = Set.of(
            "core.quotepath", "core.abbrev", "color.ui", "color.diff", "color.status", "color.branch", "color.log",
            "color.grep", "i18n.logoutputencoding", "i18n.commitencoding", "advice.detachedhead",
            "status.showuntrackedfiles", "status.short", "status.branch", "log.date", "log.decorate",
            "log.abbrevcommit", "diff.algorithm", "diff.noprefix", "diff.renames", "diff.mnemonicprefix",
            "diff.colormoved", "diff.statgraphwidth", "grep.linenumber", "grep.patterntype");
    private static final Set<String> VERSION_HELP_FLAGS = Set.of("--version", "-V", "--help", "-h");
    private static final Set<String> NODE_LIST_TOOLS = Set.of("npm", "pnpm", "yarn");

    private CommandPolicyReadOnlyRules() {
    }

    /**
     * 校验 {@code git -c key=value} 是否属于安全的只读显示配置键
     */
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

    /**
     * 判断命令段是否只读：不改文件、不改仓库状态、不触发网络写入或高危外发
     */
    static boolean readOnly(List<String> tokens) {
        if (CommandPolicy.confirms(tokens)) {
            return false;
        }
        String executable = CommandPolicy.leaf(tokens.getFirst());

        // 单参数版本或帮助探测（如 node -v / git --help）
        if (tokens.size() == 2 && CommandPolicy.INSPECTION_FLAGS.contains(tokens.get(1))) {
            return isSafeInspectionFlagCall(tokens.getFirst(), executable, tokens.get(1));
        }
        if (CommandPolicy.INSPECTION.contains(executable)) {
            return true;
        }

        // xargs 仅在非交互且解包后的内层命令同样只读时判为只读
        if ("xargs".equals(executable)) {
            if (tokens.stream().skip(1).anyMatch(t -> "-p".equals(t) || "--interactive".equals(t))) {
                return false;
            }
            CommandPolicy.Unwrapped unwrapped = CommandPolicy.unwrapWrappers(tokens);
            if (unwrapped.error() != null) {
                return false;
            }
            return !unwrapped.viaXargs() || readOnly(unwrapped.tokens());
        }

        if (isSafeReadOnlyDiagnostic(tokens, executable)) {
            return true;
        }
        if ("git".equals(executable)) {
            return isGitCommandReadOnly(tokens);
        }
        if ("curl".equals(executable)) {
            return CommandPolicy.curl(tokens) == null && CurlCommandPolicy.isReadOnly(tokens);
        }
        return false;
    }

    /**
     * 判断带单个版本/帮助标志的调用是否属于白名单工具的安全探测
     */
    static boolean isSafeInspectionFlagCall(String rawExecutable, String executable, String flag) {
        if (rawExecutable.contains("/") || rawExecutable.contains("\\")) {
            return false;
        }
        if (flag.startsWith("-")) {
            return CommandPolicy.INSPECTION.contains(executable) || INSPECTION_FLAG_DASHED_TOOLS.contains(executable);
        }
        return INSPECTION_SUBCOMMAND_TOOLS.contains(executable);
    }

    // 判断 git 命令是否只读：先排除危险全局选项（如 -c 注入 hook），再核对子命令和子命令参数
    private static boolean isGitCommandReadOnly(List<String> tokens) {
        int subIndex = CommandRiskGuard.gitSubcommandIndex(tokens);
        if (subIndex <= 0) {
            return false;
        }

        // 逐个排查子命令前的全局选项，禁止危险 -c 配置、外部 exec-path 与交互分页器
        for (int i = 1; i < subIndex; i++) {
            String globalFlag = tokens.get(i);
            if ("-c".equals(globalFlag) && (i + 1 >= subIndex || !isSafeReadOnlyGitConfig(tokens.get(i + 1)))) {
                return false;
            }
            if ("-c".equals(globalFlag)) {
                i++;
                continue;
            }
            if (globalFlag.startsWith("-c") && globalFlag.length() > 2
                    && !isSafeReadOnlyGitConfig(globalFlag.substring(2))) {
                return false;
            }
            if (globalFlag.startsWith("-c") && globalFlag.length() > 2) continue;
            if ("--config-env".equals(globalFlag) || globalFlag.startsWith("--config-env=")
                    || "--exec-path".equals(globalFlag) || globalFlag.startsWith("--exec-path=")
                    || "-p".equals(globalFlag) || "--paginate".equals(globalFlag)) {
                return false;
            }
        }
        return CommandPolicy.GIT_READONLY.contains(tokens.get(subIndex)) && isGitSubcommandReadOnly(tokens, subIndex);
    }

    /**
     * 识别不改文件、不执行任意脚本的安全环境诊断命令，使只读模式可核查工具链与依赖
     */
    private static boolean isSafeReadOnlyDiagnostic(List<String> tokens, String executable) {
        // 拒绝带路径的自定义可执行文件（如 ./pip / /tmp/env），只放行 PATH 上的标准工具名
        String rawHead = tokens.getFirst();
        if (rawHead.contains("/") || rawHead.contains("\\")) {
            return false;
        }

        // 逐类匹配只读环境检查：裸 env、command -v、python -m 只读模块、pip/uv/npm 依赖查看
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
        if (NODE_LIST_TOOLS.contains(executable)) {
            return tokens.size() >= 2 && Set.of("ls", "list").contains(tokens.get(1).toLowerCase(Locale.ROOT));
        }
        return false;
    }

    // 确认 command 只在做 -v/-V 命令位置查询，而不是借 command <cmd> 绕过包装器直接执行命令
    private static boolean isCommandLookupOnly(List<String> tokens) {
        boolean sawLookupFlag = false;

        // 只有明确看到 -v/-V 之后再出现目标名才算只读查询，带其他选项一律拒判只读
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

    // 放行 python -m site / pytest --version / pip list 等极少数只读模块诊断，防止执行任意模块代码
    private static boolean isSafePythonModuleDiagnostic(List<String> tokens) {
        if (tokens.size() < 3 || !"-m".equals(tokens.get(1))) {
            return false;
        }

        // 只白名单 site、pytest 版本/帮助、以及 pip 的版本/只读依赖查看
        String module = tokens.get(2).toLowerCase(Locale.ROOT);
        if ("site".equals(module)) {
            return tokens.size() == 3;
        }
        if ("pytest".equals(module)) {
            return tokens.size() == 4 && VERSION_HELP_FLAGS.contains(tokens.get(3));
        }
        if ("pip".equals(module)) {
            return (tokens.size() == 4 && VERSION_HELP_FLAGS.contains(tokens.get(3)))
                    || isSafePipReadSubcommand(tokens, 3);
        }
        return false;
    }

    // 判断 pip 子命令是否属于 list / freeze / show <pkg> 这类纯查包操作
    private static boolean isSafePipReadSubcommand(List<String> tokens, int subIndex) {
        if (subIndex >= tokens.size()) {
            return false;
        }
        String sub = tokens.get(subIndex).toLowerCase(Locale.ROOT);
        return "list".equals(sub) || "freeze".equals(sub) || ("show".equals(sub) && subIndex + 1 < tokens.size());
    }

    // 判断 uv 子命令是否为只读（uv pip list/freeze/show 或 uv python list）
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

    /**
     * 排除 Git 只读子命令中仍会写文件或越权访问的参数形态
     */
    private static boolean isGitSubcommandReadOnly(List<String> tokens, int subIndex) {
        String sub = tokens.get(subIndex);
        List<String> args = tokens.subList(subIndex + 1, tokens.size());

        // 拦掉 --no-index（会读仓库外任意文件）、--output（会写文件）以及拉起交互编辑器的选项
        for (String arg : args) {
            if ("--no-index".equals(arg) || "--output".equals(arg) || arg.startsWith("--output=")
                    || "-O".equals(arg) || arg.startsWith("--open-files-in-pager")) {
                return false;
            }
        }

        // branch / remote / symbolic-ref 既能查又能改，必须按各自参数形态把“建/改/删”排除掉
        return switch (sub) {
            case "branch" -> args.stream().allMatch(arg -> arg.startsWith("-")
                    ? GIT_BRANCH_READ_FLAGS.contains(arg) || arg.startsWith("--sort=") || arg.startsWith("--format=")
                    : args.contains("--list") || args.contains("-l") || args.contains("--contains")
                            || args.contains("--merged") || args.contains("--no-merged"));
            case "remote" -> args.isEmpty() || args.equals(List.of("-v"))
                    || (args.size() == 2 && ("show".equals(args.getFirst()) || "get-url".equals(args.getFirst())));
            case "symbolic-ref" -> isGitSymbolicRefReadOnly(args);
            default -> true;
        };
    }

    // git symbolic-ref 带 -d/-m 或给 2 个位置参数时会修改/删除 HEAD 引用，只放行单参数查询
    private static boolean isGitSymbolicRefReadOnly(List<String> args) {
        int positionals = 0;

        // 看到删除或写日志选项立即否决，位置参数超过 1 个说明在改写指向也否决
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
}
