package com.pilot.core.tool.git;

import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Git 本地提交工具：显式校验暂存路径并创建提交，绝不隐式执行 {@code git add -A}
 * <p>
 * 启用 {@code amend} 或位于保护分支直接提交时强制触发人工确认门禁，并拦截暂存区敏感文件。
 */
@Slf4j
@ToolMeta(name = ToolNames.GIT_COMMIT, description = "按显式路径暂存并创建本地 Git 提交；禁止盲目 add -A，amend 改写历史需人工确认。")
public class GitCommitTool extends BoundTool<GitCommitTool.Args> {

    public static final String NAME = ToolNames.GIT_COMMIT; // 工具注册名称

    public record Args(
            @Param(desc = "提交信息（不能为空）") String message,
            @Param(required = false, desc = "可选：本次要暂存的工作区相对文件路径列表；为空时仅提交已暂存改动") List<String> paths,
            @Param(required = false, name = "amend", strict = true,
                    desc = "可选：是否改写上一次提交（--amend），为 true 时需要人工确认") boolean isAmend,
            @Param(required = false, desc = "可选：为 true 时仅提交 paths 列表中的文件（git commit --only），需同时传 paths") Boolean only) {
        public Args(String message, List<String> paths, boolean isAmend) {
            this(message, paths, isAmend, null);
        }
    }

    private final PathValidator pathValidator; // 工作区路径校验器

    public GitCommitTool(PathValidator pathValidator) {
        super(Args.class);
        this.pathValidator = Checks.isNotNull(pathValidator, "路径校验器不能为空");
    }

    @Override
    public Availability availability() {
        return GitReadSupport.availability(pathValidator);
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        if (isTruthyAmendFlag(args == null ? null : args.get("amend"))) {
            return true;
        }
        return GitBranchTool.isProtectedBranch(GitBranchTool.currentBranch(pathValidator.root()));
    }

    // 生成人工确认弹窗文案：按 amend 和当前是否处于保护分支组合提示具体风险
    @Override
    public String approvalDescription(Map<String, Object> args) {
        // 先判定本次是否改写历史以及是不是直接提交到 main/master/release/*
        boolean amend = isTruthyAmendFlag(args == null ? null : args.get("amend"));
        String currentBranch = GitBranchTool.currentBranch(pathValidator.root());
        boolean onProtected = GitBranchTool.isProtectedBranch(currentBranch);
        if (amend && onProtected) {
            return "在保护分支 " + currentBranch + " 上执行 git commit --amend 改写历史（高风险：可能破坏主线或发布分支历史）";
        }
        if (amend) {
            return "执行 git commit --amend 改写上一次本地提交历史";
        }
        if (onProtected) {
            return "直接向保护分支 " + currentBranch + " 提交代码（建议优先在特性分支开发后再合并）";
        }
        return "";
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    @Override
    protected ToolResult executeResult(Args args) {
        String repositoryError = GitReadSupport.repositoryError(pathValidator);
        if (repositoryError != null) {
            return ToolResult.text(repositoryError);
        }
        try {
            return stageAndCommit(args);
        } catch (RuntimeException failure) {
            log.warn("git_commit 执行失败", failure);
            return ToolResult.text("ERROR: " + failure.getMessage());
        }
    }

    // 按「显式暂存 -> 拦截敏感文件 -> 允许 Hooks 执行 commit」顺序完成本地提交
    private ToolResult stageAndCommit(Args args) {
        String cleanMessage = Checks.isNotBlank(args.message(), "提交信息不能为空");
        boolean commitOnly = Boolean.TRUE.equals(args.only());
        List<String> stagedPaths = List.of();
        if (args.paths() != null && !args.paths().isEmpty()) {
            stagedPaths = GitWriteSupport.resolveWritableRelativePaths(pathValidator, args.paths());
            String addError = stagePaths(stagedPaths);
            if (addError != null) {
                return ToolResult.text(addError);
            }
        } else if (commitOnly) {
            return ToolResult.text("ERROR: 指定 only=true 时必须同时提供非空 paths 列表");
        }

        // 提交前拦截敏感文件，防止密钥或凭据进入 Git 历史
        String sensitiveError = rejectSensitiveTargets(commitOnly ? stagedPaths : List.of());
        if (sensitiveError != null) {
            return ToolResult.text(sensitiveError);
        }

        String currentBranch = GitBranchTool.currentBranch(pathValidator.root());
        List<String> commitCommand = buildCommitCommand(cleanMessage, args.isAmend(), commitOnly ? stagedPaths : List.of());
        GitReadSupport.RunResult commitResult = GitReadSupport.runWithHooks(pathValidator.root(), commitCommand);
        String formatted = GitWriteSupport.formatResult("commit", commitResult, "提交已完成。");
        if (commitResult.ok() && GitBranchTool.isProtectedBranch(currentBranch)) {
            formatted = formatted + "\n[保护分支提醒] 当前直接提交到了保护分支 " + currentBranch + "，建议后续优先在特性分支开发并经评审后合并。";
        }
        // git commit 不修改工作区源码，返回空 changedPaths 避免触发 CompletionGate/LintGate 误判
        return ToolResult.text(formatted);
    }

    // 扫描本次将进入提交的文件列表，命中敏感路径直接拦截报错
    private String rejectSensitiveTargets(List<String> onlyPaths) {
        for (String relPath : collectCommitCandidates(onlyPaths)) {
            if (isSensitiveCommitPath(relPath)) {
                return "ERROR: 提交内容包含敏感文件（请先移除或取消暂存）：" + relPath;
            }
        }
        return null;
    }

    // --only 模式只检查指定 paths，否则读取暂存区全部已暂存文件（-z 防止含空格或中文路径被转义）
    private List<String> collectCommitCandidates(List<String> onlyPaths) {
        if (!onlyPaths.isEmpty()) return onlyPaths;
        GitReadSupport.RunResult staged = GitReadSupport.run(
                pathValidator.root(), List.of("diff", "--cached", "--name-only", "-z"));
        if (!staged.ok() || staged.getOutput() == null || staged.getOutput().isEmpty()) return List.of();
        List<String> candidates = new ArrayList<>();
        for (String entry : staged.getOutput().split("\0")) {
            if (!entry.isEmpty()) candidates.add(entry);
        }
        return candidates;
    }

    // 同时检查相对路径与解析软链后的真实路径，防止用软链把 .env/私钥偷渡进提交
    private boolean isSensitiveCommitPath(String relPath) {
        if (SensitiveFileGuard.isSensitivePath(relPath)) {
            return true;
        }
        try {
            Path resolved = pathValidator.root().resolve(relPath);
            return Files.exists(resolved) && SensitiveFileGuard.isSensitivePath(resolved.toRealPath().toString());
        } catch (Exception ignored) {
            return false;
        }
    }

    // 使用 -- :(literal) 精确暂存指定文件，防止路径里的通配符或连字符被 git 误解释
    private String stagePaths(List<String> relativePaths) {
        List<String> addCommand = new ArrayList<>(relativePaths.size() + 2);
        addCommand.add("add");
        addCommand.add("--");
        for (String relativePath : relativePaths) {
            addCommand.add(":(literal)" + relativePath);
        }
        GitReadSupport.RunResult addResult = GitReadSupport.run(pathValidator.root(), addCommand);
        return addResult.ok() ? null : GitWriteSupport.formatResult("add", addResult, "");
    }

    // 兼容布尔、数字 1 和字符串 "true"/"1"，供 confirm 阶段提前识别 amend
    private static boolean isTruthyAmendFlag(Object rawAmend) {
        if (Boolean.TRUE.equals(rawAmend)) {
            return true;
        }
        if (rawAmend instanceof Number number) {
            return number.intValue() != 0;
        }
        if (rawAmend instanceof String text) {
            String trimmed = text.strip();
            return "true".equalsIgnoreCase(trimmed) || "1".equals(trimmed);
        }
        return false;
    }

    // 拼装 git commit 命令，onlyPaths 非空时附带 --only -- :(literal)... 避免误带其他暂存改动
    private static List<String> buildCommitCommand(String cleanMessage, boolean isAmend, List<String> onlyPaths) {
        List<String> commitCommand = new ArrayList<>();
        commitCommand.add("commit");
        if (isAmend) {
            commitCommand.add("--amend");
        }
        if (!onlyPaths.isEmpty()) {
            commitCommand.add("--only");
        }
        commitCommand.add("-m");
        commitCommand.add(cleanMessage);

        // --only 模式用 -- 和 :(literal) 封死路径参数，避免特殊文件名触发通配符或选项解析
        if (onlyPaths.isEmpty()) return commitCommand;
        commitCommand.add("--");
        for (String relativePath : onlyPaths) {
            commitCommand.add(":(literal)" + relativePath);
        }
        return commitCommand;
    }
}
