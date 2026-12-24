package com.pilot.server.tool;

import java.util.function.BooleanSupplier;

import com.pilot.core.tool.command.CommandChangeTracker;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 决定一次工具表构建里的 {@code run_command} 登记到哪个会话：子代理作用域登记到自身会话，
 * 以便 worktree 交回或删除时通过同一个 {@link CommandTaskManager} 感知仍在运行的后台命令；
 * 未绑定子代理作用域时沿用当前主会话。
 */
class CommandRegistrar {

    private final ThreadLocal<String> commandSession = new ThreadLocal<>(); // 建表线程绑定的记录会话（支持 :pipeline 等派生作用域）
    private final ThreadLocal<Binding> scope = new ThreadLocal<>(); // 建表线程绑定的子代理命令作用域
    private volatile CommandTaskManager fallback; // 未绑定子代理作用域时使用的工厂级命令管理器

    void useManager(CommandTaskManager manager) {
        this.fallback = manager;
    }

    /** 绑定本次建表用的会话并返回规范化后的会话 ID（空串表示已清理）。 */
    String bindSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            commandSession.remove();
            return "";
        }
        String bound = sessionId.strip();
        commandSession.set(bound);
        return bound;
    }

    /** 绑定子代理的命令登记作用域；{@code manager} 为空表示清理并沿用主会话命令工具。 */
    void bindScope(CommandTaskManager manager, String sessionId) {
        if (manager == null || sessionId == null || sessionId.isBlank()) {
            scope.remove();
        } else {
            scope.set(new Binding(manager, sessionId.strip()));
        }
    }

    /** 构建受作用域与策略约束的 {@code run_command} 工具。 */
    RunCommandTool runCommandTool(PathValidator validator, ReadGuard reads, CommandChangeTracker changes,
        BooleanSupplier sandboxEnabled) {
        Checks.isNotNull(validator, "validator 不能为空");
        RunCommandTool tool = new RunCommandTool(validator, changes).withDedicatedToolEnforcement(true)
            .withSandboxEnabled(sandboxEnabled);
        CommandTaskManager manager = fallback;
        String sessionId = commandSession.get();
        Binding bound = scope.get();
        // 后台工作线程可能临时绑定到另一个会话，管理器和会话 ID 要成对替换。
        if (bound != null) {
            manager = bound.getManager();
            sessionId = bound.getSessionId();
        }
        // 知道任务归谁时才交给后台管理，否则保留普通执行方式。
        if (manager != null && sessionId != null && !sessionId.isBlank()) {
            tool = tool.useManagedTasks(manager, sessionId);
        }
        return reads == null ? tool : tool.withReads(reads);
    }

    @Getter
    private static class Binding {

        private final CommandTaskManager manager; // 子代理专属命令管理器
        private final String sessionId; // 子代理登记会话 ID

        private Binding(CommandTaskManager manager, String sessionId) {
            this.manager = manager;
            this.sessionId = sessionId;
        }
    }
}
