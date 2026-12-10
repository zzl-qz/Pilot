// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.git;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.workspace.PathValidator;

/**
 * 动作型 Git 工具公共基类：统一处理仓库可用性、按动作区分只读/需确认以及安全命令执行。
 */
abstract class GitActionTool<T> extends BoundTool<T> {
    record ActionSpec(String subcommandLabel, String destructiveAction, String emptyOutputFallback) {
    }

    private final PathValidator pathValidator;
    private final ActionSpec spec;

    GitActionTool(Class<T> argsType, PathValidator pathValidator, ActionSpec spec) {
        super(argsType);
        this.pathValidator = Objects.requireNonNull(pathValidator, "pathValidator must not be null");
        this.spec = Objects.requireNonNull(spec, "spec must not be null");
    }

    @Override
    public Availability availability() {
        return GitReadSupport.availability(pathValidator);
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        return "list".equals(extractNormalizedAction(args));
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return spec.destructiveAction().equals(extractNormalizedAction(args));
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
            return GitWriteSupport.formatResult(spec.subcommandLabel(), result, spec.emptyOutputFallback());
        } catch (IllegalArgumentException failure) {
            return "ERROR: " + failure.getMessage();
        }
    }

    protected abstract List<String> buildGitCommand(T args);

    private static String extractNormalizedAction(Map<String, Object> args) {
        String rawAction = ToolSupport.stringArg(args, "action");
        return rawAction == null ? "" : rawAction.toLowerCase(Locale.ROOT);
    }
}
