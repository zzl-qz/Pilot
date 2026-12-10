// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.verify;

import java.util.List;

import com.pilot.core.ledger.ToolOutcome;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 跨构建工具的统一结构化验证报告，可直接转换为 {@link ToolOutcome.VerifyOutcome} 写入运行账本。
 */
public record VerifyReport(String adapterName, boolean isPassed, int passedCount, int failedCount, int skippedCount,
    List<TestFailureDetail> failures, String summary) {
    public VerifyReport {
        String rawAdapter = adapterName;
        adapterName = Checks.isNotBlank(rawAdapter, () -> new IllegalArgumentException(
            "Adapter name \"" + rawAdapter + "\" is invalid: expected non-blank adapter name"));
        Checks.isTrue(passedCount >= 0 && failedCount >= 0 && skippedCount >= 0,
            () -> new IllegalArgumentException("Counts [" + passedCount + ", " + failedCount + ", " + skippedCount
                + "] are invalid: expected all counts >= 0"));
        failures = Copies.list(failures);
        summary = Copies.trimmed(summary);
    }

    /**
     * 将验证报告转换为写入 {@link com.pilot.core.ledger.RunLedger} 的强类型验证结果。
     *
     * <p>示例：{@code ToolOutcome.VerifyOutcome outcome = report.toToolOutcome();}
     */
    public ToolOutcome.VerifyOutcome toToolOutcome() {
        List<String> failureLines =
            failures.stream().map(TestFailureDetail::formatSummary).filter(item -> !item.isBlank()).toList();
        return new ToolOutcome.VerifyOutcome(adapterName, isPassed && failedCount == 0, passedCount, failedCount,
            failureLines);
    }
}
