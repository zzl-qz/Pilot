package com.pilot.server.tool;

import java.util.function.BooleanSupplier;

import com.pilot.core.tool.command.CommandChangeTracker;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;

/**
 * 决定一次工具表构建里的 {@code run_command} 登记到哪个会话：子代理作用域必须登记到它自己，
 * worktree 交回/删除用同一个 {@link CommandTaskManager} 才能看到仍在该目录运行的后台命令。
 *
 * <p>未绑定子代理作用域时按当前会话登记；共享主工作区的未隔离写入沿用主会话，避免同一目录出现两套互不可见的记录。
 */
final class CommandRegistrar {
    /** 建工具表时绑定的记录会话（:pipeline 等派生作用域与真实会话不同）。 */
    private final ThreadLocal<String> commandSession = new ThreadLocal<>();
    /** 建工具表时绑定的子代理命令作用域；子代理并发建表时各用自己的线程，不能共享一个字段。 */
    private final ThreadLocal<Binding> scope = new ThreadLocal<>();
    /** 未绑定子代理作用域时使用的工厂级命令管理器。 */
    private volatile CommandTaskManager fallback;

    void useManager(CommandTaskManager manager) {
        this.fallback = manager;
    }

    /** 绑定本次建表用的会话并返回规范化后的会话 ID（空表示已清理）。 */
    String bindSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            commandSession.remove();
            return "";
        }
        String bound = sessionId.strip();
        commandSession.set(bound);
        return bound;
    }

    /** 绑定子代理的命令登记作用域；{@code manager} 为空表示沿用主会话的命令工具。 */
    void bindScope(CommandTaskManager manager, String sessionId) {
        if (manager == null || sessionId == null || sessionId.isBlank()) {
            scope.remove();
        } else {
            scope.set(new Binding(manager, sessionId.strip()));
        }
    }

    /**
     * 构建作用域内的 {@code run_command}：受 AgentScope 与 CommandPolicy 约束，只读验证角色也能执行白名单命令。
     */
    RunCommandTool runCommandTool(PathValidator validator, ReadGuard reads, CommandChangeTracker changes,
        BooleanSupplier sandboxEnabled) {
        RunCommandTool tool = new RunCommandTool(validator, changes).withDedicatedToolEnforcement(true)
            .withSandboxEnabled(sandboxEnabled);
        CommandTaskManager manager = fallback;
        String sessionId = commandSession.get();
        Binding bound = scope.get();
        if (bound != null) {
            manager = bound.manager();
            sessionId = bound.sessionId();
        }
        if (manager != null && sessionId != null && !sessionId.isBlank()) {
            tool = tool.useManagedTasks(manager, sessionId);
        }
        return reads == null ? tool : tool.withReads(reads);
    }

    private record Binding(CommandTaskManager manager, String sessionId) {
    }
}
