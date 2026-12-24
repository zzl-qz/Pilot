package com.pilot.core.tool.command;

import com.pilot.core.workspace.PathValidator;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * 命令专属危险选项与 Git 路径参数校验器：拦截 find/rg/sort/tree/uniq 的执行或写文件选项，
 * 校验 git 全局路径与 --no-index 路径，并调度 {@link CommandPolicyPathScanner} 完成文件类工具路径边界扫描
 */
final class CommandPolicyArgumentValidator {

    static final Set<String> UNIQ_VALUED_FLAGS = Set.of(
            "-f", "-s", "-w", "--skip-fields", "--skip-chars", "--check-chars");

    private static final Set<String> FIND_EXECUTING = Set.of(
            "-exec", "-execdir", "-ok", "-okdir", "-delete", "-fprint", "-fprint0", "-fprintf", "-fls");
    private static final Set<String> GIT_NO_INDEX_VALUED_FLAGS = Set.of(
            "-e", "--regexp", "-U", "--unified", "-S", "-G", "-O", "--output", "--src-prefix", "--dst-prefix",
            "--line-prefix", "-A", "-B", "-C", "--max-depth");

    private CommandPolicyArgumentValidator() {
    }

    /**
     * 校验参数中的危险选项与工作区路径越界；通过时返回 null
     */
    static String arguments(List<String> tokens, Path workdir, PathValidator paths) {
        String executable = CommandPolicy.leaf(tokens.getFirst());
        String specificError = checkToolSpecificOptions(executable, tokens, workdir, paths);
        if (specificError != null) {
            return specificError;
        }
        if (!CommandPolicy.PATH_CHECKED.contains(executable)) {
            return null;
        }
        return CommandPolicyPathScanner.pathProblem(tokens, workdir, paths);
    }

    // 按具体工具名分派专项选项安全检查（防止只读查看工具借特殊开关执行程序或写文件）
    private static String checkToolSpecificOptions(String executable, List<String> tokens, Path workdir,
                                                   PathValidator paths) {
        // uniq 传两个位置参数时第二个是输出文件，必须拦截以防偷偷写盘
        return switch (executable) {
            case "find" -> checkFindOptions(tokens);
            case "rg" -> checkRipgrepOptions(tokens);
            case "sort" -> checkSortOptions(tokens);
            case "tree" -> checkTreeOptions(tokens);
            case "git" -> checkGitPathOptions(tokens, workdir, paths);
            case "uniq" -> countUniqPositionals(tokens) > 1
                    ? "uniq 只接受一个输入文件（第二个位置参数会被当作输出文件写入）"
                    : null;
            case "curl" -> {
                String problem = CommandPolicy.curl(tokens, workdir, paths);
                yield problem == null ? null : "curl：" + problem;
            }
            default -> null;
        };
    }

    // 拦掉 find 的 -exec/-delete/-fprint 等会执行外部命令或改写/删除文件的动作
    private static String checkFindOptions(List<String> tokens) {
        for (String token : tokens) {
            if (FIND_EXECUTING.contains(token)) {
                return "find 不允许 " + token + "（会执行其他程序或删改文件）；"
                        + "删除请用 apply_patch，批量处理请分步用 glob_files / search_text";
            }
        }
        return null;
    }

    // 拦掉 ripgrep 的 --pre 和 --hostname-bin，防止搜索时拉起任意外部预处理程序
    private static String checkRipgrepOptions(List<String> tokens) {
        for (String token : tokens) {
            if ("--pre".equals(token) || token.startsWith("--pre=") || "--hostname-bin".equals(token)
                    || token.startsWith("--hostname-bin=")) {
                return "rg 不允许 " + token + "（会执行外部程序）";
            }
        }
        return null;
    }

    // 拦掉 sort 的 -o/--output（写文件）和 --compress-program（调外部程序），兼容合并短选项（但放过 -t 分隔符）
    private static String checkSortOptions(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if ("--".equals(token)) {
                break;
            }
            if ("-o".equals(token) || token.startsWith("--output") || token.startsWith("--compress-program")
                    || (token.startsWith("-") && !token.startsWith("--") && !token.startsWith("-t")
                            && token.substring(1).contains("o"))) {
                return "sort 不允许 " + token + "（会写文件或执行程序）";
            }
        }
        return null;
    }

    // 拦掉 tree 的 -o 输出写文件选项（含合并短选项里的 o）
    private static String checkTreeOptions(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if ("--".equals(token)) {
                break;
            }
            if ("-o".equals(token)
                    || (token.startsWith("-") && !token.startsWith("--") && token.substring(1).contains("o"))) {
                return "tree 不允许 -o 写文件选项";
            }
        }
        return null;
    }

    // 检查 git 全局路径选项（-C/--git-dir/--work-tree）以及 diff/grep --no-index 的越界路径
    private static String checkGitPathOptions(List<String> tokens, Path workdir, PathValidator paths) {
        String problem = gitGlobalPathProblem(tokens, workdir, paths);
        return problem != null ? problem : gitNoIndexPathProblem(tokens, workdir, paths);
    }

    // 校验 git 子命令之前的 -C / --git-dir / --work-tree 必须落在工作区内，防借 git 切到外部目录
    private static String gitGlobalPathProblem(List<String> tokens, Path workdir, PathValidator paths) {
        int subIndex = CommandRiskGuard.gitSubcommandIndex(tokens);
        int limit = subIndex > 0 ? subIndex : tokens.size();

        // 只扫子命令前面的全局选项区，支持分离写法和 --flag=value 写法
        for (int i = 1; i < limit; i++) {
            String token = tokens.get(i);
            boolean splitFlag = "-C".equals(token) || "--git-dir".equals(token) || "--work-tree".equals(token);
            if (splitFlag && i + 1 >= limit) return "git " + token + " 缺少路径参数";
            String flag = null;
            String value = null;
            if (splitFlag) {
                flag = token;
                value = tokens.get(++i);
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

            // 相对当前 workdir 解析后过 PathValidator，越界立即拦截
            try {
                paths.resolve(workdir.resolve(value).toString());
            } catch (RuntimeException e) {
                return "git " + flag + " 的路径参数必须在工作区内：" + value;
            }
        }
        return null;
    }

    /**
     * 校验 git diff / grep --no-index 的非选项路径参数必须落在工作区内
     */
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

        // git grep --no-index 未显式传 -e/-f 时，第一个位置参数是正则而非路径，要先跳过
        boolean grep = "grep".equals(sub);
        boolean explicitPattern = grep && args.stream().anyMatch(
                arg -> "-e".equals(arg) || "-f".equals(arg) || arg.startsWith("--regexp") || arg.startsWith("--file"));
        boolean patternPending = grep && !explicitPattern;
        boolean skipNext = false;
        boolean pathNext = false;
        boolean afterSeparator = false;

        // 逐项扫描参数：跳过非路径选项值，对 -f/--file 和全部目标路径做工作区边界校验
        for (String arg : args) {
            String pathToCheck;
            if (pathNext) {
                pathNext = false;
                pathToCheck = arg;
            } else if (skipNext) {
                skipNext = false;
                continue;
            } else if (!afterSeparator && "--".equals(arg)) {
                afterSeparator = true;
                continue;
            } else if (!afterSeparator && grep && ("-f".equals(arg) || "--file".equals(arg))) {
                pathNext = true;
                continue;
            } else if (!afterSeparator && grep && arg.startsWith("--file=")) {
                pathToCheck = arg.substring("--file=".length());
            } else if (!afterSeparator && GIT_NO_INDEX_VALUED_FLAGS.contains(arg)) {
                skipNext = true;
                continue;
            } else if (!afterSeparator && arg.startsWith("-")) {
                continue;
            } else if (patternPending) {
                patternPending = false;
                continue;
            } else {
                pathToCheck = arg;
            }
            String problem = checkGitNoIndexPath(sub, pathToCheck, workdir, paths);
            if (problem != null) return problem;
        }
        return null;
    }

    // 校验 --no-index 的单个路径参数（放行 stdin '-' 和 /dev/null）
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

    // 统计 uniq 的位置参数个数（跳过 -f/-s/-w 等带值选项），超过 1 个说明指定了输出文件
    private static int countUniqPositionals(List<String> tokens) {
        int count = 0;
        boolean skipNext = false;
        boolean afterDoubleDash = false;

        // -- 之后所有参数都按位置参数计数
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (skipNext) {
                skipNext = false;
                continue;
            }
            if (!afterDoubleDash && "--".equals(token)) {
                afterDoubleDash = true;
                continue;
            }
            if (!afterDoubleDash && UNIQ_VALUED_FLAGS.contains(token)) {
                skipNext = true;
                continue;
            }
            if (!afterDoubleDash && token.startsWith("-")) continue;
            count++;
        }
        return count;
    }
}
