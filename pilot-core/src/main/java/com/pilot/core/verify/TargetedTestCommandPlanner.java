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

    /** 遍历本次改动涉及的 Node 子项目，收集对应域级检查脚本直到凑满上限 */
    private static void collectNodeDomainCommands(Path root, Collection<String> changedFiles, boolean windows,
            int maxCommands, Set<String> commands) {
        if (changedFiles == null || changedFiles.isEmpty()) return;
        for (Path project : collectAffectedNodeProjects(root, changedFiles)) {
            addNodeProjectScripts(root, project, changedFiles, windows, maxCommands, commands);
            if (commands.size() >= maxCommands) return;
        }
    }

    /** 找出改动文件所属的且包含 package.json 的全部 Node 子项目根目录 */
    private static Set<Path> collectAffectedNodeProjects(Path root, Collection<String> changedFiles) {
        Set<Path> nodeProjects = new LinkedHashSet<>();
        for (String raw : changedFiles) {
            Path project = ProjectTestDetector.projectForFile(root, raw);
            if (project != null && Files.isRegularFile(project.resolve("package.json"))) nodeProjects.add(project);
        }
        return nodeProjects;
    }

    /** 把单个 Node 子项目匹配到的域脚本包上子目录上下文后加入命令集合 */
    private static void addNodeProjectScripts(Path root, Path project, Collection<String> changedFiles, boolean windows,
            int maxCommands, Set<String> commands) {
        for (String cmd : ProjectTestDetector.findTargetedNodeScripts(project, changedFiles, windows)) {
            commands.add(VerificationCheck.scopedCommand(root, project, cmd));
            if (commands.size() >= maxCommands) return;
        }
    }

    /** 把本次直接改动的测试文件也并入候选列表，避免漏跑新写或修改的用例 */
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

        // 先定位测试文件归属的子项目根，并算出文件相对于该子项目的路径
        String norm = testRel.strip().replace('\\', '/');
        String lower = norm.toLowerCase(Locale.ROOT);
        Path project = ProjectTestDetector.projectForFile(root, norm);
        Path base = project != null ? project : root;
        String relInProject = base.equals(root) ? norm : root.resolve(norm).startsWith(base)
                ? base.relativize(root.resolve(norm)).toString().replace('\\', '/') : norm;

        // 按语言后缀路由到对应生态的定向命令构造器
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

    /** 构造 Maven（-pl 模块 + -Dtest=类名）或 Gradle（:子模块:test --tests 类名）单类测试命令 */
    private static String buildJvmTargetedCommand(Path root, Path projectDir, String normRel, boolean windows) {
        String className = FileNames.stem(normRel);
        if (className.isBlank()) {
            return "";
        }

        // 优先走 Maven：多模块仓从根 pom 跑并拼 -pl，避免漏掉父 POM 依赖解析
        if (Files.isRegularFile(projectDir.resolve("pom.xml")) || Files.isRegularFile(root.resolve("pom.xml"))) {
            Path mvnRoot = Files.isRegularFile(root.resolve("pom.xml")) ? root : projectDir;
            String modArg = !projectDir.equals(mvnRoot) && projectDir.startsWith(mvnRoot)
                    ? "-pl " + mvnRoot.relativize(projectDir).toString().replace('\\', '/') + " " : "";
            return VerificationCheck.scopedCommand(root, mvnRoot,
                    ProjectTestDetector.mavenGoalCommand(mvnRoot, modArg + "-Dtest=" + className + " test", windows));
        }

        // 其次走 Gradle：向上找 settings.gradle 根，把子目录路径转成 :sub:test 任务名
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

    /** 构造 Node 单文件测试命令：检查脚本直跑 node，其余按 Vitest -> Jest -> node --test 顺位探测 */
    private static String buildNodeTargetedCommand(Path root, Path projectDir, String relInProject, boolean windows) {
        // 项目自带的 scripts/check-* / verify-* 脚本直接用 node 执行
        String lower = relInProject.toLowerCase(Locale.ROOT);
        if (lower.startsWith("scripts/check-") || lower.startsWith("scripts/verify-")) {
            return VerificationCheck.scopedCommand(root, projectDir, "node " + relInProject);
        }

        // 根据 package.json 依赖和配置文件依次识别 Vitest、Jest，否则回退内置 node --test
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

    /** 构造 Cargo 定向测试命令，自动定位外层 workspace 根目录并在多 crate 仓里附带 -p 包名 */
    private static String buildRustTargetedCommand(Path root, Path crateDir, String relInCrate) {
        // 集成测试目录 tests/ 下用 --test <stem>，源码内联测试直接按模块名过滤
        String crateName = extractCargoPackageName(crateDir.resolve("Cargo.toml"));
        String stem = FileNames.stem(relInCrate);
        String pkgFlag = crateName.isEmpty() ? "" : "-p " + crateName + " ";
        String target = relInCrate.startsWith("tests/") ? "--test " + stem : stem;

        // 向上查找包含 [workspace] 的 Cargo.toml，保证在 workspace 根执行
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

    /** 构造 Python 单文件 pytest 命令：优先复用本地虚拟环境，其次走 uv / poetry 封装 */
    private static String buildPythonTargetedCommand(Path root, Path projectDir, String relInProject, boolean windows) {
        // 先找项目内 .venv / venv 自带的 pytest，避免误用到全局缺依赖的 Python
        String pytestBin = "pytest";
        for (String venv : List.of(".venv", "venv")) {
            Path bin = windows ? projectDir.resolve(venv).resolve("Scripts/pytest.exe")
                    : projectDir.resolve(venv).resolve("bin/pytest");
            if (Files.isRegularFile(bin)) {
                pytestBin = windows ? venv + "\\Scripts\\pytest.exe" : venv + "/bin/pytest";
                break;
            }
        }

        // 没找到本地 venv 时，按锁文件回退到 uv run / poetry run
        if ("pytest".equals(pytestBin) && Files.isRegularFile(projectDir.resolve("uv.lock"))) {
            pytestBin = "uv run pytest";
        } else if ("pytest".equals(pytestBin) && Files.isRegularFile(projectDir.resolve("poetry.lock"))) {
            pytestBin = "poetry run pytest";
        }
        return VerificationCheck.scopedCommand(root, projectDir, pytestBin + " -q " + relInProject);
    }

    /** 从 Cargo.toml 的 [package] 段提取 crate 名称，忽略其他表里的同名字段 */
    private static String extractCargoPackageName(Path cargoToml) {
        // 线性扫行并跟踪当前所处 TOML section，只认 [package] 下面的 name = "..."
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

    /** 带体积上限安全读取清单小文件，文件不存在、过大或读取异常一律返回空串 */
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
