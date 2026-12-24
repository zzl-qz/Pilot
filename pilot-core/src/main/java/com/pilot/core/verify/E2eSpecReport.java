package com.pilot.core.verify;

import com.pilot.core.util.Sha256;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 确定性 E2E 验收执行报告：汇总每条场景的 PASS / FAIL / UNAVAILABLE 结论、耗时、失败签名与可落盘的 Markdown 证据
 */
public record E2eSpecReport(String specName, String description, Instant executedAt, long totalDurationMs,
                            boolean suiteTimedOut, List<ScenarioResult> results, String persistedReportPath) {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZoneId.systemDefault()); // 报告展示时间格式

    /** 单条场景执行结论：通过、失败或依赖环境不可用 */
    public enum Status {
        PASS, FAIL, UNAVAILABLE
    }

    /** 单条场景的执行结果，包含耗时、归一化失败签名和具体失败点列表 */
    public record ScenarioResult(String id, String name, E2eAcceptanceSpec.ScenarioType type, Status status,
                                 long durationMs, String failureSignature, List<String> failures, String detail) {
        /** 构造时做空值兜底、非负耗时钳制与失败列表不可变拷贝 */
        public ScenarioResult {
            id = id == null ? "" : id;
            name = name == null ? "" : name;
            status = status == null ? Status.FAIL : status;
            durationMs = Math.max(0L, durationMs);
            failureSignature = failureSignature == null ? "" : failureSignature;
            failures = failures == null ? List.of() : List.copyOf(failures);
            detail = detail == null ? "" : detail;
        }

        public boolean passed() {
            return status == Status.PASS;
        }
    }

    /** 构造整份报告时统一兜底默认值并固化场景结果列表 */
    public E2eSpecReport {
        specName = specName == null ? "e2e-suite" : specName;
        description = description == null ? "" : description;
        executedAt = executedAt == null ? Instant.now() : executedAt;
        totalDurationMs = Math.max(0L, totalDurationMs);
        results = results == null ? List.of() : List.copyOf(results);
        persistedReportPath = persistedReportPath == null ? "" : persistedReportPath;
    }

    /** 返回附带已落盘报告相对路径的新副本 */
    public E2eSpecReport withPersistedReportPath(String path) {
        return new E2eSpecReport(
                specName, description, executedAt, totalDurationMs, suiteTimedOut, results, path == null ? "" : path);
    }

    public int totalCount() {
        return results.size();
    }

    public int passedCount() {
        return (int) results.stream().filter(r -> r.status() == Status.PASS).count();
    }

    public int failedCount() {
        return (int) results.stream().filter(r -> r.status() == Status.FAIL).count();
    }

    public int unavailableCount() {
        return (int) results.stream().filter(r -> r.status() == Status.UNAVAILABLE).count();
    }

    /**
     * 全部场景均真实执行通过且未触发套件超时
     */
    public boolean allPassed() {
        return !suiteTimedOut && !results.isEmpty() && failedCount() == 0 && unavailableCount() == 0;
    }

    /**
     * 是否存在显式断言失败或整套件超时
     */
    public boolean hasFailures() {
        return suiteTimedOut || failedCount() > 0;
    }

    /**
     * 无断言失败但包含依赖环境不可用（如浏览器后端未注入）的优雅降级场景
     */
    public boolean degradedUnavailable() {
        return !hasFailures() && unavailableCount() > 0;
    }

    /**
     * 生成稳定归一化的失败签名（供 ConvergenceGuard / CompletionGate 追踪停滞与震荡）
     */
    public String failureSignature() {
        if (!hasFailures()) {
            return "";
        }
        String joined = results.stream()
                .filter(r -> r.status() == Status.FAIL)
                .map(r -> r.id() + ":"
                        + (r.failureSignature().isBlank() ? String.join(";", r.failures()) : r.failureSignature()))
                .collect(Collectors.joining("\n"));
        String basis = (suiteTimedOut ? "SUITE_TIMEOUT\n" : "") + specName + "\n" + joined;
        return "e2e:" + Sha256.hex(basis).substring(0, 12);
    }

    /**
     * 生成紧凑失败摘要，供门禁催办定位根因
     */
    public String failureDigest() {
        if (!hasFailures()) {
            return "";
        }

        // 先拼总览头，若触发整套件硬超时单独标明
        StringBuilder out = new StringBuilder();
        out.append("E2E 套件 `").append(specName).append("` 未通过（通过 ").append(passedCount()).append('/')
                .append(totalCount()).append("，失败 ").append(failedCount()).append("）：");
        if (suiteTimedOut) {
            out.append("\n- 整套件已触发总耗时硬上限");
        }

        // 再逐条列出失败场景与核心报错原因，跳过通过/不可用项
        for (ScenarioResult result : results) {
            if (result.status() != Status.FAIL) {
                continue;
            }
            out.append("\n- [").append(result.id()).append("] ").append(result.name()).append(": ")
                    .append(result.failures().isEmpty() ? result.detail() : String.join("；", result.failures()));
        }
        return out.toString();
    }

    /**
     * 渲染可落盘审阅的 Markdown 证据报告
     */
    public String toMarkdown() {
        StringBuilder out = new StringBuilder();
        out.append("# E2E 验收报告（").append(specName).append("）\n\n");
        if (!description.isBlank()) {
            out.append("- 说明：").append(description).append('\n');
        }
        out.append("- 执行时间：").append(TIME_FMT.format(executedAt)).append('\n');
        out.append("- 总结论：**").append(overallLabel()).append("**\n");
        out.append("- 统计：通过 `").append(passedCount()).append("` / 失败 `").append(failedCount())
                .append("` / 不可用 `").append(unavailableCount()).append("` / 总计 `").append(totalCount())
                .append("`（耗时 `").append(totalDurationMs).append("ms`）\n");
        if (suiteTimedOut) {
            out.append("- 超时标记：**已触发整套件硬超时上限**\n");
        }
        if (!persistedReportPath.isBlank()) {
            out.append("- 报告路径：`").append(persistedReportPath).append("`\n");
        }

        // 渲染场景明细表
        out.append("\n## 场景明细\n\n");
        out.append("| # | ID | 名称 | 类型 | 状态 | 耗时(ms) | 详情 |\n");
        out.append("|---|---|---|---|---|---:|---|\n");
        for (int i = 0; i < results.size(); i++) {
            ScenarioResult r = results.get(i);
            String summary = r.status() == Status.PASS
                    ? (r.detail().isBlank() ? "通过" : r.detail())
                    : (!r.failures().isEmpty() ? String.join("; ", r.failures()) : r.detail());
            out.append("| ").append(i + 1).append(" | `").append(escapeCell(r.id())).append("` | ")
                    .append(escapeCell(r.name())).append(" | `").append(r.type() == null ? "unknown" : r.type().wire())
                    .append("` | **").append(r.status().name()).append("** | ").append(r.durationMs()).append(" | ")
                    .append(escapeCell(summary)).append(" |\n");
        }

        // 若存在失败或降级场景，补充展开明细小节
        boolean anyDetailBlock = results.stream().anyMatch(r -> r.status() != Status.PASS);
        if (anyDetailBlock) {
            out.append("\n## 失败与降级详情\n\n");
            for (ScenarioResult r : results) {
                if (r.status() == Status.PASS) {
                    continue;
                }
                out.append("### [").append(r.status().name()).append("] ").append(r.id())
                        .append(" — ").append(r.name()).append("\n\n");
                for (String failure : r.failures()) {
                    out.append("- ").append(failure).append('\n');
                }
                if (!r.detail().isBlank()) {
                    out.append("- 附加信息：").append(r.detail()).append('\n');
                }
                out.append('\n');
            }
        }
        return out.toString();
    }

    /**
     * 面向工具返回值的精简文本摘要
     */
    public String toSummaryText() {
        // 先写一行结论头（RunE2eSpecTool.checkSummary 会按这个格式回溯解析）和报告落盘位置
        StringBuilder out = new StringBuilder();
        out.append("E2E 验收结果 [").append(specName).append("]: ").append(overallLabel()).append("（通过 ")
                .append(passedCount()).append('/').append(totalCount()).append("，失败 ").append(failedCount())
                .append("，不可用 ").append(unavailableCount()).append("，耗时 ").append(totalDurationMs).append("ms）");
        if (!persistedReportPath.isBlank()) {
            out.append("\n报告已落盘：").append(persistedReportPath);
        }

        // 逐条附带每个场景的状态、耗时和失败/补充说明
        for (ScenarioResult r : results) {
            out.append("\n- [").append(r.status().name()).append("] ").append(r.id()).append(" (")
                    .append(r.type() == null ? "unknown" : r.type().wire()).append(", ").append(r.durationMs())
                    .append("ms): ").append(r.name());
            if (!r.failures().isEmpty()) {
                out.append(" -> ").append(String.join("；", r.failures()));
            } else if (!r.detail().isBlank()) {
                out.append(" -> ").append(r.detail());
            }
        }
        return out.toString();
    }

    /** 算出整份报告的最终状态标签：PASS / FAIL (SUITE_TIMEOUT) / FAIL / UNAVAILABLE */
    private String overallLabel() {
        if (allPassed()) {
            return "PASS";
        }
        if (hasFailures()) {
            return suiteTimedOut ? "FAIL (SUITE_TIMEOUT)" : "FAIL";
        }
        return "UNAVAILABLE";
    }

    /** 转义 Markdown 表格单元格中的竖线与换行，防止把表格结构撑乱 */
    private static String escapeCell(String value) {
        return value == null ? "" : value.strip().replace("|", "\\|").replace("\r\n", " ").replace('\n', ' ');
    }
}
