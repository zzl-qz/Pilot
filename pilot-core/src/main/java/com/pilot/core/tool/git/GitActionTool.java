package com.pilot.core.tool.git;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 动作型 Git 工具公共基类：统一处理仓库可用性、按动作区分只读与人工确认以及安全命令执行
 */
abstract class GitActionTool<T> extends BoundTool<T> {

    @Getter
    static class ActionSpec {
        private final String subcommandLabel; // 错误提示展示的 Git 子命令名
        private final String destructiveAction; // 强制触发人工确认的高风险动作名
        private final String emptyOutputFallback; // 命令成功但无输出时的默认提示文本

        ActionSpec(String subcommandLabel, String destructiveAction, String emptyOutputFallback) {
            this.subcommandLabel = subcommandLabel;
            this.destructiveAction = destructiveAction;
            this.emptyOutputFallback = emptyOutputFallback;
        }
    }

    private final PathValidator pathValidator; // 工作区路径校验器
    private final ActionSpec spec; // 子命令展示与破坏性动作配置

    GitActionTool(Class<T> argsType, PathValidator pathValidator, ActionSpec spec) {
        super(argsType);
        this.pathValidator = Checks.isNotNull(pathValidator, "路径校验器不能为空");
        this.spec = Checks.isNotNull(spec, "动作规格不能为空");
    }

    @Override
    public Availability availability() {
        return GitReadSupport.availability(pathValidator);
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        return "list".equals(normalizedAction(args));
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return spec.getDestructiveAction().equals(normalizedAction(args));
    }

    @Override
    public String execute(T args) {
        String repositoryError = GitReadSupport.repositoryError(pathValidator);
        if (repositoryError != null) {
            return repositoryError;
        }
        try {
            List<String> command = buildGitCommand(args);
            GitReadSupport.RunResult result = GitReadSupport.run(pathValidator.root(), command);
            return GitWriteSupport.formatResult(spec.getSubcommandLabel(), result, spec.getEmptyOutputFallback());
        } catch (IllegalArgumentException failure) {
            return "ERROR: " + failure.getMessage();
        }
    }

    protected PathValidator pathValidator() {
        return pathValidator;
    }

    protected abstract List<String> buildGitCommand(T args);

    protected static String normalizedAction(Map<String, Object> args) {
        String rawAction = ToolSupport.stringArg(args, "action");
        return rawAction == null ? "" : rawAction.toLowerCase(Locale.ROOT);
    }
}
