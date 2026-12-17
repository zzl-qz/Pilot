package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;

/**
 * 跨平台陌生项目服务自动探测器：按「自定义配置优先、受限目录扫描、主流技术栈启发式识别」顺序
 * 自动识别工作区内可启动的本地开发/测试服务，输出可直接传给 {@code manage_service(action="start")} 的结构化建议。
 */
public final class ProjectServiceDetector {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectServiceDetector.class);

    private static final int MAX_SCAN_DEPTH = 2;
    private static final int MAX_SCANNED_DIRS = 64;
    private static final long MAX_MANIFEST_BYTES = 512L * 1024L;
    private static final String DEFAULT_PORT_ENV = "PORT";
    private static final String SPRING_PORT_ENV = "SERVER_PORT";
    private static final String SPRING_READY_LOG = "(?i)Started\\s+\\S+\\s+in\\s+[0-9.]+\\s+seconds";

    private static final List<String> COMMON_SERVICE_DIRS =
        List.of("frontend", "web", "client", "app", "backend", "server", "api", "service");
    private static final Set<String> IGNORED_DIRS =
        Set.of("node_modules", ".git", "target", "dist", "build", ".venv", "venv", "__pycache__", ".idea", ".gradle",
            ".next", ".nuxt", ".output", ".cache", "out", "coverage", ".pilot", "vendor");
    private static final List<String> PYTHON_ASGI_CANDIDATES =
        List.of("main.py", "app.py", "server.py", "app/main.py", "src/main.py", "api/main.py");
    private static final List<String> RUST_WEB_CRATES = List.of("axum", "actix-web", "rocket", "warp", "poem", "salvo");

    private static final Pattern SPRING_PORT_PROP = Pattern.compile("(?m)^\\s*server\\.port\\s*=\\s*(\\d{2,5})\\s*$");
    private static final Pattern SPRING_PORT_YML = Pattern.compile("(?m)^\\s*port\\s*:\\s*(\\d{2,5})\\s*$");
    private static final Pattern NON_NAME_CHARS = Pattern.compile("[^A-Za-z0-9._-]+");
    private static final Pattern SPRING_MARKER = Pattern.compile("(?i)spring-boot|org\\.springframework\\.boot");

    public record DetectedService(String name, String kind, String workdir, String command, int defaultPort,
        String portEnv, String readyUrl, String readyPattern, String source) {
    }

    private record NodeProfile(String kind, String label, String defaultName, int defaultPort, boolean cliPortFlag,
        String readyPattern) {
    }

    private record BuildWrapper(String winWrapper, String unixWrapper, String winTool, String unixTool, String goal) {
    }

    private static final BuildWrapper MAVEN_SPRING =
        new BuildWrapper("mvnw.cmd", "mvnw", "mvn.cmd", "mvn", "spring-boot:run");
    private static final BuildWrapper GRADLE_SPRING =
        new BuildWrapper("gradlew.bat", "gradlew", "gradle.bat", "gradle", "bootRun");

    private ProjectServiceDetector() {
    }

    /** 探测工作区根目录及常见子目录（最多 2 层）中可启动的服务。 */
    public static List<DetectedService> detect(Path workspace) {
        return detect(workspace, HostOs.isWindows());
    }

    /** 支持显式指定 Windows / Unix 形态的重载，便于跨平台单测覆盖全部分支。 */
    public static List<DetectedService> detect(Path workspace, boolean windows) {
        Path realRoot = workspace != null && Files.isDirectory(workspace) ? toRealPathSafe(workspace) : null;
        if (realRoot == null) {
            return List.of();
        }
        List<DetectedService> configured = readConfiguredServices(realRoot);
        Set<String> coveredWorkdirs = new LinkedHashSet<>();
        configured.forEach(svc -> coveredWorkdirs.add(svc.workdir()));
        List<DetectedService> raw = new ArrayList<>(configured);
        for (Path dir : collectScanDirectories(realRoot)) {
            String relWorkdir = toRelativeWorkdir(realRoot, dir);
            if (!coveredWorkdirs.contains(relWorkdir)) {
                detectDirectory(realRoot, dir, relWorkdir, windows, raw);
            }
        }
        return deduplicateNames(raw);
    }

    private static List<Path> collectScanDirectories(Path realRoot) {
        List<Path> ordered = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        seen.add(realRoot);
        ordered.add(realRoot);
        collectSubdirs(realRoot, realRoot, 0, seen, ordered);
        return ordered;
    }

    private static void collectSubdirs(Path realRoot, Path current, int depth, Set<Path> seen, List<Path> out) {
        if (depth >= MAX_SCAN_DEPTH || out.size() >= MAX_SCANNED_DIRS) {
            return;
        }
        List<Path> children = listSafeChildDirs(realRoot, current);
        children.sort(Comparator.comparingInt(ProjectServiceDetector::dirPriority)
            .thenComparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)));
        for (Path child : children) {
            if (out.size() >= MAX_SCANNED_DIRS) {
                return;
            }
            Path realChild = toRealPathSafe(child);
            if (realChild != null && realChild.startsWith(realRoot) && seen.add(realChild)) {
                out.add(realChild);
                collectSubdirs(realRoot, realChild, depth + 1, seen, out);
            }
        }
    }

    private static List<Path> listSafeChildDirs(Path realRoot, Path dir) {
        List<Path> dirs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(child -> !Files.isSymbolicLink(child) && Files.isDirectory(child))
                .filter(child -> !child.getFileName().toString().startsWith(".")
                    && !IGNORED_DIRS.contains(child.getFileName().toString()))
                .filter(child -> isWithinRoot(realRoot, child)).forEach(dirs::add);
        } catch (IOException e) {
            LOG.debug("扫描服务子目录失败 ({}): {}", dir, e.getMessage());
        }
        return dirs;
    }

    private static int dirPriority(Path dir) {
        int idx = COMMON_SERVICE_DIRS.indexOf(dir.getFileName().toString().toLowerCase(Locale.ROOT));
        return idx >= 0 ? idx : COMMON_SERVICE_DIRS.size();
    }

    private static void detectDirectory(Path realRoot, Path dir, String workdir, boolean windows,
        List<DetectedService> out) {
        for (DetectedService svc : Arrays.asList(detectNode(realRoot, dir, workdir, windows),
            detectSpringBoot(realRoot, dir, workdir, windows), detectPython(realRoot, dir, workdir, windows),
            detectGo(realRoot, dir, workdir), detectRust(realRoot, dir, workdir))) {
            if (svc != null) {
                out.add(svc);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static DetectedService detectNode(Path realRoot, Path dir, String workdir, boolean windows) {
        String content = readBoundedFile(realRoot, dir.resolve("package.json"));
        if (content.isBlank()) {
            return null;
        }
        Map<String, Object> manifest;
        try {
            manifest = Jsons.mapper().readValue(content, Map.class);
        } catch (RuntimeException e) {
            LOG.debug("解析 package.json 失败 ({}): {}", dir, e.getMessage());
            return null;
        }
        if (manifest == null || !(manifest.get("scripts") instanceof Map<?, ?> scripts)) {
            return null;
        }
        ServiceRecipeSupport.NodeScriptSelection selected = ServiceRecipeSupport.selectNodeScript(scripts);
        if (selected == null) {
            return null;
        }
        String chosenName = selected.name();
        String chosenScript = selected.script();
        String command = detectNodePackageManager(realRoot, dir, windows) + " run " + chosenName;
        NodeProfile profile = classifyNodeProfile(chosenName, chosenScript, collectDependencyNames(manifest));
        ServiceRecipeSupport.PortHint portHintObj =
            ServiceRecipeSupport.detectNodePortHint(realRoot, dir, manifest, chosenScript, profile.defaultPort());
        int effectivePort = portHintObj.port() > 0 ? portHintObj.port() : profile.defaultPort();
        String portEnv = nonBlankOr(portHintObj.portEnv(), DEFAULT_PORT_ENV);
        String portHint = profile.cliPortFlag() ? "；支持 --port 覆盖端口" : "";
        String name = deriveServiceName(workdir, str(manifest.get("name")), profile.defaultName());
        return new DetectedService(name, profile.kind(), workdir, command, effectivePort, portEnv,
            loopbackReadyUrl(portEnv), profile.readyPattern(),
            "package.json (scripts." + chosenName + ", " + profile.label() + portHint + ")");
    }

    private static final List<NodeProfile> NODE_PROFILES =
        List.of(new NodeProfile("node-vite", "vite", "web", 5173, true, "(?i)Local:\\s*https?://|ready in"),
            new NodeProfile("node-next", "next", "web", 3000, true, "(?i)ready\\s*-|started server|Local:"),
            new NodeProfile("node-nuxt", "nuxt", "web", 3000, true, "(?i)Local:\\s*https?://|Nitro"),
            new NodeProfile("node-astro", "astro", "web", 4321, true, "(?i)Local\\s+https?://"),
            new NodeProfile("node-cra", "react-scripts", "web", 3000, false,
                "(?i)Compiled successfully|Local:\\s*https?://"),
            new NodeProfile("node-nest", "nest", "api", 3000, false, "(?i)Nest application successfully started"),
            new NodeProfile("node-express", "express", "api", 3000, false, "(?i)listening|started|running on"));
    private static final NodeProfile GENERIC_NODE_PROFILE =
        new NodeProfile("node", "node", "app", 3000, false, "(?i)listening|ready|Local:\\s*https?://");

    private static NodeProfile classifyNodeProfile(String scriptName, String script, Set<String> deps) {
        String lower = script.toLowerCase(Locale.ROOT);
        for (NodeProfile p : NODE_PROFILES) {
            boolean matched = switch (p.label()) {
                case "nuxt" -> lower.contains("nuxt") || lower.contains("nuxi") || deps.contains("nuxt");
                case "nest" -> lower.contains("nest") || deps.contains("@nestjs/core");
                default -> lower.contains(p.label()) || deps.contains(p.label());
            };
            if (matched) {
                boolean preview = "preview".equals(scriptName) || scriptName.startsWith("preview:")
                    || scriptName.startsWith("preview-") || scriptName.startsWith("preview_");
                return "vite".equals(p.label()) && preview
                    ? new NodeProfile(p.kind(), p.label(), p.defaultName(), 4173, true, p.readyPattern()) : p;
            }
        }
        return GENERIC_NODE_PROFILE;
    }

    private static Set<String> collectDependencyNames(Map<String, Object> manifest) {
        Set<String> names = new LinkedHashSet<>();
        for (String key : List.of("dependencies", "devDependencies")) {
            if (manifest.get(key) instanceof Map<?, ?> map) {
                map.keySet().stream().filter(Objects::nonNull).map(dep -> String.valueOf(dep).toLowerCase(Locale.ROOT))
                    .forEach(names::add);
            }
        }
        return names;
    }

    private static String detectNodePackageManager(Path realRoot, Path dir, boolean windows) {
        for (Path base : List.of(dir, realRoot)) {
            if (isSafeRegularFile(realRoot, base.resolve("pnpm-lock.yaml"))) {
                return windows ? "pnpm.cmd" : "pnpm";
            }
            if (isSafeRegularFile(realRoot, base.resolve("yarn.lock"))) {
                return windows ? "yarn.cmd" : "yarn";
            }
            if (isSafeRegularFile(realRoot, base.resolve("bun.lock"))
                || isSafeRegularFile(realRoot, base.resolve("bun.lockb"))) {
                return "bun";
            }
        }
        return windows ? "npm.cmd" : "npm";
    }

    private static DetectedService detectSpringBoot(Path realRoot, Path dir, String workdir, boolean windows) {
        String command = null;
        String source = null;
        String pom = readBoundedFile(realRoot, dir.resolve("pom.xml"));
        if (!pom.isBlank() && SPRING_MARKER.matcher(pom).find() && !isAggregatorPom(pom)) {
            command = wrapperCommand(realRoot, dir, windows, MAVEN_SPRING);
            source = "pom.xml (spring-boot)";
        } else {
            String gradleFile = "build.gradle";
            String gradle = readBoundedFile(realRoot, dir.resolve(gradleFile));
            if (gradle.isBlank()) {
                gradleFile = "build.gradle.kts";
                gradle = readBoundedFile(realRoot, dir.resolve(gradleFile));
            }
            if (!gradle.isBlank() && SPRING_MARKER.matcher(gradle).find()) {
                command = wrapperCommand(realRoot, dir, windows, GRADLE_SPRING);
                source = gradleFile + " (spring-boot)";
            }
        }
        if (command == null) {
            return null;
        }
        return new DetectedService(deriveServiceName(workdir, "", "backend"), "java-spring-boot", workdir, command,
            detectSpringConfiguredPort(realRoot, dir), SPRING_PORT_ENV, loopbackReadyUrl(SPRING_PORT_ENV),
            SPRING_READY_LOG, source);
    }

    private static boolean isAggregatorPom(String pom) {
        String lower = pom.toLowerCase(Locale.ROOT);
        return lower.contains("<packaging>pom</packaging>") && lower.contains("<modules>");
    }

    private static String wrapperCommand(Path realRoot, Path dir, boolean windows, BuildWrapper spec) {
        if (windows && isSafeRegularFile(realRoot, dir.resolve(spec.winWrapper()))) {
            return spec.winWrapper() + " " + spec.goal();
        }
        if (!windows && isSafeRegularFile(realRoot, dir.resolve(spec.unixWrapper()))) {
            return "./" + spec.unixWrapper() + " " + spec.goal();
        }
        return (windows ? spec.winTool() : spec.unixTool()) + " " + spec.goal();
    }

    private static int detectSpringConfiguredPort(Path realRoot, Path dir) {
        int port = firstMatchedPort(SPRING_PORT_PROP,
            readBoundedFile(realRoot, dir.resolve("src/main/resources/application.properties")));
        if (port > 0) {
            return port;
        }
        for (String ymlName : List.of("application.yml", "application.yaml")) {
            port = firstMatchedPort(SPRING_PORT_YML,
                readBoundedFile(realRoot, dir.resolve("src/main/resources/" + ymlName)));
            if (port > 0) {
                return port;
            }
        }
        return 8080;
    }

    private static DetectedService detectPython(Path realRoot, Path dir, String workdir, boolean windows) {
        String pyproject = readBoundedFile(realRoot, dir.resolve("pyproject.toml"));
        String requirements = readBoundedFile(realRoot, dir.resolve("requirements.txt"));
        boolean hasManagePy = isSafeRegularFile(realRoot, dir.resolve("manage.py"));
        if (pyproject.isBlank() && requirements.isBlank() && !hasManagePy) {
            return null;
        }
        String combined = (pyproject + "\n" + requirements).toLowerCase(Locale.ROOT);
        String sourceFile =
            !pyproject.isBlank() ? "pyproject.toml" : (!requirements.isBlank() ? "requirements.txt" : "manage.py");
        String py = resolvePythonBin(realRoot, dir, windows);
        String name = deriveServiceName(workdir, "", "api");
        if (combined.contains("fastapi") || combined.contains("uvicorn")) {
            String cmd = py + " -m uvicorn " + detectAsgiTarget(realRoot, dir) + " --host 127.0.0.1 --port 8000";
            return new DetectedService(name, "python-fastapi", workdir, cmd, 8000, DEFAULT_PORT_ENV,
                loopbackReadyUrl(DEFAULT_PORT_ENV), "(?i)Uvicorn running on|Application startup complete",
                sourceFile + " (fastapi/uvicorn)");
        }
        if (hasManagePy || combined.contains("django")) {
            return new DetectedService(name, "python-django", workdir, py + " manage.py runserver 127.0.0.1:8000", 8000,
                DEFAULT_PORT_ENV, loopbackReadyUrl(DEFAULT_PORT_ENV), "(?i)Starting development server at",
                sourceFile + " (django)");
        }
        if (combined.contains("flask")) {
            return new DetectedService(name, "python-flask", workdir, py + " -m flask run --host 127.0.0.1 --port 5000",
                5000, DEFAULT_PORT_ENV, loopbackReadyUrl(DEFAULT_PORT_ENV), "(?i)Running on http://",
                sourceFile + " (flask)");
        }
        return null;
    }

    private static String resolvePythonBin(Path realRoot, Path dir, boolean windows) {
        Path venv = windows ? dir.resolve(".venv/Scripts/python.exe") : dir.resolve(".venv/bin/python");
        if (isSafeRegularFile(realRoot, venv)) {
            return windows ? ".venv\\Scripts\\python.exe" : ".venv/bin/python";
        }
        return windows ? "python" : "python3";
    }

    private static String detectAsgiTarget(Path realRoot, Path dir) {
        for (String candidate : PYTHON_ASGI_CANDIDATES) {
            if (isSafeRegularFile(realRoot, dir.resolve(candidate))) {
                return candidate.substring(0, candidate.length() - 3).replace('/', '.') + ":app";
            }
        }
        return "main:app";
    }

    private static DetectedService detectGo(Path realRoot, Path dir, String workdir) {
        if (!isSafeRegularFile(realRoot, dir.resolve("go.mod"))) {
            return null;
        }
        String cmdTarget = isSafeRegularFile(realRoot, dir.resolve("main.go")) ? ""
            : findFirstGoCmdEntry(realRoot, dir.resolve("cmd"));
        if (cmdTarget == null) {
            return null;
        }
        String cmd = cmdTarget.isEmpty() ? "go run ." : "go run ./cmd/" + cmdTarget;
        String detail = cmdTarget.isEmpty() ? "go.mod + main.go" : "go.mod + cmd/" + cmdTarget;
        return new DetectedService(deriveServiceName(workdir, "", "api"), "go", workdir, cmd, 8080, DEFAULT_PORT_ENV,
            loopbackReadyUrl(DEFAULT_PORT_ENV), "(?i)listening|serving|started", detail);
    }

    private static String findFirstGoCmdEntry(Path realRoot, Path cmdDir) {
        if (Files.isSymbolicLink(cmdDir) || !Files.isDirectory(cmdDir) || !isWithinRoot(realRoot, cmdDir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(cmdDir)) {
            return stream.sorted().filter(e -> !Files.isSymbolicLink(e) && Files.isDirectory(e))
                .filter(e -> isWithinRoot(realRoot, e)).map(e -> e.getFileName().toString()).findFirst().orElse(null);
        } catch (IOException e) {
            LOG.debug("扫描 Go cmd 目录失败 ({}): {}", cmdDir, e.getMessage());
            return null;
        }
    }

    private static DetectedService detectRust(Path realRoot, Path dir, String workdir) {
        String cargo = readBoundedFile(realRoot, dir.resolve("Cargo.toml"));
        if (cargo.isBlank()) {
            return null;
        }
        String lower = cargo.toLowerCase(Locale.ROOT);
        if (lower.contains("[workspace]") && !lower.contains("[package]")) {
            return null;
        }
        for (String crate : RUST_WEB_CRATES) {
            if (Pattern.compile("(?m)^\\s*" + Pattern.quote(crate) + "\\s*=").matcher(lower).find()
                || lower.contains("\"" + crate + "\"")) {
                int port = "axum".equals(crate) ? 3000 : ("rocket".equals(crate) ? 8000 : 8080);
                return new DetectedService(deriveServiceName(workdir, "", "api"), "rust-" + crate, workdir, "cargo run",
                    port, DEFAULT_PORT_ENV, loopbackReadyUrl(DEFAULT_PORT_ENV),
                    "(?i)listening|rocket has launched|starting", "Cargo.toml (" + crate + ")");
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<DetectedService> readConfiguredServices(Path realRoot) {
        Map<String, DetectedService> merged = new LinkedHashMap<>();
        // runtime-services.json 最低优先级，settings.json 次之，settings.local.json 最高优先级覆盖同名服务
        for (String rel : List.of(ServiceRecipeSupport.RUNTIME_SERVICES_REL, ".pilot/settings.json",
            ".pilot/settings.local.json")) {
            String raw = readBoundedFile(realRoot, realRoot.resolve(rel));
            if (raw.isBlank()) {
                continue;
            }
            try {
                Map<String, Object> root = Jsons.mapper().readValue(raw, Map.class);
                parseConfiguredEntries(realRoot, root == null ? null : root.get("services"), rel, merged);
            } catch (RuntimeException e) {
                LOG.debug("解析 {} 的 services 配置失败: {}", rel, e.getMessage());
            }
        }
        return List.copyOf(merged.values());
    }

    private static void parseConfiguredEntries(Path realRoot, Object servicesObj, String source,
        Map<String, DetectedService> out) {
        if (servicesObj instanceof List<?> list) {
            int idx = 0;
            for (Object item : list) {
                idx++;
                if (item instanceof Map<?, ?> map) {
                    putConfigured(realRoot, map, "service-" + idx, source, out);
                }
            }
        } else if (servicesObj instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getValue() instanceof Map<?, ?> cfg) {
                    putConfigured(realRoot, cfg, String.valueOf(entry.getKey()), source, out);
                }
            }
        }
    }

    private static void putConfigured(Path realRoot, Map<?, ?> cfg, String fallbackName, String source,
        Map<String, DetectedService> out) {
        String command = str(cfg.get("command"));
        String workdir = sanitizeConfiguredWorkdir(realRoot, str(cfg.get("workdir")));
        if (command.isBlank() || workdir == null) {
            return;
        }
        String name = sanitizeServiceName(nonBlankOr(str(cfg.get("name")), fallbackName), "service");
        String kind = nonBlankOr(str(cfg.get("kind")), "custom");
        String portEnv = nonBlankOr(str(cfg.get("portEnv")), DEFAULT_PORT_ENV);
        int port = parseIntPort(cfg.get("defaultPort"), parseIntPort(cfg.get("port"), 0));
        String readyUrl = nonBlankOr(str(cfg.get("readyUrl")), port > 0 ? loopbackReadyUrl(portEnv) : "");
        out.put(name, new DetectedService(name, kind, workdir, command, port, portEnv, readyUrl,
            str(cfg.get("readyPattern")), source));
    }

    private static String sanitizeConfiguredWorkdir(Path realRoot, String rawWorkdir) {
        if (rawWorkdir.isBlank() || ".".equals(rawWorkdir)) {
            return ".";
        }
        try {
            Path resolved = realRoot.resolve(rawWorkdir.replace('\\', '/')).normalize();
            if (!resolved.startsWith(realRoot)) {
                return null;
            }
            if (Files.exists(resolved)) {
                Path real = toRealPathSafe(resolved);
                return real != null && real.startsWith(realRoot) ? toRelativeWorkdir(realRoot, real) : null;
            }
            return toRelativeWorkdir(realRoot, resolved);
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static List<DetectedService> deduplicateNames(List<DetectedService> raw) {
        List<DetectedService> out = new ArrayList<>(raw.size());
        Set<String> used = new LinkedHashSet<>();
        for (DetectedService svc : raw) {
            String base = sanitizeServiceName(svc.name(), "service");
            String candidate = base;
            int suffix = 2;
            while (!used.add(candidate)) {
                String tail = "-" + suffix++;
                int maxPrefix = Math.max(1, 64 - tail.length());
                candidate = (base.length() > maxPrefix ? base.substring(0, maxPrefix) : base) + tail;
            }
            out.add(candidate.equals(svc.name()) ? svc : new DetectedService(candidate, svc.kind(), svc.workdir(),
                svc.command(), svc.defaultPort(), svc.portEnv(), svc.readyUrl(), svc.readyPattern(), svc.source()));
        }
        return List.copyOf(out);
    }

    private static String deriveServiceName(String workdir, String manifestName, String fallback) {
        if (!".".equals(workdir)) {
            return sanitizeServiceName(workdir.replace('/', '-'), fallback);
        }
        if (manifestName != null && !manifestName.isBlank()) {
            int slash = manifestName.lastIndexOf('/');
            return sanitizeServiceName(slash >= 0 ? manifestName.substring(slash + 1) : manifestName, fallback);
        }
        return sanitizeServiceName(fallback, "service");
    }

    private static String sanitizeServiceName(String raw, String fallback) {
        String cleaned = raw == null ? "" : NON_NAME_CHARS.matcher(raw.strip()).replaceAll("-");
        cleaned = cleaned.replaceAll("^[^A-Za-z0-9]+", "").replaceAll("-+$", "");
        if (cleaned.isEmpty()) {
            cleaned = fallback;
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    private static String loopbackReadyUrl(String portEnv) {
        return "http://127.0.0.1:${" + portEnv + "}/";
    }

    private static int firstMatchedPort(Pattern pattern, String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        Matcher m = pattern.matcher(text);
        return m.find() ? parsePortString(m.group(1), 0) : 0;
    }

    private static int parseIntPort(Object raw, int fallback) {
        if (raw instanceof Number n) {
            int p = n.intValue();
            return p >= 1 && p <= 65535 ? p : fallback;
        }
        return raw instanceof String s ? parsePortString(s, fallback) : fallback;
    }

    private static int parsePortString(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int p = Integer.parseInt(raw.strip());
            return p >= 1 && p <= 65535 ? p : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String nonBlankOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String toRelativeWorkdir(Path realRoot, Path dir) {
        String rel = realRoot.relativize(dir).toString().replace('\\', '/');
        return rel.isEmpty() ? "." : rel;
    }

    private static boolean isWithinRoot(Path realRoot, Path candidate) {
        Path real = toRealPathSafe(candidate);
        return real != null && real.startsWith(realRoot);
    }

    private static boolean isSafeRegularFile(Path realRoot, Path candidate) {
        return candidate != null && Files.isRegularFile(candidate) && isWithinRoot(realRoot, candidate);
    }

    private static String readBoundedFile(Path realRoot, Path candidate) {
        if (!isSafeRegularFile(realRoot, candidate)) {
            return "";
        }
        try {
            return Files.size(candidate) > MAX_MANIFEST_BYTES ? ""
                : Files.readString(candidate, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.debug("读取配置文件失败 ({}): {}", candidate, e.getMessage());
            return "";
        }
    }

    private static Path toRealPathSafe(Path path) {
        try {
            return path.toAbsolutePath().normalize().toRealPath();
        } catch (IOException e) {
            return null;
        }
    }
}
