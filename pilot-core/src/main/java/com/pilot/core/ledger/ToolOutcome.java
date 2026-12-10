// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.ledger;

import java.util.List;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 强类型工具执行结果（密封接口）：禁止下游通过正则解析中文文案反推退出码、变更文件或验证状态。
 */
public sealed interface ToolOutcome permits ToolOutcome.CommandOutcome, ToolOutcome.EditOutcome,
    ToolOutcome.SearchOutcome, ToolOutcome.VerifyOutcome, ToolOutcome.GitOutcome, ToolOutcome.FailureOutcome {

    /**
     * 判断本次工具执行是否成功完成。
     *
     * <p>示例：
     * <pre>{@code
     * boolean isSuccess = outcome.isSucceeded();
     * }</pre>
     */
    boolean isSucceeded();

    /**
     * 返回本次工具调用改动的相对文件路径清单（未修改时返回空列表）。
     *
     * <p>示例：
     * <pre>{@code
     * List<String> paths = outcome.changedPaths();
     * }</pre>
     */
    default List<String> changedPaths() {
        return List.of();
    }

    /** 命令执行结果事实。 */
    record CommandOutcome(String command, String workdir, int exitCode, boolean isTimedOut, String outputSummary,
        List<String> changedPaths) implements ToolOutcome {
        public CommandOutcome {
            command = requireNonBlank("command", command);
            workdir = Copies.trimmedOr(workdir, ".");
            outputSummary = Copies.text(outputSummary);
            changedPaths = Copies.list(changedPaths);
        }

        @Override
        public boolean isSucceeded() {
            return exitCode == 0 && !isTimedOut;
        }
    }

    /** 跨文件原子编辑事务结果事实。 */
    record EditOutcome(String transactionId, List<String> changedPaths,
        List<String> diagnosticErrors) implements ToolOutcome {
        public EditOutcome {
            transactionId = requireNonBlank("transactionId", transactionId);
            changedPaths = Copies.list(changedPaths);
            diagnosticErrors = Copies.list(diagnosticErrors);
        }

        @Override
        public boolean isSucceeded() {
            return diagnosticErrors.isEmpty();
        }
    }

    /** 代码检索与符号查询事实。 */
    record SearchOutcome(String query, int matchCount, List<String> matchedPaths) implements ToolOutcome {
        public SearchOutcome {
            query = requireNonBlank("query", query);
            Checks.isTrue(matchCount >= 0, () -> new IllegalArgumentException(
                "Invalid matchCount \"%d\": expected integer >= 0".formatted(matchCount)));
            matchedPaths = Copies.list(matchedPaths);
        }

        @Override
        public boolean isSucceeded() {
            return true;
        }
    }

    /** 结构化构建/测试验证器结果事实。 */
    record VerifyOutcome(String adapterName, boolean isPassed, int passedCount, int failedCount,
        List<String> failureSummaries) implements ToolOutcome {
        public VerifyOutcome {
            adapterName = requireNonBlank("adapterName", adapterName);
            Checks.isTrue(passedCount >= 0, () -> new IllegalArgumentException(
                "Invalid passedCount \"%d\": expected integer >= 0".formatted(passedCount)));
            Checks.isTrue(failedCount >= 0, () -> new IllegalArgumentException(
                "Invalid failedCount \"%d\": expected integer >= 0".formatted(failedCount)));
            failureSummaries = Copies.list(failureSummaries);
        }

        @Override
        public boolean isSucceeded() {
            return isPassed && failedCount == 0;
        }
    }

    /** 一等公民 Git/PR 操作事实。 */
    record GitOutcome(String operation, String summary, List<String> changedPaths) implements ToolOutcome {
        public GitOutcome {
            operation = requireNonBlank("operation", operation);
            summary = Copies.text(summary);
            changedPaths = Copies.list(changedPaths);
        }

        @Override
        public boolean isSucceeded() {
            return true;
        }
    }

    /** 结构化失败事实：强制携带错误码、可读消息与可重试标记。 */
    record FailureOutcome(String errorCode, String message, boolean isRetryable) implements ToolOutcome {
        public FailureOutcome {
            errorCode = requireNonBlank("errorCode", errorCode);
            message = requireNonBlank("message", message);
        }

        @Override
        public boolean isSucceeded() {
            return false;
        }
    }

    private static String requireNonBlank(String fieldName, String value) {
        return Checks.isNotBlank(value, () -> new IllegalArgumentException(
            "Invalid %s \"%s\": expected non-blank string".formatted(fieldName, value)));
    }
}
