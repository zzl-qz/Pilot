package com.pilot.core.tool.git;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

/** 只读 Git 工具公共基类：统一持有路径校验、AgentScope 与仓库可用性判断。 */
abstract class GitReadTool<T> extends BoundTool.ParallelReadOnly<T> {
    private final PathValidator paths;
    private final AgentScope scope;

    GitReadTool(String name, Class<T> argsType, PathValidator paths, AgentScope scope) {
        super(name, argsType);
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.scope = scope;
    }

    @Override
    public Availability availability() {
        return GitReadSupport.availability(paths);
    }

    protected String runScoped(String rawPath, String commandLabel, List<String> baseCommand,
        Function<GitReadSupport.RunResult, String> formatter) {
        return GitReadSupport.runScoped(paths, scope, rawPath, commandLabel, baseCommand, formatter);
    }
}
