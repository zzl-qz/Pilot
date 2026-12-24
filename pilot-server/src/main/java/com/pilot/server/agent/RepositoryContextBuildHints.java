package com.pilot.server.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.exec.ProjectToolchainResolver;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.HostOs;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 仓库多语言构建方式与工具链提示生成器：识别根清单、Node/Python 细节、目标 JDK 与静态质量约束。
 */
@Slf4j
final class RepositoryContextBuildHints {

    private static final int MAX_ROOT_STANDALONE_SCRIPTS = 6; // 根 Node 项目最多列出的独立检查脚本数

    private RepositoryContextBuildHints() {
    }

    static String buildHint(Path root) {
        return buildHint(root, HostOs.isWindows(), RepositoryContextBuildHints::isCommandInstalled);
    }

    /** 按仓库实际存在的构建文件推荐命令，一个仓库可以同时有多套构建方式。 */
    static String buildHint(Path root, boolean windows, Predicate<String> commandExists) {
        List<String> rootHints = new ArrayList<>();

        // 1. 逐一识别根目录声明的各类语言/构建清单（多语言混排不短路）
        boolean hasRootMaven = Files.isRegularFile(root.resolve("pom.xml"));
        if (hasRootMaven) {
            boolean hasWrapper =
                Files.isRegularFile(root.resolve("mvnw")) || Files.isRegularFile(root.resolve("mvnw.cmd"));
            rootHints.add(hasWrapper ? "Maven 项目：优先用工作区的 `mvnw`" : "Maven 项目：工作区无 `mvnw`，直接使用系统 `mvn`");
        }
        boolean hasRootGradle =
            Files.isRegularFile(root.resolve("build.gradle")) || Files.isRegularFile(root.resolve("build.gradle.kts"));
        if (hasRootGradle) {
            boolean hasWrapper =
                Files.isRegularFile(root.resolve("gradlew")) || Files.isRegularFile(root.resolve("gradlew.bat"));
            rootHints.add(hasWrapper ? "Gradle 项目：优先用工作区的 `gradlew`" : "Gradle 项目：工作区无 `gradlew`，直接使用系统 `gradle`");
        }
        if (Files.isRegularFile(root.resolve("package.json"))) {
            rootHints.add(buildNodeHint(root));
        }
        boolean hasRootPython = Files.isRegularFile(root.resolve("pyproject.toml"))
            || Files.isRegularFile(root.resolve("requirements.txt"));
        if (hasRootPython) {
            rootHints.add(buildPythonHint(root, windows, commandExists));
        }
        boolean hasRootRust = Files.isRegularFile(root.resolve(CargoProjectHint.MANIFEST));
        if (hasRootRust) {
            rootHints.add(CargoProjectHint.describe(root));
        }
        boolean hasRootGo = Files.isRegularFile(root.resolve("go.mod"));
        if (hasRootGo) {
            rootHints.add("Go 项目：`go build ./...` / `go test ./...`");
        }
        appendSecondaryEcosystemHints(root, rootHints);

        // 2. 拼接工具链约束、Monorepo Node 子包及其他语言子项目提示
        String primary = rootHints.isEmpty() ? "未识别到根目录构建文件，改动后按项目实际情况验证" : String.join("；", rootHints);
        String toolchainSuffix = detectToolchainAndRuleHint(root);
        String nodeHint = MonorepoWorkspaceScanner.formatChildNodeProjectsHint(root);
        String otherSubHint = MonorepoWorkspaceScanner.formatOtherSubprojectsHint(root, hasRootMaven, hasRootGradle,
            hasRootPython, hasRootRust, hasRootGo);
        return primary + toolchainSuffix + nodeHint + otherSubHint;
    }

    /** 按目标系统的 PATH 写法和可执行文件名查找命令。 */
    static boolean isCommandOnPath(String command, String pathEnv, String homeDir, boolean windows) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String augmented = ExecutablePath.augmentDeveloperPath(pathEnv, homeDir, windows);
        List<Path> dirs = new ArrayList<>();
        for (String entry : augmented.split(Pattern.quote(windows ? ";" : ":"))) {
            Path parsed = parsePathEntry(entry);
            if (parsed != null) dirs.add(parsed);
        }
        return ExecutablePath.executableCandidates(dirs.stream(), command, windows).anyMatch(Files::isRegularFile);
    }

    /** 路径可能带引号，单个无效目录也不应影响后面其他位置的探测。 */
    private static Path parsePathEntry(String entry) {
        String clean = entry.strip();
        if (clean.length() >= 2 && clean.startsWith("\"") && clean.endsWith("\"")) {
            clean = clean.substring(1, clean.length() - 1);
        }
        if (clean.isEmpty()) return null;
        try {
            return Path.of(clean);
        } catch (RuntimeException e) {
            log.debug("忽略非法 PATH 条目 ({}): {}", clean, e.getMessage());
            return null;
        }
    }

    /** 补查移动端和其他构建方式，已有明确入口时不要再用通用命令干扰。 */
    private static void appendSecondaryEcosystemHints(Path root, List<String> rootHints) {
        if (Files.isRegularFile(root.resolve("pubspec.yaml"))) {
            rootHints.add("Flutter/Dart 项目：`flutter test` / `dart test`");
        }
        if (Files.isRegularFile(root.resolve("Package.swift"))) {
            rootHints.add("Swift 项目：`swift test` / `swift build`");
        }
        if (Files.isRegularFile(root.resolve("BUILD.bazel")) || Files.isRegularFile(root.resolve("WORKSPACE"))
            || Files.isRegularFile(root.resolve("MODULE.bazel"))) {
            rootHints.add("Bazel 项目：`bazel test //...` / `bazel build //...`");
        }
        // 只有没认出其他构建入口时，才把常见的本机编译文件作为主要线索。
        if (rootHints.isEmpty()
            && (Files.isRegularFile(root.resolve("CMakeLists.txt")) || Files.isRegularFile(root.resolve("Makefile")))) {
            rootHints.add("C/C++ / Make 项目：先检查 Makefile / CMakeLists.txt 目标后构建测试");
        }
    }

    /** 从锁文件看项目惯用的包管理器，再列出项目实际声明的检查脚本。 */
    private static String buildNodeHint(Path root) {
        String pm = Files.isRegularFile(root.resolve("pnpm-lock.yaml")) ? "pnpm"
            : Files.isRegularFile(root.resolve("yarn.lock")) ? "yarn"
                : (Files.isRegularFile(root.resolve("bun.lock")) || Files.isRegularFile(root.resolve("bun.lockb")))
                    ? "bun" : "npm";
        MonorepoWorkspaceScanner.PackageScriptsSummary summary =
            MonorepoWorkspaceScanner.inspectPackageScripts(root.resolve("package.json"));
        List<String> scripts = summary.allScripts();
        List<String> standalone = MonorepoWorkspaceScanner.discoverStandaloneCheckScripts(root);
        // 查类型检查和格式化工具时也要看脚本，配置文件未必就在根目录。
        boolean hasTsOrBiome = Files.isRegularFile(root.resolve("tsconfig.json"))
            || Files.isRegularFile(root.resolve("biome.json")) || Files.isRegularFile(root.resolve("biome.jsonc"))
            || scripts.stream().anyMatch(s -> s.contains("tsc") || s.contains("typecheck") || s.contains("type-check")
                || s.contains("check-types") || s.contains("biome"));
        String safetyNote = hasTsOrBiome ? "；`tsc` 勿传文件路径参数以免忽略 tsconfig.json，勿对未改文件跑 `--write` 格式化" : "";
        String slowNote = summary.isSlowFullTest() ? "；全量 `test` 含慢速套件（如 `jest --runInBand`），优先跑定向脚本或单文件过滤" : "";
        if (scripts.isEmpty() && standalone.isEmpty()) {
            return "Node 项目（" + pm + "）：先看 package.json 的 scripts，再跑 `" + pm + " test` / `" + pm + " run build`"
                + (safetyNote.isEmpty() ? "" : "（" + safetyNote.substring(1) + "）");
        }
        List<String> sections = new ArrayList<>();
        // 优先列出能单独检查某一部分的脚本，再附上整套测试或构建命令。
        if (!summary.getTargetedScripts().isEmpty() || !standalone.isEmpty()) {
            List<String> fastItems = new ArrayList<>();
            summary.getTargetedScripts().forEach(s -> fastItems.add("`" + s + "`"));
            standalone.stream().limit(MAX_ROOT_STANDALONE_SCRIPTS).forEach(s -> fastItems.add("`" + s + "`"));
            sections.add("快定向脚本优先（" + String.join("、", fastItems) + "）");
        }
        if (!summary.getBaseScripts().isEmpty()) {
            String baseList =
                summary.getBaseScripts().stream().map(s -> "`" + s + "`").collect(Collectors.joining("、"));
            sections.add("基础门禁（" + baseList + "）");
        }
        String omittedNote =
            summary.getOmittedCount() > 0 ? "（+" + summary.getOmittedCount() + " 条见 package.json）" : "";
        return "Node 项目（" + pm + "）：" + String.join("；", sections) + omittedNote + "，优先用 `" + pm
            + " run <script>`（避免盲跑 `" + pm + " exec`" + slowNote + safetyNote + "）";
    }

    /** 按本机能找到的工具推荐 Python 测试命令，避免只凭一个锁文件就假定命令可用。 */
    private static String buildPythonHint(Path root, boolean windows, Predicate<String> commandExists) {
        boolean hasUvLock = Files.isRegularFile(root.resolve("uv.lock"));
        boolean uvInstalled = hasUvLock && commandExists.test("uv");
        boolean poetryInstalled = Files.isRegularFile(root.resolve("poetry.lock")) && commandExists.test("poetry");
        PythonVenvInfo venvInfo = detectPythonVenvInfo(root, windows);
        // 有项目自己的解释器就尽量用它跑测试，免得跑到系统环境里。
        String primary = uvInstalled ? "uv run pytest" : venvInfo.getPytest() != null ? venvInfo.getPytest()
            : venvInfo.getPython() != null ? venvInfo.getPython() + " -m pytest"
                : poetryInstalled ? "poetry run pytest" : "pytest";
        List<String> notes = new ArrayList<>();
        // 仓库用了 uv 但本机找不到它时，明确说明为什么换了命令。
        if (hasUvLock && !uvInstalled) {
            notes.add("检测到 uv.lock 但本机未安装 uv，勿执行 uv run");
        }
        if (!venvInfo.getBins().isEmpty()) {
            notes.add("已检测到虚拟环境：" + String.join("、", venvInfo.getBins()));
        }
        String noteText = notes.isEmpty() ? "" : "（" + String.join("；", notes) + "）";
        return "Python 项目：优先用 `" + primary + "` 或项目声明的测试命令" + noteText;
    }

    /** 找出项目虚拟环境中实际存在的测试入口和解释器。 */
    private static PythonVenvInfo detectPythonVenvInfo(Path root, boolean windows) {
        Optional<Path> venv = ProjectToolchainResolver.detectLocalPythonVenv(root, windows);
        if (venv.isEmpty()) return PythonVenvInfo.EMPTY;
        // Windows 通常放在 Scripts 下，其他系统则放在 bin 下。
        String sep = windows ? "\\" : "/";
        String binName = windows ? "Scripts" : "bin";
        String venvRel =
            root.toAbsolutePath().normalize().relativize(venv.get()).toString().replace('/', windows ? '\\' : '/');
        Path binDir = venv.get().resolve(binName);
        String venvPytest = null;
        String venvPython = null;
        List<String> venvBins = new ArrayList<>();
        String pytestExe = windows ? "pytest.exe" : "pytest";
        if (Files.isRegularFile(binDir.resolve(pytestExe))) {
            venvPytest = venvRel + sep + binName + sep + pytestExe;
            venvBins.add("`" + venvPytest + "`");
        }
        // 没有单独的 pytest 命令时，还可以用找到的解释器运行模块。
        String pyExe =
            windows ? "python.exe" : (Files.isRegularFile(binDir.resolve("python")) ? "python" : "python3");
        if (Files.isRegularFile(binDir.resolve(pyExe))) {
            venvPython = venvRel + sep + binName + sep + pyExe;
            venvBins.add("`" + venvPython + "`");
        }
        return new PythonVenvInfo(venvPytest, venvPython, List.copyOf(venvBins));
    }

    private static boolean isCommandInstalled(String command) {
        return isCommandOnPath(command, System.getenv("PATH"), System.getProperty("user.home", ""), HostOs.isWindows());
    }

    /** 把仓库声明的 Java 版本和检查规则也带给模型，方便选择本机工具。 */
    private static String detectToolchainAndRuleHint(Path root) {
        StringBuilder sb = new StringBuilder();
        var requiredJava = ProjectToolchainResolver.detectRequiredJavaMajor(root);
        if (requiredJava.isPresent()) {
            sb.append("；声明目标 JDK ").append(requiredJava.getAsInt()).append("（命令运行期自动匹配本机同版本 JDK）");
        }
        String constraints = ProjectToolchainResolver.detectQualityConstraints(root);
        if (!constraints.isEmpty()) {
            sb.append("；静态约束：").append(constraints);
        }
        return sb.toString();
    }

    @Getter
    private static class PythonVenvInfo {

        static final PythonVenvInfo EMPTY = new PythonVenvInfo(null, null, List.of());

        private final String pytest; // 虚拟环境内 pytest 相对路径
        private final String python; // 虚拟环境内 python 相对路径
        private final List<String> bins; // 探测到的可用可执行文件展示列表

        private PythonVenvInfo(String pytest, String python, List<String> bins) {
            this.pytest = pytest;
            this.python = python;
            this.bins = bins;
        }
    }
}
