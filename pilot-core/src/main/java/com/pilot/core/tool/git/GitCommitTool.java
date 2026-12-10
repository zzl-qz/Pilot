// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.git;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * 一等公民 Git 提交工具：显式校验暂存路径并提交，绝不隐式执行 {@code git add -A}；
 * 若启用 {@code amend} 则强制进入人工确认门禁。
 */
@ToolMeta(name = ToolNames.GIT_COMMIT, description = "按显式路径暂存并创建本地 Git 提交；禁止盲目 add -A，amend 改写历史需人工确认。")
public final class GitCommitTool extends BoundTool<GitCommitTool.Args> {
    public static final String NAME = ToolNames.GIT_COMMIT;
    private static final Logger LOGGER = LoggerFactory.getLogger(GitCommitTool.class);

    /** {@code git_commit} 工具参数。 */
    public record Args(@Param(desc = "提交信息（不能为空）") String message,
        @Param(required = false, desc = "可选：本次要暂存的工作区相对文件路径列表；为空时仅提交已暂存改动") List<String> paths, @Param(required = false,
            name = "amend", strict = true, desc = "可选：是否改写上一次提交（--amend），为 true 时需要人工确认") boolean isAmend) {
    }

    private final PathValidator pathValidator;

    /**
     * 构造与指定工作区绑定的 Git 提交工具。
     *
     * <p>示例：{@code GitCommitTool tool = new GitCommitTool(pathValidator);}
     */
    public GitCommitTool(PathValidator pathValidator) {
        super(Args.class);
        this.pathValidator = Objects.requireNonNull(pathValidator, "pathValidator must not be null");
    }

    @Override
    public Availability availability() {
        return GitReadSupport.availability(pathValidator);
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return isTruthyAmendFlag(args == null ? null : args.get("amend"));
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
            LOGGER.warn("git_commit 执行失败", failure);
            return ToolResult.text("ERROR: " + failure.getMessage());
        }
    }

    private ToolResult stageAndCommit(Args args) {
        String cleanMessage = requireValidMessage(args.message());
        if (args.paths() != null && !args.paths().isEmpty()) {
            List<String> stagedPaths = GitWriteSupport.resolveWritableRelativePaths(pathValidator, args.paths());
            String addError = stagePaths(stagedPaths);
            if (addError != null) {
                return ToolResult.text(addError);
            }
        }
        List<String> commitCommand = buildCommitCommand(cleanMessage, args.isAmend());
        GitReadSupport.RunResult commitResult = GitReadSupport.run(pathValidator.root(), commitCommand);
        // git commit 不修改工作区源码，返回空 changedPaths 避免触发 CompletionGate/LintGate 误判。
        return ToolResult.text(GitWriteSupport.formatResult("commit", commitResult, "提交已完成。"));
    }

    private static String requireValidMessage(String rawMessage) {
        return Checks.isNotBlank(rawMessage, () -> new IllegalArgumentException(
            "Commit message \"" + rawMessage + "\" is invalid: expected non-blank commit message"));
    }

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

    private static List<String> buildCommitCommand(String cleanMessage, boolean isAmend) {
        List<String> commitCommand = new ArrayList<>();
        commitCommand.add("commit");
        if (isAmend) {
            commitCommand.add("--amend");
        }
        commitCommand.add("-m");
        commitCommand.add(cleanMessage);
        return commitCommand;
    }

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
}
