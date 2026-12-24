package com.pilot.core.ledger;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.time.Instant;
import java.util.List;

/**
 * 运行事实账本条目（不可变密封联合体）：统一建模用户目标、工具事实、验证结果与审查结论
 */
public sealed interface LedgerEntry permits LedgerEntry.UserGoalEntry, LedgerEntry.ToolFactEntry,
        LedgerEntry.VerificationEntry, LedgerEntry.ReviewVerdictEntry {

    /**
     * 独立代码审查结论强类型枚举
     */
    enum ReviewVerdict {
        PASSED, REFACTOR_REQUIRED, FAILED
    }

    /**
     * 返回该条事实写入账本的时间戳
     */
    Instant recordedAt();

    /**
     * 用户目标与硬约束事实
     */
    @Getter
    @EqualsAndHashCode
    final class UserGoalEntry implements LedgerEntry {
        private final String goalText; // 用户目标描述
        private final List<String> constraints; // 不可违反的硬约束清单
        private final Instant recordedAt; // 事实写入时间

        // 记录用户本轮目标和硬约束，禁止空目标混进账本
        public UserGoalEntry(String goalText, List<String> constraints, Instant recordedAt) {
            this.goalText = Checks.isNotBlank(goalText, "goalText 不能为空");
            this.constraints = Copies.list(constraints);
            this.recordedAt = Checks.isNotNull(recordedAt, "recordedAt 不能为空");
        }

        public String goalText() {
            return goalText;
        }

        public List<String> constraints() {
            return constraints;
        }

        @Override
        public Instant recordedAt() {
            return recordedAt;
        }
    }

    /**
     * 单次工具调用的结构化执行事实
     */
    @Getter
    @EqualsAndHashCode
    final class ToolFactEntry implements LedgerEntry {
        private final String callId; // 工具调用唯一标识
        private final String toolName; // 工具名称
        private final ToolOutcome outcome; // 强类型工具执行结果
        private final Instant recordedAt; // 事实写入时间

        // 记录单次工具调用的结构化执行事实
        public ToolFactEntry(String callId, String toolName, ToolOutcome outcome, Instant recordedAt) {
            this.callId = Checks.isNotBlank(callId, "callId 不能为空");
            this.toolName = Checks.isNotBlank(toolName, "toolName 不能为空");
            this.outcome = Checks.isNotNull(outcome, "outcome 不能为空");
            this.recordedAt = Checks.isNotNull(recordedAt, "recordedAt 不能为空");
        }

        public String callId() {
            return callId;
        }

        public String toolName() {
            return toolName;
        }

        public ToolOutcome outcome() {
            return outcome;
        }

        @Override
        public Instant recordedAt() {
            return recordedAt;
        }
    }

    /**
     * 独立验证适配器的真实测试/构建结果
     */
    @Getter
    @EqualsAndHashCode
    final class VerificationEntry implements LedgerEntry {
        private final ToolOutcome.VerifyOutcome outcome; // 结构化验证结果
        private final String sourceVersion; // 验证对应的源码版本标识
        private final Instant recordedAt; // 事实写入时间

        // 记录独立验证器跑出来的测试/构建结论，绑定当时源码版本
        public VerificationEntry(ToolOutcome.VerifyOutcome outcome, String sourceVersion, Instant recordedAt) {
            this.outcome = Checks.isNotNull(outcome, "outcome 不能为空");
            this.sourceVersion = Copies.text(sourceVersion);
            this.recordedAt = Checks.isNotNull(recordedAt, "recordedAt 不能为空");
        }

        public ToolOutcome.VerifyOutcome outcome() {
            return outcome;
        }

        public String sourceVersion() {
            return sourceVersion;
        }

        @Override
        public Instant recordedAt() {
            return recordedAt;
        }
    }

    /**
     * 独立代码审查结论（显式区分通过、需重构与审查失败）
     */
    @Getter
    @EqualsAndHashCode
    final class ReviewVerdictEntry implements LedgerEntry {
        private final ReviewVerdict verdict; // 审查结论枚举
        private final List<String> findings; // 审查问题明细清单
        private final Instant recordedAt; // 事实写入时间

        // 记录独立代码审查结论与具体问题列表
        public ReviewVerdictEntry(ReviewVerdict verdict, List<String> findings, Instant recordedAt) {
            // 保持对既有单测 NullPointerException 契约的兼容
            this.verdict = Checks.isNotNull(verdict, () -> new NullPointerException("verdict 不能为空"));
            this.findings = Copies.list(findings);
            this.recordedAt = Checks.isNotNull(recordedAt, "recordedAt 不能为空");
        }

        public ReviewVerdict verdict() {
            return verdict;
        }

        public List<String> findings() {
            return findings;
        }

        @Override
        public Instant recordedAt() {
            return recordedAt;
        }
    }
}
