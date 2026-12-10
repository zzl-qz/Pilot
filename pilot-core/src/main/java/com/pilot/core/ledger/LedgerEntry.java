// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.ledger;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 运行事实账本条目（不可变密封联合体）：将用户目标、工具事实、验证与审查结论统一建模。
 */
public sealed interface LedgerEntry permits LedgerEntry.UserGoalEntry, LedgerEntry.ToolFactEntry,
    LedgerEntry.VerificationEntry, LedgerEntry.ReviewVerdictEntry {

    /** 独立代码审查结论强类型枚举（严禁用自由字符串表达审查状态）。 */
    enum ReviewVerdict {
        PASSED, REFACTOR_REQUIRED, FAILED
    }

    /**
     * 返回该条事实写入账本的时间戳。
     *
     * <p>示例：
     * <pre>{@code
     * Instant timestamp = entry.recordedAt();
     * }</pre>
     */
    Instant recordedAt();

    /** 用户目标与硬约束事实。 */
    record UserGoalEntry(String goalText, List<String> constraints, Instant recordedAt) implements LedgerEntry {
        public UserGoalEntry {
            String rawGoal = goalText;
            goalText = Checks.isNotBlank(rawGoal, () -> new IllegalArgumentException(
                "Invalid goalText \"%s\": expected non-blank goal statement".formatted(rawGoal)));
            constraints = Copies.list(constraints);
            recordedAt = Objects.requireNonNull(recordedAt, "Invalid recordedAt \"null\": expected non-null Instant");
        }
    }

    /** 单次工具调用的结构化执行事实。 */
    record ToolFactEntry(String callId, String toolName, ToolOutcome outcome,
        Instant recordedAt) implements LedgerEntry {
        public ToolFactEntry {
            String rawCallId = callId;
            String rawToolName = toolName;
            callId = Checks.isNotBlank(rawCallId, () -> new IllegalArgumentException(
                "Invalid callId \"%s\": expected non-blank call identifier".formatted(rawCallId)));
            toolName = Checks.isNotBlank(rawToolName, () -> new IllegalArgumentException(
                "Invalid toolName \"%s\": expected non-blank tool name".formatted(rawToolName)));
            outcome = Objects.requireNonNull(outcome, "Invalid outcome \"null\": expected ToolOutcome");
            recordedAt = Objects.requireNonNull(recordedAt, "Invalid recordedAt \"null\": expected non-null Instant");
        }
    }

    /** 独立验证适配器的真实测试/构建结果。 */
    record VerificationEntry(ToolOutcome.VerifyOutcome outcome, String sourceVersion,
        Instant recordedAt) implements LedgerEntry {
        public VerificationEntry {
            outcome = Objects.requireNonNull(outcome, "Invalid outcome \"null\": expected VerifyOutcome");
            sourceVersion = Copies.text(sourceVersion);
            recordedAt = Objects.requireNonNull(recordedAt, "Invalid recordedAt \"null\": expected non-null Instant");
        }
    }

    /** 独立代码审查结论（显式区分通过、需重构与审查失败）。 */
    record ReviewVerdictEntry(ReviewVerdict verdict, List<String> findings, Instant recordedAt) implements LedgerEntry {
        public ReviewVerdictEntry {
            verdict = Objects.requireNonNull(verdict,
                "Invalid verdict \"null\": expected ReviewVerdict (PASSED, REFACTOR_REQUIRED, or FAILED)");
            findings = Copies.list(findings);
            recordedAt = Objects.requireNonNull(recordedAt, "Invalid recordedAt \"null\": expected non-null Instant");
        }
    }
}
