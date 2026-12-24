package com.pilot.server.ide.run;

import static com.pilot.server.ide.run.BuildModuleScanner.MAX_CONFIG_FILE_BYTES;
import static com.pilot.server.ide.run.BuildModuleScanner.MAX_MODULES;
import static com.pilot.server.ide.run.BuildModuleScanner.firstExistingFile;
import static com.pilot.server.ide.run.BuildModuleScanner.isRegularNonLink;
import static com.pilot.server.ide.run.BuildModuleScanner.readBoundedUtf8;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.kit.wire.Jsons;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * 多语言（Node / Python / Go / Rust）运行配置扫描器：覆盖跨平台锁文件包管理器识别、Node Inspector 调试命令推导与虚拟环境探测。
 */
@Slf4j
final class PolyglotRunConfigurationScanner {

    private static final int MAX_PACKAGE_JSON_DEPTH = 2; // package.json 向下扫描最大目录层级
    private static final int MAX_NODE_SCRIPTS_PER_PACKAGE = 8; // 单 package.json 最多收录脚本数

    private static final List<String> PRIORITY_NPM_SCRIPTS =
        List.of("dev", "start", "build", "test", "check"); // 优先展示的常用 npm 脚本名
    private static final List<Map.Entry<String, String>> NODE_LOCKFILES = List.of(Map.entry("pnpm-lock.yaml", "pnpm"),
        Map.entry("yarn.lock", "yarn"), Map.entry("bun.lockb", "bun"), Map.entry("bun.lock", "bun")); // 锁文件到包管理器映射
    private static final Pattern PURE_NODE_SCRIPT = Pattern.compile("^node(?:\\.exe)?\\s+(.+)$"); // 纯 node 命令匹配
    private static final Pattern SHELL_CHAIN = Pattern.compile("(&&|\\|\\||[|;<>`])"); // 复合 shell 管道/链式操作符

    private PolyglotRunConfigurationScanner() {
    }

    /** 探测根目录及两层子目录内的 Node / 前端包脚本与入口文件。 */
    static void detectNodeProjects(Path root, Set<String> ignoredDirs, Map<String, RunConfiguration> configs) {
        List<Path> found = new ArrayList<>();
        collectPackageJsonAtDepth(root, 0, ignoredDirs, found);
        found.sort(Comparator.comparing(path -> root.relativize(path).toString()));
        found.forEach(packageJson -> parseNodePackage(root, packageJson, configs));
    }

    /** 探测 Python 入口脚本（main.py / app.py / manage.py）与 pytest，优先使用本地虚拟环境。 */
    static void detectPython(Path root, boolean windows, Map<String, RunConfiguration> configs) {
        String py = resolvePythonExecutable(root, windows);
        String marker =
            firstExistingFile(root, List.of("pyproject.toml", "pytest.ini", "requirements.txt", "conftest.py"));
        boolean hasPython = !marker.isEmpty();
        for (String entry : List.of("main.py", "app.py")) {
            if (isRegularNonLink(root.resolve(entry))) {
                hasPython = true;
                RunConfigurationDetector.addAuto(configs, "auto:python:" + RunConfiguration.slug(entry),
                    "Python: " + entry, RunConfiguration.KIND_PYTHON, py + " " + entry, "", entry);
            }
        }
        if (isRegularNonLink(root.resolve("manage.py"))) {
            hasPython = true;
            RunConfigurationDetector.addAuto(configs, "auto:python:manage", "Python: manage.py runserver",
                RunConfiguration.KIND_PYTHON, py + " manage.py runserver", "", "manage.py");
        }
        if (hasPython && (!firstExistingFile(root, List.of("pyproject.toml", "pytest.ini", "conftest.py")).isEmpty()
            || Files.isDirectory(root.resolve("tests")))) {
            RunConfigurationDetector.addAuto(configs, "auto:python:pytest", "Python: pytest",
                RunConfiguration.KIND_PYTHON, py + " -m pytest", "", marker.isEmpty() ? "tests" : marker);
        }
    }

    /** 探测根目录 Go 与 Rust 标准运行及测试入口。 */
    static void detectGoAndRust(Path root, Map<String, RunConfiguration> configs) {
        if (isRegularNonLink(root.resolve("go.mod"))) {
            RunConfigurationDetector.addAuto(configs, "auto:go:run", "Go Run", RunConfiguration.KIND_GO, "go run .", "",
                "go.mod");
            RunConfigurationDetector.addAuto(configs, "auto:go:test", "Go Test", RunConfiguration.KIND_GO,
                "go test ./...", "", "go.mod");
        }
        if (!isRegularNonLink(root.resolve("Cargo.toml"))) return;
        RunConfigurationDetector.addAuto(configs, "auto:rust:run", "Cargo Run", RunConfiguration.KIND_RUST,
            "cargo run", "", "Cargo.toml");
        RunConfigurationDetector.addAuto(configs, "auto:rust:test", "Cargo Test", RunConfiguration.KIND_RUST,
            "cargo test", "", "Cargo.toml");
    }

    static String buildPureNodeDebugCommand(String scriptBody) {
        if (scriptBody == null || scriptBody.isBlank() || SHELL_CHAIN.matcher(scriptBody).find()) {
            return "";
        }
        Matcher matcher = PURE_NODE_SCRIPT.matcher(scriptBody);
        if (!matcher.matches()) {
            return "";
        }
        String args = matcher.group(1).strip();
        return args.contains("--inspect") ? scriptBody : "node " + RunConfiguration.NODE_INSPECT_ARG + " " + args;
    }

    static String resolvePythonExecutable(Path root, boolean windows) {
        String sub = windows ? "Scripts\\python.exe" : "bin/python";
        for (String venv : List.of(".venv", "venv")) {
            if (isRegularNonLink(root.resolve(venv).resolve(sub.replace('\\', '/')))) {
                return venv + (windows ? "\\" : "/") + sub;
            }
        }
        return windows ? "python" : "python3";
    }

    static String detectNodePackageManager(Path pkgDir, Path root) {
        for (Path dir : List.of(pkgDir, root)) {
            String matched = matchNodeLockfile(dir);
            if (matched != null) return matched;
        }
        return "npm";
    }

    private static String matchNodeLockfile(Path dir) {
        for (Map.Entry<String, String> lock : NODE_LOCKFILES) {
            if (isRegularNonLink(dir.resolve(lock.getKey()))) return lock.getValue();
        }
        return null;
    }

    private static void collectPackageJsonAtDepth(Path dir, int depth, Set<String> ignoredDirs, List<Path> found) {
        if (found.size() >= MAX_MODULES || Files.isSymbolicLink(dir)) {
            return;
        }
        if (isRegularNonLink(dir.resolve("package.json"))) {
            found.add(dir.resolve("package.json"));
        }
        if (depth >= MAX_PACKAGE_JSON_DEPTH) {
            return;
        }
        try (Stream<Path> children = Files.list(dir)) {
            children.filter(Files::isDirectory)
                .filter(c -> !Files.isSymbolicLink(c) && !BuildModuleScanner.isIgnoredDir(c.getFileName(), ignoredDirs))
                .sorted().forEach(child -> collectPackageJsonAtDepth(child, depth + 1, ignoredDirs, found));
        } catch (IOException | RuntimeException error) {
            log.warn("扫描子目录 package.json 失败（{}）：{}", dir, error.getMessage());
        }
    }

    private static void parseNodePackage(Path root, Path packageJson, Map<String, RunConfiguration> configs) {
        String content = readBoundedUtf8(packageJson, MAX_CONFIG_FILE_BYTES);
        if (content.isBlank()) {
            return;
        }
        JsonNode json;
        try {
            json = Jsons.readTree(content);
        } catch (RuntimeException error) {
            log.warn("解析 package.json 失败（{}）：{}", packageJson, error.getMessage());
            return;
        }
        if (json == null || !json.isObject()) {
            return;
        }
        Path pkgDir = packageJson.getParent();
        String relDir = RunConfiguration.normalizeRelativePath(root.relativize(pkgDir).toString());
        String sourceFile = RunConfigurationDetector.joinRel(relDir, "package.json");
        String pm = detectNodePackageManager(pkgDir, root);
        if (!addNpmScripts(json.get("scripts"), relDir, sourceFile, pm, configs)) {
            addNodeMainEntry(json, pkgDir, relDir, sourceFile, configs);
        }
    }

    private static boolean addNpmScripts(JsonNode scripts, String relDir, String sourceFile, String pm,
        Map<String, RunConfiguration> configs) {
        if (scripts == null || !scripts.isObject()) {
            return false;
        }
        boolean hasNodeDebug = false;
        for (String scriptName : selectNpmScriptNames(scripts)) {
            String runCmd = "yarn".equals(pm) ? "yarn " + scriptName : pm + " run " + scriptName;
            String dbgCmd = buildPureNodeDebugCommand(scripts.get(scriptName).asString("").strip());
            String dbgKind = dbgCmd.isEmpty() ? RunConfiguration.DEBUG_NONE : RunConfiguration.DEBUG_NODE_INSPECTOR;
            hasNodeDebug = hasNodeDebug || !dbgCmd.isEmpty();
            String id = RunConfigurationDetector.autoScopedId("auto:npm", relDir, scriptName);
            String label = relDir.isEmpty() ? pm + ": " + scriptName : pm + ": " + scriptName + " (" + relDir + ")";
            configs.putIfAbsent(id,
                RunConfiguration.builder().id(id).name(label).kind(RunConfiguration.KIND_NPM).command(runCmd)
                    .debugCommand(dbgCmd).workdir(relDir).modulePath(relDir).sourceFile(sourceFile).debugKind(dbgKind)
                    .autoDetected(true).build());
        }
        return hasNodeDebug;
    }

    private static List<String> selectNpmScriptNames(JsonNode scripts) {
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        PRIORITY_NPM_SCRIPTS.stream().filter(p -> scripts.has(p) && !scripts.get(p).asString("").isBlank())
            .forEach(selected::add);
        List<String> extras = new ArrayList<>();
        scripts.propertyNames().forEach(name -> {
            boolean lifecycle =
                name.startsWith("pre") || name.startsWith("post") || "prepare".equals(name) || "install".equals(name);
            if (!selected.contains(name) && !lifecycle && !scripts.get(name).asString("").isBlank()) {
                extras.add(name);
            }
        });
        extras.sort(Comparator.comparing((String name) -> !name.startsWith("dev:") && !name.startsWith("start:"))
            .thenComparing(String::compareTo));
        extras.stream().limit(Math.max(0, MAX_NODE_SCRIPTS_PER_PACKAGE - selected.size())).forEach(selected::add);
        return List.copyOf(selected);
    }

    private static void addNodeMainEntry(JsonNode json, Path pkgDir, String relDir, String sourceFile,
        Map<String, RunConfiguration> configs) {
        String entry = json.has("main") ? RunConfiguration.normalizeRelativePath(json.get("main").asString("")) : "";
        if (entry.isEmpty() || !isRegularNonLink(pkgDir.resolve(entry))) {
            entry = firstExistingFile(pkgDir, List.of("server.js", "server.mjs", "index.js", "index.mjs"));
        }
        if (entry.isEmpty()) {
            return;
        }
        String id = RunConfigurationDetector.autoScopedId("auto:node", relDir, entry);
        String name = relDir.isEmpty() ? "Node: " + entry : "Node: " + entry + " (" + relDir + ")";
        configs.putIfAbsent(id,
            RunConfiguration.builder().id(id).name(name).kind(RunConfiguration.KIND_NODE).command("node " + entry)
                .debugCommand("node " + RunConfiguration.NODE_INSPECT_ARG + " " + entry).workdir(relDir)
                .modulePath(relDir).sourceFile(sourceFile).debugKind(RunConfiguration.DEBUG_NODE_INSPECTOR)
                .autoDetected(true).build());
    }
}
