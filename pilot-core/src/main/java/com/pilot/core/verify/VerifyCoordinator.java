// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.verify;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.index.CodeGraph;
import com.pilot.core.index.CodeIndex;
import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.FileNames;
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

    /** 将增量测试文件与改动域直接翻译为跨生态可执行定向命令清单（优先快定向脚本与单测过滤，避免全量慢套件）。 */
    public List<String> recommendTargetedCommands(Path workspace, Collection<String> changedFiles) {
        return recommendTargetedCommands(workspace, changedFiles, HostOs.isWindows());
    }

    public List<String> recommendTargetedCommands(Path workspace, Collection<String> changedFiles, boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace) || changedFiles == null || changedFiles.isEmpty()) {
            return List.of();
        }
        Path root = workspace.toAbsolutePath().normalize();
        List<String> relatedTests = suggestIncrementalTests(root, changedFiles, DEFAULT_MAX_SUGGESTED_TESTS);
        return recommendCommandsForTests(root, changedFiles, relatedTests, windows);
    }

    /** 已知受影响测试文件清单时直接翻译为跨生态可执行定向命令，避免重复构造工作区代码索引。 */
    public static List<String> recommendCommandsForTests(Path workspace, Collection<String> changedFiles,
        Collection<String> relatedTests) {
        return recommendCommandsForTests(workspace, changedFiles, relatedTests, HostOs.isWindows());
    }

    public static List<String> recommendCommandsForTests(Path workspace, Collection<String> changedFiles,
        Collection<String> relatedTests, boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of();
        }
        Path root = workspace.toAbsolutePath().normalize();
        Set<String> commands = new LinkedHashSet<>();
        if (changedFiles != null && !changedFiles.isEmpty()) {
            Set<Path> nodeProjects = new LinkedHashSet<>();
            for (String raw : changedFiles) {
                Path project = ProjectTestDetector.projectForFile(root, raw);
                if (project != null && Files.isRegularFile(project.resolve("package.json"))) {
                    nodeProjects.add(project);
                }
            }
            for (Path project : nodeProjects) {
                for (String cmd : ProjectTestDetector.findTargetedNodeScripts(project, changedFiles, windows)) {
                    commands.add(VerificationCheck.scopedCommand(root, project, cmd));
                    if (commands.size() >= DEFAULT_MAX_SUGGESTED_TESTS) {
                        return List.copyOf(commands);
                    }
                }
            }
        }
        Set<String> candidateTests = new LinkedHashSet<>();
        if (relatedTests != null) {
            candidateTests.addAll(relatedTests);
        }
        if (changedFiles != null) {
            for (String raw : changedFiles) {
                if (!Texts.isBlank(raw) && CodeGraph.isTestPath(raw)) {
                    candidateTests.add(raw.strip().replace('\\', '/'));
                }
            }
        }
        for (String testRel : candidateTests) {
            String cmd = buildTargetedCommandForTestFile(root, testRel, windows);
            if (!cmd.isBlank()) {
                commands.add(cmd);
                if (commands.size() >= DEFAULT_MAX_SUGGESTED_TESTS) {
                    break;
                }
            }
        }
        return List.copyOf(commands);
    }

    /** 将单个测试文件相对路径翻译为对应生态的精准可执行命令（覆盖 Maven/Gradle/Vitest/Jest/Node/Cargo/Pytest/Go）。 */
    static String buildTargetedCommandForTestFile(Path root, String testRel, boolean windows) {
        if (root == null || Texts.isBlank(testRel)) {
            return "";
        }
        String norm = testRel.strip().replace('\\', '/');
        String lower = norm.toLowerCase(Locale.ROOT);
        Path project = ProjectTestDetector.projectForFile(root, norm);
        Path base = project != null ? project : root;
        String relInProject = base.equals(root) ? norm : root.resolve(norm).startsWith(base)
            ? base.relativize(root.resolve(norm)).toString().replace('\\', '/') : norm;
        if (lower.endsWith(".java") || lower.endsWith(".kt") || lower.endsWith(".groovy")) {
            return buildJvmTargetedCommand(root, base, norm, windows);
        }
        if (lower.endsWith("_test.go")) {
            int slash = relInProject.lastIndexOf('/');
            String pkg = slash < 0 ? "." : "./" + relInProject.substring(0, slash);
            return VerificationCheck.scopedCommand(root, base, "go test " + pkg);
        }
        if (lower.endsWith(".rs")) {
            return buildRustTargetedCommand(root, base, relInProject);
        }
        if (lower.endsWith(".py")) {
            return buildPythonTargetedCommand(root, base, relInProject, windows);
        }
        if (lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".js") || lower.endsWith(".jsx")
            || lower.endsWith(".mjs") || lower.endsWith(".cjs")) {
            return buildNodeTargetedCommand(root, base, relInProject, windows);
        }
        return "";
    }

    private static String buildJvmTargetedCommand(Path root, Path projectDir, String normRel, boolean windows) {
        String className = FileNames.stem(normRel);
        if (className.isBlank()) {
            return "";
        }
        if (Files.isRegularFile(projectDir.resolve("pom.xml")) || Files.isRegularFile(root.resolve("pom.xml"))) {
            Path mvnRoot = Files.isRegularFile(root.resolve("pom.xml")) ? root : projectDir;
            String modArg = !projectDir.equals(mvnRoot) && projectDir.startsWith(mvnRoot)
                ? "-pl " + mvnRoot.relativize(projectDir).toString().replace('\\', '/') + " " : "";
            return VerificationCheck.scopedCommand(root, mvnRoot,
                ProjectTestDetector.mavenGoalCommand(mvnRoot, modArg + "-Dtest=" + className + " test", windows));
        }
        if (ProjectTestDetector.hasGradleManifest(projectDir) || ProjectTestDetector.hasGradleManifest(root)) {
            Path gradleRoot = ProjectTestDetector.findGradleSettingsRoot(root, projectDir);
            if (gradleRoot == null) {
                gradleRoot = projectDir;
            }
            String task = "test";
            if (!projectDir.equals(gradleRoot) && projectDir.startsWith(gradleRoot)) {
                String rel = gradleRoot.relativize(projectDir).toString().replace('\\', '/');
                task = ":" + rel.replace('/', ':') + ":test";
            }
            return VerificationCheck.scopedCommand(root, gradleRoot,
                ProjectTestDetector.gradleTaskCommand(gradleRoot, task + " --tests " + className, windows));
        }
        return "";
    }

    private static String buildNodeTargetedCommand(Path root, Path projectDir, String relInProject, boolean windows) {
        String lower = relInProject.toLowerCase(Locale.ROOT);
        if (lower.startsWith("scripts/check-") || lower.startsWith("scripts/verify-")) {
            return VerificationCheck.scopedCommand(root, projectDir, "node " + relInProject);
        }
        String pkgText = readSmallFile(projectDir.resolve("package.json"));
        String lowerPkg = pkgText.toLowerCase(Locale.ROOT);
        String npx = windows ? "npx.cmd" : "npx";
        if (lowerPkg.contains("\"vitest\"") || Files.isRegularFile(projectDir.resolve("vitest.config.ts"))
            || Files.isRegularFile(projectDir.resolve("vitest.config.js"))
            || Files.isRegularFile(projectDir.resolve("vitest.config.mjs"))) {
            return VerificationCheck.scopedCommand(root, projectDir, npx + " vitest run " + relInProject);
        }
        if (lowerPkg.contains("\"jest\"") || Files.isRegularFile(projectDir.resolve("jest.config.ts"))
            || Files.isRegularFile(projectDir.resolve("jest.config.js"))
            || Files.isRegularFile(projectDir.resolve("jest.config.cjs"))) {
            return VerificationCheck.scopedCommand(root, projectDir, npx + " jest " + relInProject);
        }
        return VerificationCheck.scopedCommand(root, projectDir, "node --test " + relInProject);
    }

    private static String buildRustTargetedCommand(Path root, Path crateDir, String relInCrate) {
        String crateName = extractCargoPackageName(crateDir.resolve("Cargo.toml"));
        String stem = FileNames.stem(relInCrate);
        String pkgFlag = crateName.isEmpty() ? "" : "-p " + crateName + " ";
        String target = relInCrate.startsWith("tests/") ? "--test " + stem : stem;
        Path cargoRoot = crateDir;
        Path cursor = crateDir.getParent();
        while (cursor != null && cursor.startsWith(root)) {
            if (ProjectTestFileScanner.hasCargoWorkspaceSection(cursor.resolve("Cargo.toml"))) {
                cargoRoot = cursor;
                break;
            }
            if (cursor.equals(root)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return VerificationCheck.scopedCommand(root, cargoRoot, ("cargo test " + pkgFlag + target).strip());
    }

    private static String buildPythonTargetedCommand(Path root, Path projectDir, String relInProject, boolean windows) {
        String pytestBin = "pytest";
        for (String venv : List.of(".venv", "venv")) {
            Path bin = windows ? projectDir.resolve(venv).resolve("Scripts/pytest.exe")
                : projectDir.resolve(venv).resolve("bin/pytest");
            if (Files.isRegularFile(bin)) {
                pytestBin = windows ? venv + "\\Scripts\\pytest.exe" : venv + "/bin/pytest";
                break;
            }
        }
        if ("pytest".equals(pytestBin) && Files.isRegularFile(projectDir.resolve("uv.lock"))) {
            pytestBin = "uv run pytest";
        } else if ("pytest".equals(pytestBin) && Files.isRegularFile(projectDir.resolve("poetry.lock"))) {
            pytestBin = "poetry run pytest";
        }
        return VerificationCheck.scopedCommand(root, projectDir, pytestBin + " -q " + relInProject);
    }

    private static String extractCargoPackageName(Path cargoToml) {
        String text = readSmallFile(cargoToml);
        boolean inPkg = false;
        for (String line : text.lines().toList()) {
            String s = line.strip();
            if (s.startsWith("[")) {
                inPkg = "[package]".equals(s);
                continue;
            }
            if (inPkg && s.startsWith("name") && s.contains("=")) {
                String raw = s.substring(s.indexOf('=') + 1).strip();
                return raw.replace("\"", "").replace("'", "").strip();
            }
        }
        return "";
    }

    private static String readSmallFile(Path file) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 128L * 1024) {
                return "";
            }
            return Files.readString(file);
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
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
