// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.pipeline;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.ledger.ToolOutcome;
import com.pilot.kit.util.Copies;

/**
 * 账本自动记账中间件：拦截工具管道的每次执行并将强类型 {@link ToolOutcome} 与验证事实写入 {@link RunLedger}。
 */
public final class LedgerRecordingMiddleware implements ToolMiddleware {
    private final RunLedger ledger;
    private final Clock clock;

    /**
     * 使用系统 UTC 时钟构造账本记账中间件。
     *
     * <p>示例：{@code ToolMiddleware recorder = new LedgerRecordingMiddleware(ledger);}
     */
    public LedgerRecordingMiddleware(RunLedger ledger) {
        this(ledger, Clock.systemUTC());
    }

    /**
     * 使用可注入时钟构造账本记账中间件，便于单元测试断言精确时间戳。
     *
     * <p>示例：{@code ToolMiddleware recorder = new LedgerRecordingMiddleware(ledger, fixedClock);}
     */
    public LedgerRecordingMiddleware(RunLedger ledger, Clock clock) {
        this.ledger = Objects.requireNonNull(ledger, "Ledger null is invalid: expected non-null RunLedger");
        this.clock = Objects.requireNonNull(clock, "Clock null is invalid: expected non-null Clock");
    }

    @Override
    public ToolOutcome intercept(ToolInvocation invocation, NextStep nextStep) {
        try {
            ToolOutcome outcome = nextStep.proceed(invocation);
            recordOutcome(invocation, outcome);
            return outcome;
        } catch (RuntimeException failure) {
            recordFailure(invocation, failure);
            throw failure;
        }
    }

    private void recordOutcome(ToolInvocation invocation, ToolOutcome outcome) {
        Instant now = Instant.now(clock);
        ledger.appendEntry(new LedgerEntry.ToolFactEntry(invocation.callId(), invocation.toolName(), outcome, now));
        if (outcome instanceof ToolOutcome.VerifyOutcome verifyOutcome) {
            ledger.appendEntry(new LedgerEntry.VerificationEntry(verifyOutcome, "", now));
        }
    }

    private void recordFailure(ToolInvocation invocation, RuntimeException failure) {
        String detail = Copies.trimmedOr(failure.getMessage(), failure.getClass().getSimpleName());
        ToolOutcome.FailureOutcome failed = new ToolOutcome.FailureOutcome("TOOL_EXCEPTION", detail, false);
        ledger.appendEntry(
            new LedgerEntry.ToolFactEntry(invocation.callId(), invocation.toolName(), failed, Instant.now(clock)));
    }
}
