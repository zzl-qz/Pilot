package com.pilot.core.tool.git;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import java.util.List;
import java.util.function.Function;

/**
 * 只读 Git 工具公共基类：统一持有路径校验、AgentScope 与仓库可用性判断
 */
abstract class GitReadTool<T> extends BoundTool.ParallelReadOnly<T> {

    private final PathValidator paths; // 工作区路径校验器
    private final AgentScope scope; // 可选的子代理路径作用域

    GitReadTool(Class<T> argsType, PathValidator paths, AgentScope scope) {
        super(argsType);
        this.paths = Checks.isNotNull(paths, "路径校验器不能为空");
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
