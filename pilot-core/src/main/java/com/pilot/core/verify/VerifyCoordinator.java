// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.verify;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.index.CodeGraph;
import com.pilot.core.index.CodeIndex;
import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/**
 * 增量验证协调器：根据改动文件推导定向测试列表、选择合适的结构化解析器，并将事实写入 {@link RunLedger}。
 */
public final class VerifyCoordinator implements AutoCloseable {
    /** 默认单次提示最多返回的增量测试推荐条数。 */
    public static final int DEFAULT_MAX_SUGGESTED_TESTS = 6;
    private static final Logger LOGGER = LoggerFactory.getLogger(VerifyCoordinator.class);
    private static final Duration INDEX_REFRESH_COOLDOWN = Duration.ofSeconds(2);
    private static final Pattern EMPTY = Pattern.compile("(?im)^\\s*(?:\\[info]\\s*)?(?:"
        + "no tests? (?:found|ran|collected|to run)\\b|tests are skipped\\b|collected 0 items\\b"
        + "|tests?\\s+0\\s*[;\\r\\n]|tests?:\\s*(?:0 passed,\\s*)?0 total\\b"
        + "|tests?:\\s*\\d+ skipped,\\s*\\d+ total\\b|(?:0 passed,\\s*)?\\d+ skipped in [\\d.]+s\\b)");
    private static final Pattern FAILED = Pattern.compile("(?im)^\\s*(?:tests?:?\\s+(?:[^\\n]*?[, ]+)?"
        + "[1-9]\\d* failed\\b|[1-9]\\d* failed(?:,| in )|FAILURES!!!\\s*$)");
    private static final Pattern ANSI = Pattern.compile("\\x1b\\[[0-9;]*m");
    private final List<VerifyAdapter> adapters;
    private final Object indexLock = new Object();
    private Path cachedWorkspace;
    private CodeIndex cachedIndex;

    /** 使用本次输出否决矛盾的零退出码。未知格式的自定义测试仍按项目约定使用退出码。 */
    public static String testCheck(String command, int exitCode, String output) {
        return testCheck(command, exitCode, output, null);
    }

    public static String testCheck(String command, int exitCode, String output, VerifyReport freshXml) {
        return testCheck(command, exitCode, output, freshXml, null, null);
    }

    public static String testCheck(String command, int exitCode, String output, VerifyReport freshXml, Path directory,
        String invocation) {
        String check = command + " → exit " + exitCode;
        if (exitCode != 0) {
            return check;
        }
        String text = ANSI.matcher(output == null ? "" : output).replaceAll("");
        List<VerifyReport> reports = new ArrayList<>();
        if (MavenSurefireAdapter.recognizes(text)) {
            reports.add(new MavenSurefireAdapter().parseOutput(null, text, exitCode));
        }
        if (NodeTestAdapter.recognizes(text)) {
            reports.add(new NodeTestAdapter().parseOutput(null, text, exitCode));
        }
        if (freshXml != null && (reports.isEmpty() || freshXml.failedCount() + freshXml.skippedCount() > 0)) {
            reports.add(freshXml);
        }
        if (FAILED.matcher(text).find() || reports.stream().anyMatch(r -> r.failedCount() > 0)) {
            return command + " → TEST_REPORT_FAILED（测试报告未通过，进程退出码 0）";
        }
        if (ProjectTestDetector.runsPlaceholderScript(directory, invocation)
            || (reports.isEmpty() ? EMPTY.matcher(text).find() : reports.stream().noneMatch(VerifyReport::isPassed))) {
            return command + " → NO_TESTS（未执行有效用例，进程退出码 0）";
        }
        return check;
    }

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

    /** 仅按实际改动文件受影响的语言生态筛选验证适配器，避免纯前端/样式改动误选 Maven 全仓测试适配器。 */
    public List<VerifyAdapter> detectAdapters(Path workspace, Collection<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return detectAdapters(workspace);
        }
        List<ProjectTestDetector.DetectedTestSuite> suites =
            planScopedSuites(workspace, changedFiles, HostOs.isWindows());
        boolean needsMaven = suites.stream().anyMatch(s -> "maven".equals(s.ecosystem()));
        boolean needsNode = suites.stream().anyMatch(s -> "node".equals(s.ecosystem()));
        List<VerifyAdapter> matched = new ArrayList<>();
        for (VerifyAdapter adapter : adapters) {
            String name = adapter.getAdapterName();
            if ("maven-surefire".equals(name)) {
                if (needsMaven && adapter.canVerifyWorkspace(workspace)) {
                    matched.add(adapter);
                }
            } else if ("node-test".equals(name)) {
                if (needsNode) {
                    matched.add(adapter);
                }
            } else if (adapter.canVerifyWorkspace(workspace)) {
                matched.add(adapter);
            }
        }
        return List.copyOf(matched);
    }

    /** 仅按实际改动模块与语言生态推导受影响的测试套件，不触发无关语言或全仓构建。 */
    public List<ProjectTestDetector.DetectedTestSuite> planScopedSuites(Path workspace, Collection<String> changedFiles,
        boolean windows) {
        return ProjectTestDetector.detectAll(workspace, changedFiles, windows);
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
     * 基于工作区增量索引推导变更文件的优先回归测试清单（Fail-Open：目录不可用或索引异常时返回空列表）。
     *
     * <p>示例：{@code List<String> tests = coordinator.suggestIncrementalTests(workspace, changedPaths, 6);}
     */
    public List<String> suggestIncrementalTests(Path workspace, Collection<String> changedRelativePaths,
        int maxResults) {
        if (workspace == null || !Files.isDirectory(workspace) || changedRelativePaths == null
            || changedRelativePaths.isEmpty() || maxResults <= 0) {
            return List.of();
        }
        List<String> normalizedPaths = changedRelativePaths.stream().filter(path -> !Texts.isBlank(path)).toList();
        if (normalizedPaths.isEmpty()) {
            return List.of();
        }
        try {
            CodeIndex codeIndex = refreshWorkspaceIndex(workspace.toAbsolutePath().normalize());
            List<String> planned = planIncrementalTests(new CodeGraph(codeIndex), normalizedPaths);
            return planned.size() <= maxResults ? planned : List.copyOf(planned.subList(0, maxResults));
        } catch (IOException | RuntimeException failure) {
            LOGGER.debug("增量测试推导失败，按 Fail-Open 跳过: {}", workspace, failure);
            return List.of();
        }
    }

    /**
     * 将增量测试候选清单格式化为紧凑提示块；无候选时返回空字符串。
     *
     * <p>示例：{@code String hint = VerifyCoordinator.formatIncrementalTestHint(List.of("src/CalcTest.java"));}
     */
    public static String formatIncrementalTestHint(List<String> relatedTests) {
        if (relatedTests == null || relatedTests.isEmpty()) {
            return "";
        }
        StringBuilder hint = new StringBuilder("关联候选测试（基于代码依赖图，建议优先运行）：");
        for (String testPath : relatedTests) {
            if (!Texts.isBlank(testPath)) {
                hint.append("\n- ").append(testPath.strip());
            }
        }
        return hint.toString();
    }

    private CodeIndex refreshWorkspaceIndex(Path normalizedWorkspace) throws IOException {
        synchronized (indexLock) {
            if (cachedIndex == null || !normalizedWorkspace.equals(cachedWorkspace)) {
                if (cachedIndex != null) {
                    cachedIndex.close();
                }
                cachedWorkspace = normalizedWorkspace;
                cachedIndex = new CodeIndex(normalizedWorkspace);
            }
            cachedIndex.refreshWorkspace(INDEX_REFRESH_COOLDOWN);
            return cachedIndex;
        }
    }

    @Override
    public void close() {
        synchronized (indexLock) {
            if (cachedIndex != null) {
                cachedIndex.close();
                cachedIndex = null;
                cachedWorkspace = null;
            }
        }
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
