package com.pilot.core.verify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.index.CodeGraph;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;

/**
 * 跨生态定向测试命令规划器：将改动文件与关联测试文件翻译为 Maven、Gradle、Node、Cargo、Pytest、Go 的精准执行命令
 */
final class TargetedTestCommandPlanner {

    private static final long MAX_MANIFEST_BYTES = 128L * 1024; // 读取清单文件以推断运行器的大小上限

    private TargetedTestCommandPlanner() {
    }

    /**
     * 基于改动文件与候选关联测试推导跨生态定向测试命令（优先快定向脚本，再回退单文件单测）
     */
    static List<String> recommendCommandsForTests(Path workspace, Collection<String> changedFiles,
            Collection<String> relatedTests, boolean windows, int maxCommands) {
        if (workspace == null || !Files.isDirectory(workspace) || maxCommands <= 0) {
            return List.of();
        }
        Path root = workspace.toAbsolutePath().normalize();
        Set<String> commands = new LinkedHashSet<>();

        // 1. 优先匹配受影响 Node 子项目中的域级检查脚本
        collectNodeDomainCommands(root, changedFiles, windows, maxCommands, commands);
        if (commands.size() >= maxCommands) return List.copyOf(commands);

        // 2. 合并依赖图推荐测试与本次直接修改的测试文件，并翻译为精准单文件命令
        Set<String> candidateTests = new LinkedHashSet<>();
        if (relatedTests != null) candidateTests.addAll(relatedTests);
        collectChangedTestFiles(changedFiles, candidateTests);
        for (String testRel : candidateTests) {
            String cmd = buildTargetedCommandForTestFile(root, testRel, windows);
            if (cmd.isBlank()) continue;
            commands.add(cmd);
            if (commands.size() >= maxCommands) break;
        }
        return List.copyOf(commands);
    }

    private static void collectNodeDomainCommands(Path root, Collection<String> changedFiles, boolean windows,
            int maxCommands, Set<String> commands) {
        if (changedFiles == null || changedFiles.isEmpty()) return;
        for (Path project : collectAffectedNodeProjects(root, changedFiles)) {
            addNodeProjectScripts(root, project, changedFiles, windows, maxCommands, commands);
            if (commands.size() >= maxCommands) return;
        }
    }

    private static Set<Path> collectAffectedNodeProjects(Path root, Collection<String> changedFiles) {
        Set<Path> nodeProjects = new LinkedHashSet<>();
        for (String raw : changedFiles) {
            Path project = ProjectTestDetector.projectForFile(root, raw);
            if (project != null && Files.isRegularFile(project.resolve("package.json"))) nodeProjects.add(project);
        }
        return nodeProjects;
    }

    private static void addNodeProjectScripts(Path root, Path project, Collection<String> changedFiles, boolean windows,
            int maxCommands, Set<String> commands) {
        for (String cmd : ProjectTestDetector.findTargetedNodeScripts(project, changedFiles, windows)) {
            commands.add(VerificationCheck.scopedCommand(root, project, cmd));
            if (commands.size() >= maxCommands) return;
        }
    }

    private static void collectChangedTestFiles(Collection<String> changedFiles, Set<String> candidateTests) {
        if (changedFiles == null) return;
        for (String raw : changedFiles) {
            if (!Texts.isBlank(raw) && CodeGraph.isTestPath(raw)) candidateTests.add(raw.strip().replace('\\', '/'));
        }
    }

    /**
     * 将单个测试文件相对路径翻译为对应生态的精准可执行命令
     */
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
        if (!ProjectTestDetector.hasGradleManifest(projectDir) && !ProjectTestDetector.hasGradleManifest(root)) {
            return "";
        }
        Path gradleRoot = ProjectTestDetector.findGradleSettingsRoot(root, projectDir);
        if (gradleRoot == null) gradleRoot = projectDir;
        String task = "test";
        if (!projectDir.equals(gradleRoot) && projectDir.startsWith(gradleRoot)) {
            String rel = gradleRoot.relativize(projectDir).toString().replace('\\', '/');
            task = ":" + rel.replace('/', ':') + ":test";
        }
        return VerificationCheck.scopedCommand(root, gradleRoot,
                ProjectTestDetector.gradleTaskCommand(gradleRoot, task + " --tests " + className, windows));
    }

    private static String buildNodeTargetedCommand(Path root, Path projectDir, String relInProject, boolean windows) {
        String lower = relInProject.toLowerCase(Locale.ROOT);
        if (lower.startsWith("scripts/check-") || lower.startsWith("scripts/verify-")) {
            return VerificationCheck.scopedCommand(root, projectDir, "node " + relInProject);
        }
        String lowerPkg = readSmallFile(projectDir.resolve("package.json")).toLowerCase(Locale.ROOT);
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
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_MANIFEST_BYTES) {
                return "";
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }
}
