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

import com.pilot.core.index.CodeGraph;
import com.pilot.core.index.CodeIndex;
import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import lombok.extern.slf4j.Slf4j;

/**
 * 增量验证协调器：根据改动文件推导定向测试列表、选择合适的结构化解析器，并将验证事实写入运行账本
 */
@Slf4j
public class VerifyCoordinator implements AutoCloseable {

    public static final int DEFAULT_MAX_SUGGESTED_TESTS = 6; // 单次提示默认最多返回的增量测试推荐条数

    private static final Duration INDEX_REFRESH_COOLDOWN = Duration.ofSeconds(2); // 工作区代码索引刷新冷却时间
    private static final Pattern EMPTY = Pattern.compile("(?im)^\\s*(?:\\[info]\\s*)?(?:"
            + "no tests? (?:found|ran|collected|to run)\\b|tests are skipped\\b|collected 0 items\\b"
            + "|tests?\\s+0\\s*[;\\r\\n]|tests?:\\s*(?:0 passed,\\s*)?0 total\\b"
            + "|tests?:\\s*\\d+ skipped,\\s*\\d+ total\\b|(?:0 passed,\\s*)?\\d+ skipped in [\\d.]+s\\b)"); // 空测试或全跳过输出特征
    private static final Pattern FAILED = Pattern.compile("(?im)^\\s*(?:tests?:?\\s+(?:[^\\n]*?[, ]+)?"
            + "[1-9]\\d* failed\\b|[1-9]\\d* failed(?:,| in )|FAILURES!!!\\s*$)"); // 零退出码下的测试失败特征
    private static final Pattern ANSI = Pattern.compile("\\x1b\\[[0-9;]*m"); // ANSI 颜色控制序列

    private final List<VerifyAdapter> adapters; // 已注册的验证适配器列表
    private final Object indexLock = new Object(); // 缓存代码索引的并发同步锁
    private Path cachedWorkspace; // 当前缓存索引对应的规范化工作区路径
    private CodeIndex cachedIndex; // 复用的工作区代码索引实例

    /**
     * 使用默认适配器列表（Maven Surefire、Node/Vitest/Jest、通用编译器）构造协调器
     */
    public static VerifyCoordinator createDefault() {
        return new VerifyCoordinator(
                List.of(new MavenSurefireAdapter(), new NodeTestAdapter(), new GenericCompilerAdapter()));
    }

    /** 使用给定适配器列表构造协调器，要求至少提供一个适配器 */
    public VerifyCoordinator(List<VerifyAdapter> adapters) {
        Checks.isTrue(adapters != null && !adapters.isEmpty(), "验证适配器列表不能为空");
        this.adapters = List.copyOf(adapters);
    }

    /**
     * 使用本次输出否决矛盾的零退出码；未知格式的自定义测试仍按项目约定使用退出码
     */
    public static String testCheck(String command, int exitCode, String output) {
        return testCheck(command, exitCode, output, null);
    }

    public static String testCheck(String command, int exitCode, String output, VerifyReport freshXml) {
        return testCheck(command, exitCode, output, freshXml, null, null);
    }

    /** 综合命令退出码、控制台输出、新鲜 Surefire XML 和占位脚本检测，拦截“退出码 0 实则失败或空跑”的假绿灯 */
    public static String testCheck(String command, int exitCode, String output, VerifyReport freshXml, Path directory,
            String invocation) {
        String check = command + " → exit " + exitCode;
        if (exitCode != 0) {
            return check;
        }
        String text = ANSI.matcher(output == null ? "" : output).replaceAll("");

        // 1. 收集本次进程输出与新鲜 XML 解析得到的测试报告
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

        // 2. 拦截“退出码为 0 但实际存在失败或未执行有效用例”的假通过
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
     * 返回当前工作区支持的全部验证适配器清单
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
     * 仅按实际改动文件受影响的语言生态筛选验证适配器，避免纯前端/样式改动误选 Maven 全仓测试适配器
     */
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
            if (matchesScopedAdapter(adapter, workspace, needsMaven, needsNode)) matched.add(adapter);
        }
        return List.copyOf(matched);
    }

    /** 判断单个适配器是否命中本次改动受影响的语言生态（通用编译器适配器始终按工作区兜底） */
    private static boolean matchesScopedAdapter(VerifyAdapter adapter, Path workspace, boolean needsMaven,
            boolean needsNode) {
        return switch (adapter.getAdapterName()) {
            case "maven-surefire" -> needsMaven && adapter.canVerifyWorkspace(workspace);
            case "node-test" -> needsNode;
            default -> adapter.canVerifyWorkspace(workspace);
        };
    }

    /**
     * 仅按实际改动模块与语言生态推导受影响的测试套件，不触发无关语言或全仓构建
     */
    public List<ProjectTestDetector.DetectedTestSuite> planScopedSuites(Path workspace, Collection<String> changedFiles,
            boolean windows) {
        return ProjectTestDetector.detectAll(workspace, changedFiles, windows);
    }

    /**
     * 基于代码依赖图推导变更文件最先需要运行的定向增量测试文件清单
     */
    public List<String> planIncrementalTests(CodeGraph codeGraph, List<String> changedRelativePaths) {
        Checks.isNotNull(codeGraph, "代码依赖图不能为空");
        return codeGraph.findRelatedTestFiles(changedRelativePaths);
    }

    /**
     * 基于工作区增量索引推导变更文件的优先回归测试清单（目录不可用或索引异常时按 Fail-Open 返回空列表）
     */
    public List<String> suggestIncrementalTests(Path workspace, Collection<String> changedRelativePaths,
            int maxResults) {
        // 入口兜底：工作区不可用、改动列表为空或上限非正数时直接返回空清单
        if (workspace == null || !Files.isDirectory(workspace) || changedRelativePaths == null
                || changedRelativePaths.isEmpty() || maxResults <= 0) {
            return List.of();
        }
        List<String> normalizedPaths = changedRelativePaths.stream().filter(path -> !Texts.isBlank(path)).toList();
        if (normalizedPaths.isEmpty()) {
            return List.of();
        }

        // 刷新工作区代码索引后用依赖图推导关联测试，索引出错按 Fail-Open 返回空列表不阻塞主流程
        try {
            CodeIndex codeIndex = refreshWorkspaceIndex(workspace.toAbsolutePath().normalize());
            List<String> planned = planIncrementalTests(new CodeGraph(codeIndex), normalizedPaths);
            return planned.size() <= maxResults ? planned : List.copyOf(planned.subList(0, maxResults));
        } catch (IOException | RuntimeException failure) {
            log.debug("增量测试推导失败，按 Fail-Open 跳过: {}", workspace, failure);
            return List.of();
        }
    }

    /**
     * 将增量测试候选清单格式化为紧凑提示块；无候选时返回空字符串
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

    /**
     * 将增量测试文件与改动域翻译为跨生态可执行定向命令清单（优先快定向脚本与单测过滤）
     */
    public List<String> recommendTargetedCommands(Path workspace, Collection<String> changedFiles) {
        return recommendTargetedCommands(workspace, changedFiles, HostOs.isWindows());
    }

    /** 指定目标平台（Windows / POSIX）推导本次改动对应的跨生态定向测试命令 */
    public List<String> recommendTargetedCommands(Path workspace, Collection<String> changedFiles, boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace) || changedFiles == null || changedFiles.isEmpty()) {
            return List.of();
        }
        Path root = workspace.toAbsolutePath().normalize();
        List<String> relatedTests = suggestIncrementalTests(root, changedFiles, DEFAULT_MAX_SUGGESTED_TESTS);
        return recommendCommandsForTests(root, changedFiles, relatedTests, windows);
    }

    /**
     * 已知受影响测试文件清单时直接翻译为跨生态可执行定向命令，避免重复构造工作区代码索引
     */
    public static List<String> recommendCommandsForTests(Path workspace, Collection<String> changedFiles,
            Collection<String> relatedTests) {
        return recommendCommandsForTests(workspace, changedFiles, relatedTests, HostOs.isWindows());
    }

    public static List<String> recommendCommandsForTests(Path workspace, Collection<String> changedFiles,
            Collection<String> relatedTests, boolean windows) {
        return TargetedTestCommandPlanner.recommendCommandsForTests(
                workspace, changedFiles, relatedTests, windows, DEFAULT_MAX_SUGGESTED_TESTS);
    }

    static String buildTargetedCommandForTestFile(Path root, String testRel, boolean windows) {
        return TargetedTestCommandPlanner.buildTargetedCommandForTestFile(root, testRel, windows);
    }

    /**
     * 按适配器名或工作区自动探测解析输出，返回统一结构化验证报告；未知显式适配器名立即失败
     */
    public VerifyReport parseOutput(Path workspace, String preferredAdapterName, String rawOutput, int exitCode) {
        VerifyAdapter selected = selectAdapter(workspace, preferredAdapterName);
        return selected.parseOutput(workspace, rawOutput, exitCode);
    }

    /**
     * 将结构化验证报告作为不可变事实追加到运行账本
     */
    public void recordReport(VerifyReport report, String sourceVersion, RunLedger ledger) {
        Checks.isNotNull(report, "验证报告不能为空");
        Checks.isNotNull(ledger, "运行账本不能为空");
        ledger.appendEntry(new LedgerEntry.VerificationEntry(report.toToolOutcome(), sourceVersion, Instant.now()));
    }

    /** 关闭并释放缓存的工作区代码索引句柄 */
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

    /** 在同步锁下按冷却窗口增量刷新工作区代码索引 */
    private CodeIndex refreshWorkspaceIndex(Path normalizedWorkspace) throws IOException {
        synchronized (indexLock) {
            ensureWorkspaceIndex(normalizedWorkspace);
            cachedIndex.refreshWorkspace(INDEX_REFRESH_COOLDOWN);
            return cachedIndex;
        }
    }

    /** 确保缓存索引指向当前工作区；切工作区时先关闭旧索引防句柄泄漏 */
    private void ensureWorkspaceIndex(Path normalizedWorkspace) throws IOException {
        if (cachedIndex != null && normalizedWorkspace.equals(cachedWorkspace)) return;
        if (cachedIndex != null) cachedIndex.close();
        cachedWorkspace = normalizedWorkspace;
        cachedIndex = new CodeIndex(normalizedWorkspace);
    }

    /** 优先选用显式指定的适配器，否则取工作区自动探测的首个适配器（都没命中则回退末尾通用编译器） */
    private VerifyAdapter selectAdapter(Path workspace, String preferredAdapterName) {
        if (!Texts.isBlank(preferredAdapterName)) {
            return findNamedAdapter(preferredAdapterName.strip());
        }
        List<VerifyAdapter> detected = detectAdapters(workspace);
        return detected.isEmpty() ? adapters.getLast() : detected.getFirst();
    }

    /** 按精确名称查找已注册适配器，找不到时列出所有可用名直接报错 */
    private VerifyAdapter findNamedAdapter(String targetName) {
        VerifyAdapter matched = adapters.stream()
                .filter(adapter -> adapter.getAdapterName().equals(targetName))
                .findFirst()
                .orElse(null);
        return Checks.isNotNull(matched, () -> {
            List<String> known = adapters.stream().map(VerifyAdapter::getAdapterName).toList();
            return new IllegalArgumentException("未知的验证适配器：" + targetName + "，可用适配器：" + known);
        });
    }
}
