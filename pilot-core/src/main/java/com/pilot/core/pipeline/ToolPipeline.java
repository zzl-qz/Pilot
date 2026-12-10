// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.pipeline;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import com.pilot.core.ledger.RunLedger;
import com.pilot.core.ledger.ToolOutcome;
import com.pilot.kit.util.Copies;

/**
 * 按声明顺序串接全部 {@link ToolMiddleware} 与终点执行器的不可变管道。
 */
public final class ToolPipeline {
    private final List<ToolMiddleware> middlewares;
    private final Function<ToolInvocation, ToolOutcome> terminalHandler;

    /**
     * 构造工具执行管道。
     *
     * <p>示例：
     * <pre>{@code
     * ToolPipeline pipeline = new ToolPipeline(List.of(ToolPipeline.recordToLedger(ledger)), handler);
     * ToolOutcome outcome = pipeline.execute(invocation);
     * }</pre>
     */
    public ToolPipeline(List<ToolMiddleware> middlewares, Function<ToolInvocation, ToolOutcome> terminalHandler) {
        this.middlewares = Copies.list(middlewares);
        this.terminalHandler = Objects.requireNonNull(terminalHandler,
            "Invalid terminalHandler \"null\": expected Function<ToolInvocation, ToolOutcome>");
    }

    /**
     * 执行完整中间件链并返回强类型结果。
     *
     * <p>示例：
     * <pre>{@code
     * ToolOutcome outcome = pipeline.execute(invocation);
     * }</pre>
     */
    public ToolOutcome execute(ToolInvocation invocation) {
        Objects.requireNonNull(invocation, "Invalid invocation \"null\": expected ToolInvocation");
        return invokeAt(0, invocation);
    }

    /**
     * 内置账本记账中间件：自动将每次调用的结构化事实写入 {@link RunLedger}。
     *
     * <p>示例：
     * <pre>{@code
     * ToolMiddleware ledgerStep = ToolPipeline.recordToLedger(ledger);
     * }</pre>
     */
    public static ToolMiddleware recordToLedger(RunLedger ledger) {
        Objects.requireNonNull(ledger, "Invalid ledger \"null\": expected RunLedger");
        return new LedgerRecordingMiddleware(ledger);
    }

    private ToolOutcome invokeAt(int index, ToolInvocation invocation) {
        if (index >= middlewares.size()) {
            return terminalHandler.apply(invocation);
        }
        return middlewares.get(index).intercept(invocation, nextInvocation -> invokeAt(index + 1, nextInvocation));
    }
}
