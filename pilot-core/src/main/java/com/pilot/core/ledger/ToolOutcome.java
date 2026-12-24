package com.pilot.core.ledger;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.util.List;

/**
 * 强类型工具执行结果（密封接口）：禁止下游通过正则解析中文文案反推退出码、变更文件或验证状态
 */
public sealed interface ToolOutcome permits ToolOutcome.CommandOutcome, ToolOutcome.EditOutcome,
        ToolOutcome.SearchOutcome, ToolOutcome.VerifyOutcome, ToolOutcome.GitOutcome, ToolOutcome.FailureOutcome {

    /**
     * 判断本次工具执行是否成功完成
     */
    boolean isSucceeded();

    /**
     * 返回本次工具调用改动的相对文件路径清单（未修改时返回空列表）
     */
    default List<String> changedPaths() {
        return List.of();
    }

    /**
     * 命令实际怎么结束、在哪个目录运行，都从这里取。
     */
    @Getter
    @EqualsAndHashCode
    final class CommandOutcome implements ToolOutcome {
        private final String command; // 执行的命令文本
        private final String workdir; // 命令执行目录
        private final int exitCode; // 进程退出码
        private final boolean timedOut; // 是否超时中止
        private final String outputSummary; // 输出摘要
        private final List<String> changedPaths; // 改动文件路径清单

        // 构造命令执行结果，workdir 缺省落到当前目录
        public CommandOutcome(String command, String workdir, int exitCode, boolean isTimedOut, String outputSummary,
                              List<String> changedPaths) {
            this.command = Checks.isNotBlank(command, "command 不能为空");
            this.workdir = Copies.trimmedOr(workdir, ".");
            this.exitCode = exitCode;
            this.timedOut = isTimedOut;
            this.outputSummary = Copies.text(outputSummary);
            this.changedPaths = Copies.list(changedPaths);
        }

        public String command() {
            return command;
        }

        public String workdir() {
            return workdir;
        }

        public int exitCode() {
            return exitCode;
        }

        public String outputSummary() {
            return outputSummary;
        }

        @Override
        public List<String> changedPaths() {
            return changedPaths;
        }

        @Override
        public boolean isSucceeded() {
            return exitCode == 0 && !timedOut;
        }
    }

    /**
     * 一次编辑可能涉及多个文件，哪些文件改了、有没有诊断错误要一起看。
     */
    @Getter
    @EqualsAndHashCode
    final class EditOutcome implements ToolOutcome {
        private final String transactionId; // 编辑事务标识
        private final List<String> changedPaths; // 改动文件路径清单
        private final List<String> diagnosticErrors; // 编辑后诊断错误清单

        // 构造文件编辑事务结果，存在诊断错误即视为未完全成功
        public EditOutcome(String transactionId, List<String> changedPaths, List<String> diagnosticErrors) {
            this.transactionId = Checks.isNotBlank(transactionId, "transactionId 不能为空");
            this.changedPaths = Copies.list(changedPaths);
            this.diagnosticErrors = Copies.list(diagnosticErrors);
        }

        public String transactionId() {
            return transactionId;
        }

        @Override
        public List<String> changedPaths() {
            return changedPaths;
        }

        public List<String> diagnosticErrors() {
            return diagnosticErrors;
        }

        @Override
        public boolean isSucceeded() {
            return diagnosticErrors.isEmpty();
        }
    }

    /**
     * 搜索执行成功时，匹配的数量也可以是零。
     */
    @Getter
    @EqualsAndHashCode
    final class SearchOutcome implements ToolOutcome {
        private final String query; // 检索词或符号表达式
        private final int matchCount; // 命中条目数
        private final List<String> matchedPaths; // 命中文件路径清单

        public SearchOutcome(String query, int matchCount, List<String> matchedPaths) {
            this.query = Checks.isNotBlank(query, "query 不能为空");
            Checks.isTrue(matchCount >= 0, "matchCount 不能为负数：" + matchCount);
            this.matchCount = matchCount;
            this.matchedPaths = Copies.list(matchedPaths);
        }

        public String query() {
            return query;
        }

        public int matchCount() {
            return matchCount;
        }

        public List<String> matchedPaths() {
            return matchedPaths;
        }

        @Override
        public boolean isSucceeded() {
            return true;
        }
    }

    /**
     * 记录构建或测试的结果，既看命令是否通过，还要看有没有失败项。
     */
    @Getter
    @EqualsAndHashCode
    final class VerifyOutcome implements ToolOutcome {
        private final String adapterName; // 验证适配器名称
        private final boolean passed; // 验证是否整体通过
        private final int passedCount; // 通过用例数
        private final int failedCount; // 失败用例数
        private final List<String> failureSummaries; // 失败摘要清单

        public VerifyOutcome(String adapterName, boolean isPassed, int passedCount, int failedCount,
                             List<String> failureSummaries) {
            this.adapterName = Checks.isNotBlank(adapterName, "adapterName 不能为空");
            Checks.isTrue(passedCount >= 0, "passedCount 不能为负数：" + passedCount);
            Checks.isTrue(failedCount >= 0, "failedCount 不能为负数：" + failedCount);
            this.passed = isPassed;
            this.passedCount = passedCount;
            this.failedCount = failedCount;
            this.failureSummaries = Copies.list(failureSummaries);
        }

        public String adapterName() {
            return adapterName;
        }

        public int passedCount() {
            return passedCount;
        }

        public int failedCount() {
            return failedCount;
        }

        public List<String> failureSummaries() {
            return failureSummaries;
        }

        @Override
        public boolean isSucceeded() {
            return passed && failedCount == 0;
        }
    }

    /**
     * 代码提交、分支操作或拉取请求完成后，留下操作说明和涉及的文件。
     */
    @Getter
    @EqualsAndHashCode
    final class GitOutcome implements ToolOutcome {
        private final String operation; // Git 操作名
        private final String summary; // 操作结果摘要
        private final List<String> changedPaths; // 涉及文件路径清单

        public GitOutcome(String operation, String summary, List<String> changedPaths) {
            this.operation = Checks.isNotBlank(operation, "operation 不能为空");
            this.summary = Copies.text(summary);
            this.changedPaths = Copies.list(changedPaths);
        }

        public String operation() {
            return operation;
        }

        public String summary() {
            return summary;
        }

        @Override
        public List<String> changedPaths() {
            return changedPaths;
        }

        @Override
        public boolean isSucceeded() {
            return true;
        }
    }

    /**
     * 把失败原因和能否重试分开记录，调用方不用从报错文案里猜。
     */
    @Getter
    @EqualsAndHashCode
    final class FailureOutcome implements ToolOutcome {
        private final String errorCode; // 结构化错误码
        private final String message; // 可读失败消息
        private final boolean retryable; // 是否支持重试

        public FailureOutcome(String errorCode, String message, boolean isRetryable) {
            this.errorCode = Checks.isNotBlank(errorCode, "errorCode 不能为空");
            this.message = Checks.isNotBlank(message, "message 不能为空");
            this.retryable = isRetryable;
        }

        public String errorCode() {
            return errorCode;
        }

        public String message() {
            return message;
        }

        @Override
        public boolean isSucceeded() {
            return false;
        }
    }
}
