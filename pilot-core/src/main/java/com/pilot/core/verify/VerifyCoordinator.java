// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.verify;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import com.pilot.core.index.CodeGraph;
import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/**
 * 增量验证协调器：根据改动文件推导定向测试列表、选择合适的结构化解析器，并将事实写入 {@link RunLedger}。
 */
public final class VerifyCoordinator {
    private final List<VerifyAdapter> adapters;

    /**
     * 使用默认适配器列表（Maven Surefire、Node/Vitest/Jest、通用编译器）构造协调器。
     *
     * <p>示例：{@code VerifyCoordinator coordinator = VerifyCoordinator.createDefault();}
     */
    public static VerifyCoordinator createDefault() {
        return new VerifyCoordinator(
            List.of(new MavenSurefireAdapter(), new NodeTestAdapter(), new GenericCompilerAdapter()));
    }

    /**
     * 使用自定义适配器列表构造验证协调器。
     *
     * <p>示例：{@code VerifyCoordinator coordinator = new VerifyCoordinator(List.of(new NodeTestAdapter()));}
     */
    public VerifyCoordinator(List<VerifyAdapter> adapters) {
        Checks.isTrue(adapters != null && !adapters.isEmpty(),
            () -> new IllegalArgumentException("Adapters list is empty: expected at least one VerifyAdapter"));
        this.adapters = List.copyOf(adapters);
    }

    /**
     * 返回当前工作区支持的全部验证适配器清单。
     *
     * <p>示例：{@code List<VerifyAdapter> active = coordinator.detectAdapters(workspace);}
     */
    public List<VerifyAdapter> detectAdapters(Path workspace) {
        List<VerifyAdapter> matched = new ArrayList<>();
        for (VerifyAdapter adapter : adapters) {
            if (adapter.canVerifyWorkspace(workspace)) {
                matched.add(adapter);
            }
        }
        return List.copyOf(matched);
    }

    /**
     * 基于代码依赖图推导变更文件最先需要运行的定向增量测试文件清单。
     *
     * <p>示例：{@code List<String> tests = coordinator.planIncrementalTests(graph, changedPaths);}
     */
    public List<String> planIncrementalTests(CodeGraph codeGraph, List<String> changedRelativePaths) {
        Checks.isNotNull(codeGraph,
            () -> new IllegalArgumentException("CodeGraph null is invalid: expected non-null CodeGraph"));
        return codeGraph.findRelatedTestFiles(changedRelativePaths);
    }

    /**
     * 按适配器名或工作区自动探测解析输出，返回统一结构化验证报告；未知显式适配器名立即失败。
     *
     * <p>示例：{@code VerifyReport report = coordinator.parseOutput(workspace, "maven-surefire", log, 0);}
     */
    public VerifyReport parseOutput(Path workspace, String preferredAdapterName, String rawOutput, int exitCode) {
        VerifyAdapter selected = selectAdapter(workspace, preferredAdapterName);
        return selected.parseOutput(workspace, rawOutput, exitCode);
    }

    /**
     * 将结构化验证报告作为不可变事实追加到 {@link RunLedger}。
     *
     * <p>示例：{@code coordinator.recordReport(report, "rev-1", ledger);}
     */
    public void recordReport(VerifyReport report, String sourceVersion, RunLedger ledger) {
        Checks.isTrue(report != null && ledger != null, () -> new IllegalArgumentException(
            "Report or ledger is null: expected non-null VerifyReport and RunLedger"));
        ledger.appendEntry(new LedgerEntry.VerificationEntry(report.toToolOutcome(), sourceVersion, Instant.now()));
    }

    private VerifyAdapter selectAdapter(Path workspace, String preferredAdapterName) {
        if (!Texts.isBlank(preferredAdapterName)) {
            return findNamedAdapter(preferredAdapterName.strip());
        }
        List<VerifyAdapter> detected = detectAdapters(workspace);
        return detected.isEmpty() ? adapters.getLast() : detected.getFirst();
    }

    private VerifyAdapter findNamedAdapter(String targetName) {
        VerifyAdapter matched =
            adapters.stream().filter(adapter -> adapter.getAdapterName().equals(targetName)).findFirst().orElse(null);
        return Checks.isNotNull(matched, () -> {
            List<String> known = adapters.stream().map(VerifyAdapter::getAdapterName).toList();
            return new IllegalArgumentException(
                "Verify adapter \"" + targetName + "\" is unknown: expected one of " + known);
        });
    }
}
