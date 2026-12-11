package com.pilot.server.ide.run;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

import lombok.extern.slf4j.Slf4j;

/**
 * 零配置多语言运行配置自动探测器：支持 Maven / Spring Boot、Gradle、Node / Vite、Python、Go、Rust 与全栈 Compound 建议。
 */
@Service
@Slf4j
public class RunConfigurationDetector {
    private static final int MAX_SCAN_FILES = 2_000;
    private static final int MAX_JAVA_SCAN_DEPTH = 16;
    private static final int MAX_PACKAGE_JSON_DEPTH = 2;
    private static final int MAX_MODULES = 64;
    private static final int MAX_JAVA_MAINS_PER_MODULE = 12;
    private static final int MAX_NODE_SCRIPTS_PER_PACKAGE = 8;
    private static final int MAX_JAVA_FILE_BYTES = 256 * 1024;
    private static final int MAX_CONFIG_FILE_BYTES = 512 * 1024;

    private static final Set<String> IGNORED_DIRS = Set.of(".git", ".pilot", ".idea", ".vscode", "node_modules",
        "target", "build", "dist", "out", ".gradle", ".mvn", "__pycache__", ".venv", "venv", ".tox", ".mypy_cache",
        ".pytest_cache", "vendor", ".cargo", ".next", ".nuxt", ".turbo", "coverage");
    private static final List<String> PRIORITY_NPM_SCRIPTS = List.of("dev", "start", "build", "test", "check");
    private static final List<Map.Entry<String, String>> NODE_LOCKFILES = List.of(Map.entry("pnpm-lock.yaml", "pnpm"),
        Map.entry("yarn.lock", "yarn"), Map.entry("bun.lockb", "bun"), Map.entry("bun.lock", "bun"));
    private static final Pattern COMMENTS = Pattern.compile("(?s)/\\*.*?\\*/|//[^\\r\\n]*");
    private static final Pattern PACKAGE_DECL = Pattern.compile("(?m)^\\s*package\\s+([A-Za-z_][\\w.]*)\\s*;");
    private static final Pattern SPRING_BOOT_ANNOTATION =
        Pattern.compile("@(?:org\\.springframework\\.boot\\.autoconfigure\\.)?SpringBootApplication\\b");
    private static final Pattern JAVA_MAIN_METHOD = Pattern
        .compile("\\bpublic\\s+static\\s+void\\s+main\\s*\\(\\s*String(?:\\s*\\[\\s*\\]|\\s*\\.\\.\\.)\\s+\\w+\\s*\\)"
            + "|\\bpublic\\s+static\\s+void\\s+main\\s*\\(\\s*String\\s+\\w+\\s*\\[\\s*\\]\\s*\\)");
    private static final Pattern XML_MODULE_FALLBACK = Pattern.compile("<module>\\s*([^<\\s][^<]*?)\\s*</module>");
    private static final Pattern PURE_NODE_SCRIPT = Pattern.compile("^node(?:\\.exe)?\\s+(.+)$");
    private static final Pattern SHELL_CHAIN = Pattern.compile("(&&|\\|\\||[|;<>`])");

    public List<RunConfiguration> detect(Path workspace) {
        return detect(workspace, HostOs.isWindows());
    }

    /** 显式传入平台标记，便于在任意操作系统上确定性验证 Windows 与 POSIX 命令生成。 */
    public List<RunConfiguration> detect(Path workspace, boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of();
        }
        PathValidator validator;
        try {
            validator = new PathValidator(workspace);
        } catch (RuntimeException error) {
            log.warn("工作区无法初始化运行配置探测：{}", error.getMessage());
            return List.of();
        }
        Path root = validator.root();
        Map<String, RunConfiguration> configs = new LinkedHashMap<>();
        AtomicInteger scanBudget = new AtomicInteger(MAX_SCAN_FILES);

        boolean hasMaven = detectMaven(root, validator, windows, scanBudget, configs);
        detectGradle(root, hasMaven, windows, scanBudget, configs);
        detectNodeProjects(root, configs);
        detectPython(root, windows, configs);
        detectGoAndRust(root, configs);
        suggestFullstackCompound(configs);
        List<RunConfiguration> ordered = new ArrayList<>(configs.values());
        ordered.sort(Comparator.comparingInt(RunConfiguration::displayPriority));
        return List.copyOf(ordered);
    }

    private boolean detectMaven(Path root, PathValidator validator, boolean windows, AtomicInteger scanBudget,
        Map<String, RunConfiguration> configs) {
        List<Path> mavenRoots = findMavenRoots(root);
        if (mavenRoots.isEmpty()) {
            return false;
        }
        for (Path projectDir : mavenRoots) {
            String workdirRel = RunConfiguration.normalizeRelativePath(root.relativize(projectDir).toString());
            String mvn = resolveWrapper(projectDir, windows, "mvnw.cmd", "./mvnw", "mvnw", "mvn");
            for (String subMod : collectMavenModules(projectDir, projectDir.resolve("pom.xml"), validator)) {
                Path modDir = subMod.isEmpty() ? projectDir : projectDir.resolve(subMod);
                scanMavenEntries(new MavenTarget(root, modDir, workdirRel, subMod, joinRel(workdirRel, subMod), mvn),
                    scanBudget, configs);
            }
            String prefix = workdirRel.isEmpty() ? "auto:maven" : "auto:maven:" + RunConfiguration.slug(workdirRel);
            String suffix = workdirRel.isEmpty() ? "" : " (" + workdirRel + ")";
            String src = joinRel(workdirRel, "pom.xml");
            addAuto(configs, prefix + ":test", "Maven Test" + suffix, RunConfiguration.KIND_MAVEN, mvn + " test",
                workdirRel, src);
            addAuto(configs, prefix + ":compile", "Maven Compile" + suffix, RunConfiguration.KIND_MAVEN,
                mvn + " compile", workdirRel, src);
        }
        return true;
    }

    private static List<Path> findMavenRoots(Path root) {
        if (isRegularNonLink(root.resolve("pom.xml"))) {
            return List.of(root);
        }
        List<Path> subProjects = new ArrayList<>();
        try (Stream<Path> children = Files.list(root)) {
            children.filter(Files::isDirectory).filter(c -> !Files.isSymbolicLink(c) && !isIgnoredDir(c.getFileName()))
                .sorted().filter(c -> isRegularNonLink(c.resolve("pom.xml"))).limit(MAX_MODULES)
                .forEach(subProjects::add);
        } catch (IOException | RuntimeException error) {
            log.warn("扫描一级子目录 pom.xml 失败（{}）：{}", root, error.getMessage());
        }
        return subProjects;
    }

    private List<String> collectMavenModules(Path projectDir, Path pomFile, PathValidator validator) {
        LinkedHashSet<String> modules = new LinkedHashSet<>();
        modules.add("");
        for (String rawModule : parseMavenModules(pomFile)) {
            if (modules.size() >= MAX_MODULES) {
                break;
            }
            String normalized = RunConfiguration.normalizeRelativePath(rawModule);
            if (normalized.isEmpty()) {
                continue;
            }
            try {
                Path resolved = validator.resolve(projectDir.resolve(normalized).normalize().toString());
                if (Files.isDirectory(resolved) && !Files.isSymbolicLink(resolved) && resolved.startsWith(projectDir)) {
                    modules.add(RunConfiguration.normalizeRelativePath(projectDir.relativize(resolved).toString()));
                }
            } catch (WorkspaceViolationException | IllegalArgumentException error) {
                log.warn("忽略越界或非法的 Maven 子模块声明 '{}'：{}", rawModule, error.getMessage());
            }
        }
        return List.copyOf(modules);
    }

    private List<String> parseMavenModules(Path pomFile) {
        String content = readBoundedUtf8(pomFile, MAX_CONFIG_FILE_BYTES);
        if (content.isBlank()) {
            return List.of();
        }
        List<String> modules = new ArrayList<>();
        try {
            Document doc = parseXmlSafely(content);
            NodeList nodes = doc.getElementsByTagName("module");
            for (int i = 0; i < nodes.getLength() && modules.size() < MAX_MODULES; i++) {
                Node node = nodes.item(i);
                if (node.getParentNode() instanceof Element parent && "modules".equals(parent.getTagName())
                    && node.getTextContent() != null && !node.getTextContent().isBlank()) {
                    modules.add(node.getTextContent().strip());
                }
            }
        } catch (ParserConfigurationException | SAXException | IOException error) {
            log.warn("安全解析 pom.xml 失败，回退正则提取子模块（{}）：{}", pomFile.getFileName(), error.getMessage());
            Matcher matcher = XML_MODULE_FALLBACK.matcher(content);
            while (matcher.find() && modules.size() < MAX_MODULES) {
                modules.add(matcher.group(1).strip());
            }
        }
        return modules;
    }

    private static Document parseXmlSafely(String content)
        throws ParserConfigurationException, SAXException, IOException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/features/external-general-entities", false);
        factory.setFeature("http://xml.org/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder().parse(new InputSource(new StringReader(content)));
    }

    private void scanMavenEntries(MavenTarget target, AtomicInteger scanBudget, Map<String, RunConfiguration> configs) {
        List<JavaEntry> entries = scanJavaEntries(target.root(), target.moduleDir(), scanBudget);
        long bootCount = entries.stream().filter(JavaEntry::springBoot).count();
        String quotedSub = target.subMod().contains(" ") ? "\"" + target.subMod() + "\"" : target.subMod();
        String moduleFlag = target.subMod().isEmpty() ? "" : " -pl " + quotedSub;
        String compileBefore =
            target.mvn() + (target.subMod().isEmpty() ? "" : " -pl " + quotedSub + " -am") + " -DskipTests compile";
        for (JavaEntry entry : entries) {
            if (entry.springBoot()) {
                String mainFlag = bootCount > 1 ? " \"-Dspring-boot.run.main-class=" + entry.mainClass() + "\"" : "";
                addSpringBootConfig(configs, target.workdirRel(), target.fullMod(), entry,
                    target.mvn() + moduleFlag + " spring-boot:run" + mainFlag);
                continue;
            }
            String id = autoScopedId("auto:java_main", target.fullMod(), entry.mainClass());
            String runCmd = target.mvn() + moduleFlag + " exec:java \"-Dexec.mainClass=" + entry.mainClass() + "\"";
            String dbgCmd = target.mvn() + moduleFlag + " exec:exec \"-Dexec.executable=java\" \"-Dexec.args="
                + RunConfiguration.JDWP_ARG + " -classpath %classpath " + entry.mainClass() + "\"";
            configs.putIfAbsent(id, RunConfiguration.builder().id(id).name("Java Main: " + entry.simpleName())
                .kind(RunConfiguration.KIND_JAVA_MAIN).command(runCmd).debugCommand(dbgCmd).workdir(target.workdirRel())
                .beforeLaunchCommand(compileBefore).mainClass(entry.mainClass()).modulePath(target.fullMod())
                .sourceFile(entry.sourceFile()).debugKind(RunConfiguration.DEBUG_JAVA_JDI).autoDetected(true).build());
        }
    }

    private static void addSpringBootConfig(Map<String, RunConfiguration> configs, String workdirRel, String moduleRel,
        JavaEntry entry, String runCommand) {
        String id = autoScopedId("auto:spring_boot", moduleRel, entry.mainClass());
        String dbgCmd = runCommand + " \"-Dspring-boot.run.jvmArguments=" + RunConfiguration.JDWP_ARG + "\"";
        configs.putIfAbsent(id,
            RunConfiguration.builder().id(id).name("Spring Boot: " + entry.simpleName())
                .kind(RunConfiguration.KIND_SPRING_BOOT).command(runCommand).debugCommand(dbgCmd).workdir(workdirRel)
                .mainClass(entry.mainClass()).modulePath(moduleRel).sourceFile(entry.sourceFile())
                .debugKind(RunConfiguration.DEBUG_JAVA_JDI).autoDetected(true).build());
    }

    private void detectGradle(Path root, boolean hasMaven, boolean windows, AtomicInteger scanBudget,
        Map<String, RunConfiguration> configs) {
        String sourceFile = firstExistingFile(root, List.of("build.gradle.kts", "build.gradle"));
        if (sourceFile.isEmpty()) {
            return;
        }
        String gradle = resolveWrapper(root, windows, "gradlew.bat", "./gradlew", "gradlew", "gradle");
        boolean springBoot =
            readBoundedUtf8(root.resolve(sourceFile), MAX_CONFIG_FILE_BYTES).contains("org.springframework.boot");
        if (!hasMaven) {
            scanJavaEntries(root, root, scanBudget).stream().filter(JavaEntry::springBoot)
                .forEach(entry -> addSpringBootConfig(configs, "", "", entry, gradle + " bootRun"));
        }
        String runCmd = gradle + (springBoot ? " bootRun" : " run");
        String dbgCmd = springBoot ? runCmd + " \"-Dspring-boot.run.jvmArguments=" + RunConfiguration.JDWP_ARG + "\""
            : runCmd + " --debug-jvm";
        configs.putIfAbsent("auto:gradle:run",
            RunConfiguration.builder().id("auto:gradle:run").name("Gradle Run").kind(RunConfiguration.KIND_GRADLE)
                .command(runCmd).debugCommand(dbgCmd).sourceFile(sourceFile).debugKind(RunConfiguration.DEBUG_JAVA_JDI)
                .autoDetected(true).build());
        addAuto(configs, "auto:gradle:test", "Gradle Test", RunConfiguration.KIND_GRADLE, gradle + " test", "",
            sourceFile);
    }

    private List<JavaEntry> scanJavaEntries(Path root, Path moduleDir, AtomicInteger scanBudget) {
        Path javaRoot = moduleDir.resolve("src").resolve("main").resolve("java");
        if (!Files.isDirectory(javaRoot) || Files.isSymbolicLink(javaRoot) || scanBudget.get() <= 0) {
            return List.of();
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(javaRoot, MAX_JAVA_SCAN_DEPTH)) {
            walk.filter(path -> path.toString().endsWith(".java") && isRegularNonLink(path)).forEach(path -> {
                if (scanBudget.getAndDecrement() > 0) {
                    files.add(path);
                }
            });
        } catch (IOException | RuntimeException error) {
            log.warn("扫描 Java 源码目录失败（{}）：{}", javaRoot, error.getMessage());
        }
        files.sort(Comparator.comparing(Path::toString));
        List<JavaEntry> entries = new ArrayList<>();
        for (Path javaFile : files) {
            if (entries.size() >= MAX_JAVA_MAINS_PER_MODULE) {
                break;
            }
            JavaEntry parsed = parseJavaEntry(root, javaFile);
            if (parsed != null) {
                entries.add(parsed);
            }
        }
        entries.sort(Comparator.comparing((JavaEntry item) -> !item.springBoot()).thenComparing(JavaEntry::mainClass));
        return entries;
    }

    private JavaEntry parseJavaEntry(Path root, Path javaFile) {
        String raw = readBoundedUtf8(javaFile, MAX_JAVA_FILE_BYTES);
        if (raw.isBlank()) {
            return null;
        }
        String code = COMMENTS.matcher(raw).replaceAll(" ");
        boolean isSpringBoot = SPRING_BOOT_ANNOTATION.matcher(code).find();
        if (!isSpringBoot && !JAVA_MAIN_METHOD.matcher(code).find()) {
            return null;
        }
        String fileName = javaFile.getFileName().toString();
        String simpleName = fileName.substring(0, fileName.length() - ".java".length());
        Matcher pkgMatcher = PACKAGE_DECL.matcher(code);
        String fqcn = pkgMatcher.find() ? pkgMatcher.group(1) + "." + simpleName : simpleName;
        return new JavaEntry(simpleName, fqcn,
            RunConfiguration.normalizeRelativePath(root.relativize(javaFile).toString()), isSpringBoot);
    }

    private void detectNodeProjects(Path root, Map<String, RunConfiguration> configs) {
        List<Path> found = new ArrayList<>();
        collectPackageJsonAtDepth(root, 0, found);
        found.sort(Comparator.comparing(path -> root.relativize(path).toString()));
        found.forEach(packageJson -> parseNodePackage(root, packageJson, configs));
    }

    private void collectPackageJsonAtDepth(Path dir, int depth, List<Path> found) {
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
            children.filter(Files::isDirectory).filter(c -> !Files.isSymbolicLink(c) && !isIgnoredDir(c.getFileName()))
                .sorted().forEach(child -> collectPackageJsonAtDepth(child, depth + 1, found));
        } catch (IOException | RuntimeException error) {
            log.warn("扫描子目录 package.json 失败（{}）：{}", dir, error.getMessage());
        }
    }

    private void parseNodePackage(Path root, Path packageJson, Map<String, RunConfiguration> configs) {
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
        String sourceFile = joinRel(relDir, "package.json");
        String pm = detectNodePackageManager(pkgDir, root);
        if (!addNpmScripts(json.get("scripts"), relDir, sourceFile, pm, configs)) {
            addNodeMainEntry(json, pkgDir, relDir, sourceFile, configs);
        }
    }

    private boolean addNpmScripts(JsonNode scripts, String relDir, String sourceFile, String pm,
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
            String id = autoScopedId("auto:npm", relDir, scriptName);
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

    private static String buildPureNodeDebugCommand(String scriptBody) {
        if (scriptBody.isBlank() || SHELL_CHAIN.matcher(scriptBody).find()) {
            return "";
        }
        Matcher matcher = PURE_NODE_SCRIPT.matcher(scriptBody);
        if (!matcher.matches()) {
            return "";
        }
        String args = matcher.group(1).strip();
        return args.contains("--inspect") ? scriptBody : "node " + RunConfiguration.NODE_INSPECT_ARG + " " + args;
    }

    private void addNodeMainEntry(JsonNode json, Path pkgDir, String relDir, String sourceFile,
        Map<String, RunConfiguration> configs) {
        String entry = json.has("main") ? RunConfiguration.normalizeRelativePath(json.get("main").asString("")) : "";
        if (entry.isEmpty() || !isRegularNonLink(pkgDir.resolve(entry))) {
            entry = firstExistingFile(pkgDir, List.of("server.js", "server.mjs", "index.js", "index.mjs"));
        }
        if (entry.isEmpty()) {
            return;
        }
        String id = autoScopedId("auto:node", relDir, entry);
        String name = relDir.isEmpty() ? "Node: " + entry : "Node: " + entry + " (" + relDir + ")";
        configs.putIfAbsent(id,
            RunConfiguration.builder().id(id).name(name).kind(RunConfiguration.KIND_NODE).command("node " + entry)
                .debugCommand("node " + RunConfiguration.NODE_INSPECT_ARG + " " + entry).workdir(relDir)
                .modulePath(relDir).sourceFile(sourceFile).debugKind(RunConfiguration.DEBUG_NODE_INSPECTOR)
                .autoDetected(true).build());
    }

    private static String detectNodePackageManager(Path pkgDir, Path root) {
        for (Path dir : List.of(pkgDir, root)) {
            for (Map.Entry<String, String> lock : NODE_LOCKFILES) {
                if (isRegularNonLink(dir.resolve(lock.getKey()))) {
                    return lock.getValue();
                }
            }
        }
        return "npm";
    }

    private void detectPython(Path root, boolean windows, Map<String, RunConfiguration> configs) {
        String py = resolvePythonExecutable(root, windows);
        String marker =
            firstExistingFile(root, List.of("pyproject.toml", "pytest.ini", "requirements.txt", "conftest.py"));
        boolean hasPython = !marker.isEmpty();
        for (String entry : List.of("main.py", "app.py")) {
            if (isRegularNonLink(root.resolve(entry))) {
                hasPython = true;
                addAuto(configs, "auto:python:" + RunConfiguration.slug(entry), "Python: " + entry,
                    RunConfiguration.KIND_PYTHON, py + " " + entry, "", entry);
            }
        }
        if (isRegularNonLink(root.resolve("manage.py"))) {
            hasPython = true;
            addAuto(configs, "auto:python:manage", "Python: manage.py runserver", RunConfiguration.KIND_PYTHON,
                py + " manage.py runserver", "", "manage.py");
        }
        if (hasPython && (!firstExistingFile(root, List.of("pyproject.toml", "pytest.ini", "conftest.py")).isEmpty()
            || Files.isDirectory(root.resolve("tests")))) {
            addAuto(configs, "auto:python:pytest", "Python: pytest", RunConfiguration.KIND_PYTHON, py + " -m pytest",
                "", marker.isEmpty() ? "tests" : marker);
        }
    }

    private static String resolvePythonExecutable(Path root, boolean windows) {
        String sub = windows ? "Scripts\\python.exe" : "bin/python";
        for (String venv : List.of(".venv", "venv")) {
            if (isRegularNonLink(root.resolve(venv).resolve(sub.replace('\\', '/')))) {
                return venv + (windows ? "\\" : "/") + sub;
            }
        }
        return windows ? "python" : "python3";
    }

    private void detectGoAndRust(Path root, Map<String, RunConfiguration> configs) {
        if (isRegularNonLink(root.resolve("go.mod"))) {
            addAuto(configs, "auto:go:run", "Go Run", RunConfiguration.KIND_GO, "go run .", "", "go.mod");
            addAuto(configs, "auto:go:test", "Go Test", RunConfiguration.KIND_GO, "go test ./...", "", "go.mod");
        }
        if (isRegularNonLink(root.resolve("Cargo.toml"))) {
            addAuto(configs, "auto:rust:run", "Cargo Run", RunConfiguration.KIND_RUST, "cargo run", "", "Cargo.toml");
            addAuto(configs, "auto:rust:test", "Cargo Test", RunConfiguration.KIND_RUST, "cargo test", "",
                "Cargo.toml");
        }
    }

    private void suggestFullstackCompound(Map<String, RunConfiguration> configs) {
        RunConfiguration backend = pickBackendCandidate(configs);
        RunConfiguration frontend = pickFrontendCandidate(configs, backend);
        if (backend == null || frontend == null) {
            return;
        }
        configs.putIfAbsent("auto:compound:fullstack",
            RunConfiguration.builder().id("auto:compound:fullstack").name("全栈联调（后端 + 前端）")
                .kind(RunConfiguration.KIND_COMPOUND).compoundIds(List.of(backend.id(), frontend.id()))
                .debugKind(RunConfiguration.DEBUG_NONE).autoDetected(true).build());
    }

    private static RunConfiguration pickBackendCandidate(Map<String, RunConfiguration> configs) {
        return configs.values().stream().filter(c -> RunConfiguration.KIND_SPRING_BOOT.equals(c.kind())).findFirst()
            .orElseGet(() -> configs.values().stream().filter(RunConfigurationDetector::isRunnableBackendFallback)
                .findFirst().orElse(null));
    }

    private static boolean isRunnableBackendFallback(RunConfiguration config) {
        return switch (config.kind()) {
            case RunConfiguration.KIND_JAVA_MAIN, RunConfiguration.KIND_NODE -> true;
            case RunConfiguration.KIND_GRADLE -> "auto:gradle:run".equals(config.id());
            case RunConfiguration.KIND_GO -> "auto:go:run".equals(config.id());
            case RunConfiguration.KIND_RUST -> "auto:rust:run".equals(config.id());
            case RunConfiguration.KIND_PYTHON -> !"auto:python:pytest".equals(config.id());
            default -> false;
        };
    }

    private static RunConfiguration pickFrontendCandidate(Map<String, RunConfiguration> configs,
        RunConfiguration backend) {
        RunConfiguration devVariant = null;
        RunConfiguration startFallback = null;
        for (RunConfiguration config : configs.values()) {
            if ((backend != null && backend.id().equals(config.id()))
                || !RunConfiguration.KIND_NPM.equals(config.kind())) {
                continue;
            }
            if (config.id().endsWith(":dev")) {
                return config;
            }
            if (devVariant == null && config.id().contains(":dev-")) {
                devVariant = config;
            } else if (startFallback == null && (config.id().endsWith(":start") || config.id().contains(":start-"))) {
                startFallback = config;
            }
        }
        return devVariant != null ? devVariant : startFallback;
    }

    private static void addAuto(Map<String, RunConfiguration> configs, String id, String name, String kind,
        String command, String workdir, String sourceFile) {
        configs.putIfAbsent(id,
            RunConfiguration.builder().id(id).name(name).kind(kind).command(command).workdir(workdir)
                .modulePath(workdir).sourceFile(sourceFile).debugKind(RunConfiguration.DEBUG_NONE).autoDetected(true)
                .build());
    }

    private static String firstExistingFile(Path root, List<String> names) {
        return names.stream().filter(name -> isRegularNonLink(root.resolve(name))).findFirst().orElse("");
    }

    private static String resolveWrapper(Path root, boolean windows, String winFile, String posixCmd, String posixFile,
        String fallback) {
        if (windows) {
            return isRegularNonLink(root.resolve(winFile)) ? winFile : fallback;
        }
        return isRegularNonLink(root.resolve(posixFile)) ? posixCmd : fallback;
    }

    private static String joinRel(String parent, String child) {
        if (parent.isEmpty()) {
            return child;
        }
        return child.isEmpty() ? parent : parent + "/" + child;
    }

    private static String autoScopedId(String prefix, String scope, String item) {
        return scope.isEmpty() ? prefix + ":" + RunConfiguration.slug(item)
            : prefix + ":" + RunConfiguration.slug(scope) + ":" + RunConfiguration.slug(item);
    }

    private static boolean isIgnoredDir(Path name) {
        return name == null || name.toString().startsWith(".") || IGNORED_DIRS.contains(name.toString());
    }

    private static boolean isRegularNonLink(Path path) {
        return path != null && Files.isRegularFile(path) && !Files.isSymbolicLink(path);
    }

    private static String readBoundedUtf8(Path file, int maxBytes) {
        try (InputStream input =
            Files.size(file) > maxBytes ? InputStream.nullInputStream() : Files.newInputStream(file)) {
            return new String(input.readNBytes(maxBytes), StandardCharsets.UTF_8);
        } catch (IOException error) {
            log.warn("读取探测文件失败（{}）：{}", file, error.getMessage());
            return "";
        }
    }

    private record MavenTarget(Path root, Path moduleDir, String workdirRel, String subMod, String fullMod,
        String mvn) {
    }

    private record JavaEntry(String simpleName, String mainClass, String sourceFile, boolean springBoot) {
    }
}
