package com.pilot.core.tool.git;

import com.pilot.core.util.Texts;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 并行只读工具：查看工作区、暂存区或指定 Git ref/范围的 diff，带按路径过滤与行数截断保护
 */
@ToolMeta(name = GitDiffTool.NAME, parallelSafe = true)
public class GitDiffTool extends GitReadTool<GitDiffTool.Args> {

    public static final String NAME = "git_diff"; // 工具注册名称

    private static final int DEFAULT_MAX_LINES = 200; // 默认最多返回的 diff 行数
    private static final Pattern SAFE_SINGLE_REVISION = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/~^-]*$"); // 允许的单个安全 revision 字符集

    public record Args(
            @Param(required = false, desc = "可选：为 true 时查看已暂存改动（--cached），默认 false 看未暂存改动") boolean staged,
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

    // 校验 ref/base 范围后执行受限 git diff，并对超长输出按 max_lines 截断
    @Override
    public String execute(Args args) {
        // 先校验并拼出可选的 diff 对比范围，防止非法参数或 staged 与范围语法冲突
        int maxLines = args.maxLines() == null ? DEFAULT_MAX_LINES : args.maxLines();
        String diffSpec;
        try {
            diffSpec = resolveDiffSpec(args.base(), args.ref(), args.staged());
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        }

        // 组装 git diff 参数并经 runScoped 叠加仓库与 AgentScope 路径约束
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
            if (!result.ok()) return null;
            if (!result.getOutput().strip().isEmpty()) {
                return GitReadSupport.truncateLines(result.getOutput(), maxLines, "可传 path 或 stat_only=true 缩小范围");
            }
            if (diffSpec != null) return "指定范围（" + diffSpec + "）无差异改动。";
            return args.staged() ? "暂存区无差异改动。" : "工作区无未暂存差异改动。";
        });
    }

    // 解析并校验 base/ref 组合：同时给 base 和 ref 时拼成三点范围 base...ref，且禁止与 staged=true 混用
    private static String resolveDiffSpec(String rawBase, String rawRef, boolean staged) {
        boolean hasBase = !Texts.isBlank(rawBase);
        boolean hasRef = !Texts.isBlank(rawRef);
        if (!hasBase && !hasRef) {
            return null;
        }

        // 同时指定 base 与 ref 等价于三点对称差（base...ref），只传其一时允许单 ref 或范围表达式
        if (hasBase && hasRef) {
            Checks.isTrue(!staged, "staged=true 不能与 base+ref 范围对比同时使用");
            String left = validateSingleRevision("base", rawBase);
            String right = validateSingleRevision("ref", rawRef);
            return left + "..." + right;
        }
        String field = hasBase ? "base" : "ref";
        String value = hasBase ? rawBase : rawRef;
        String spec = validateRevisionOrRange(field, value);
        Checks.isTrue(!staged || !spec.contains(".."), "staged=true 不能与范围表达式（" + spec + "）同时使用");
        return spec;
    }

    // 校验单个 ref 或 a..b / a...b 范围，拦截以 '-' 开头的选项注入
    private static String validateRevisionOrRange(String field, String raw) {
        String trimmed = raw.strip();
        Checks.isTrue(!trimmed.startsWith("-"), field + " 不能以 '-' 开头（禁止参数注入）：" + raw);
        int triple = trimmed.indexOf("...");
        if (triple >= 0) return validateRange(field, raw, trimmed, triple, "...");
        int dbl = trimmed.indexOf("..");
        if (dbl >= 0) return validateRange(field, raw, trimmed, dbl, "..");
        return validateSingleRevision(field, trimmed);
    }

    // 拆开范围操作符左右两侧，分别按单个安全 ref 校验
    private static String validateRange(String field, String raw, String trimmed, int index, String operator) {
        String left = trimmed.substring(0, index);
        String right = trimmed.substring(index + operator.length());
        Checks.isTrue(!right.contains(".."), field + " 包含非法范围语法：" + raw);
        return validateSingleRevision(field, left) + operator + validateSingleRevision(field, right);
    }

    // 校验单个 Git revision 只含安全字符且不带 .. / // / .lock 等异常片段
    private static String validateSingleRevision(String field, String raw) {
        String trimmed = raw == null ? "" : raw.strip();
        boolean valid = !trimmed.isEmpty() && SAFE_SINGLE_REVISION.matcher(trimmed).matches() && !trimmed.contains("..")
                && !trimmed.contains("//") && !trimmed.endsWith("/") && !trimmed.endsWith(".lock");
        Checks.isTrue(valid, field + " \"" + raw + "\" 不是合法的安全 Git ref（仅允许字母数字及 . _ / ~ ^ -，且不得以 '-' 开头）");
        return trimmed;
    }
}
