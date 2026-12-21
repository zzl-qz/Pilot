package com.pilot.core.tool.git;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import com.pilot.core.util.Texts;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/** 并行只读工具：查看工作区、暂存区或指定 Git ref/范围的 diff，带按路径过滤与行数截断保护。 */
@ToolMeta(name = GitDiffTool.NAME, parallelSafe = true)
public final class GitDiffTool extends GitReadTool<GitDiffTool.Args> {
    public static final String NAME = "git_diff";
    private static final int DEFAULT_MAX_LINES = 200;
    private static final Pattern SAFE_SINGLE_REVISION = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/~^-]*$");

    public record Args(@Param(required = false, desc = "可选：为 true 时查看已暂存改动（--cached），默认 false 看未暂存改动") boolean staged,
        @Param(required = false, desc = "可选：限定查看工作区内的相对文件或目录路径") String path,
        @Param(required = false, name = "stat_only", desc = "可选：为 true 时只返回文件增删统计（--stat），默认 false") boolean statOnly,
        @Param(required = false, name = "max_lines", desc = "可选：最多返回行数（20-800，默认 200）", min = 20, max = 800,
            clamp = true) Integer maxLines,
        @Param(required = false, desc = "可选：对比基线 ref（如 main、HEAD~1）；与 ref 同时传时等价于 base...ref") String base,
        @Param(required = false, desc = "可选：目标 ref 或范围表达式（如 main...HEAD、HEAD~3..HEAD、HEAD~1）") String ref) {
        public Args(boolean staged, String path, boolean statOnly, Integer maxLines) {
            this(staged, path, statOnly, maxLines, null, null);
        }
    }

    public GitDiffTool(PathValidator paths) {
        this(paths, null);
    }

    public GitDiffTool(PathValidator paths, AgentScope scope) {
        super(Args.class, paths, scope);
    }

    @Override
    public String execute(Args args) {
        int maxLines = args.maxLines() == null ? DEFAULT_MAX_LINES : args.maxLines();
        String diffSpec;
        try {
            diffSpec = resolveDiffSpec(args.base(), args.ref(), args.staged());
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        }
        List<String> command = new ArrayList<>();
        command.add("diff");
        command.add("--no-color");
        if (args.staged()) {
            command.add("--cached");
        }
        if (args.statOnly()) {
            command.add("--stat");
        }
        if (diffSpec != null) {
            command.add(diffSpec);
        }
        return runScoped(args.path(), "diff", command, result -> {
            if (!result.ok()) {
                return null;
            }
            if (result.output().strip().isEmpty()) {
                if (diffSpec != null) {
                    return "指定范围（" + diffSpec + "）无差异改动。";
                }
                return args.staged() ? "暂存区无差异改动。" : "工作区无未暂存差异改动。";
            }
            return GitReadSupport.truncateLines(result.output(), maxLines, "可传 path 或 stat_only=true 缩小范围");
        });
    }

    private static String resolveDiffSpec(String rawBase, String rawRef, boolean staged) {
        boolean hasBase = !Texts.isBlank(rawBase);
        boolean hasRef = !Texts.isBlank(rawRef);
        if (!hasBase && !hasRef) {
            return null;
        }
        if (hasBase && hasRef) {
            Checks.isTrue(!staged, () -> new IllegalArgumentException("staged=true 不能与 base+ref 范围对比同时使用"));
            String left = validateSingleRevision("base", rawBase);
            String right = validateSingleRevision("ref", rawRef);
            return left + "..." + right;
        }
        String field = hasBase ? "base" : "ref";
        String value = hasBase ? rawBase : rawRef;
        String spec = validateRevisionOrRange(field, value);
        if (staged && spec.contains("..")) {
            throw new IllegalArgumentException("staged=true 不能与范围表达式（" + spec + "）同时使用");
        }
        return spec;
    }

    private static String validateRevisionOrRange(String field, String raw) {
        String trimmed = raw.strip();
        Checks.isTrue(!trimmed.startsWith("-"),
            () -> new IllegalArgumentException(field + " 不能以 '-' 开头（禁止参数注入）：" + raw));
        int triple = trimmed.indexOf("...");
        if (triple >= 0) {
            String left = trimmed.substring(0, triple);
            String right = trimmed.substring(triple + 3);
            Checks.isTrue(!right.contains(".."), () -> new IllegalArgumentException(field + " 包含非法范围语法：" + raw));
            return validateSingleRevision(field, left) + "..." + validateSingleRevision(field, right);
        }
        int dbl = trimmed.indexOf("..");
        if (dbl >= 0) {
            String left = trimmed.substring(0, dbl);
            String right = trimmed.substring(dbl + 2);
            Checks.isTrue(!right.contains(".."), () -> new IllegalArgumentException(field + " 包含非法范围语法：" + raw));
            return validateSingleRevision(field, left) + ".." + validateSingleRevision(field, right);
        }
        return validateSingleRevision(field, trimmed);
    }

    private static String validateSingleRevision(String field, String raw) {
        String trimmed = raw == null ? "" : raw.strip();
        boolean valid = !trimmed.isEmpty() && SAFE_SINGLE_REVISION.matcher(trimmed).matches() && !trimmed.contains("..")
            && !trimmed.contains("//") && !trimmed.endsWith("/") && !trimmed.endsWith(".lock");
        Checks.isTrue(valid, () -> new IllegalArgumentException(
            field + " \"" + raw + "\" 不是合法的安全 Git ref（仅允许字母数字及 . _ / ~ ^ -，且不得以 '-' 开头）"));
        return trimmed;
    }
}
