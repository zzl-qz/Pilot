package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.tool.command.ProjectServiceDetector.DetectedService;
import com.pilot.kit.wire.Jsons;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 多技术栈单目录启发式服务探测器：按目录识别 Node、Spring Boot（Maven/Gradle）、Python、Go 与 Rust Web 服务
 */
@Slf4j
final class ProjectServiceStackDetectors {

    private static final String DEFAULT_PORT_ENV = "PORT"; // 默认端口环境变量名
    private static final String SPRING_PORT_ENV = "SERVER_PORT"; // Spring Boot 默认端口环境变量名
    private static final String SPRING_READY_LOG = "(?i)Started\\s+\\S+\\s+in\\s+[0-9.]+\\s+seconds"; // Spring Boot 就绪日志模式
    private static final List<String> PYTHON_ASGI_CANDIDATES =
        List.of("main.py", "app.py", "server.py", "app/main.py", "src/main.py", "api/main.py"); // 常见 Python ASGI 入口文件
    private static final List<String> RUST_WEB_CRATES = List.of("axum", "actix-web", "rocket", "warp", "poem", "salvo"); // 常见 Rust Web 框架
    private static final Pattern SPRING_MARKER = Pattern.compile("(?i)spring-boot|org\\.springframework\\.boot"); // Gradle Spring Boot 特征

    @Getter
    private static class NodeProfile {
        private final String kind; // 服务类型标识
        private final String label; // 框架匹配关键字与来源标签
        private final String defaultName; // 默认服务名
        private final int defaultPort; // 框架默认端口
        private final boolean cliPortFlag; // 是否支持 --port 参数覆写
        private final String readyPattern; // 启动就绪日志正则

        private NodeProfile(String kind, String label, String defaultName, int defaultPort, boolean cliPortFlag,
            String readyPattern) {
            this.kind = kind;
            this.label = label;
            this.defaultName = defaultName;
            this.defaultPort = defaultPort;
            this.cliPortFlag = cliPortFlag;
            this.readyPattern = readyPattern;
        }
    }

    @Getter
    private static class BuildWrapper {
        private final String winWrapper; // Windows 包装脚本名
        private final String unixWrapper; // Unix 包装脚本名
        private final String winTool; // Windows 全局构建命令
        private final String unixTool; // Unix 全局构建命令
        private final String goal; // 启动目标或任务名

        private BuildWrapper(String winWrapper, String unixWrapper, String winTool, String unixTool, String goal) {
            this.winWrapper = winWrapper;
            this.unixWrapper = unixWrapper;
            this.winTool = winTool;
            this.unixTool = unixTool;
            this.goal = goal;
        }
    }

    private static final BuildWrapper MAVEN_SPRING =
        new BuildWrapper("mvnw.cmd", "mvnw", "mvn.cmd", "mvn", "spring-boot:run");
    private static final BuildWrapper GRADLE_SPRING =
        new BuildWrapper("gradlew.bat", "gradlew", "gradle.bat", "gradle", "bootRun");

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

    private ProjectServiceStackDetectors() {
    }

    // 依次对单个目录运行 Node / Spring Boot / Python / Go / Rust 探测，收集识别出的服务
    static void detectDirectory(Path realRoot, Path dir, String workdir, boolean windows, boolean skipMaven,
        List<DetectedService> out) {
        for (DetectedService svc : Arrays.asList(detectNode(realRoot, dir, workdir, windows),
            detectSpringBoot(realRoot, dir, workdir, windows, skipMaven), detectPython(realRoot, dir, workdir, windows),
            detectGo(realRoot, dir, workdir), detectRust(realRoot, dir, workdir))) {
            if (svc != null) {
                out.add(svc);
            }
        }
    }

    // 探测 Node 服务：解析 package.json -> 挑启动脚本 -> 识别包管理器与框架画像 -> 推断端口和环境变量
    @SuppressWarnings("unchecked")
    private static DetectedService detectNode(Path realRoot, Path dir, String workdir, boolean windows) {
        String content = ProjectServiceDetector.readBoundedFile(realRoot, dir.resolve("package.json"));
        if (content.isBlank()) {
            return null;
        }
        Map<String, Object> manifest;
        try {
            manifest = Jsons.mapper().readValue(content, Map.class);
        } catch (RuntimeException e) {
            log.debug("解析 package.json 失败 ({}): {}", dir, e.getMessage());
            return null;
        }
        if (manifest == null || !(manifest.get("scripts") instanceof Map<?, ?> scripts)) {
            return null;
        }

        // 挑出最像启动服务的脚本，并结合 lockfile 和依赖名识别包管理器、框架画像与真实端口
        ServiceRecipeSupport.NodeScriptSelection selected = ServiceRecipeSupport.selectNodeScript(scripts);
        if (selected == null) {
            return null;
        }
        String chosenName = selected.getName();
        String chosenScript = selected.getScript();
        String packageManager = detectNodePackageManager(realRoot, dir, windows);
        String command = packageManager + " run " + chosenName;
        NodeProfile profile = classifyNodeProfile(chosenName, chosenScript, collectDependencyNames(manifest));
        ServiceRecipeSupport.PortHint portHintObj =
            ServiceRecipeSupport.detectNodePortHint(realRoot, dir, manifest, chosenScript, profile.getDefaultPort());
        int effectivePort = portHintObj.getPort() > 0 ? portHintObj.getPort() : profile.getDefaultPort();
        String portEnv = ProjectServiceDetector.nonBlankOr(portHintObj.getPortEnv(), DEFAULT_PORT_ENV);

        // 组装来源备注（对支持 --port 的前端框架注明 pnpm 传参注意事项）并返回探测结果
        boolean isPnpm = "pnpm".equals(packageManager) || "pnpm.cmd".equals(packageManager);
        String portHint = "";
        if (profile.isCliPortFlag()) {
            portHint = isPnpm ? "；支持 --port 覆盖端口（pnpm 直接传参勿加 --）" : "；支持 --port 覆盖端口";
        }
        String name = ProjectServiceDetector.deriveServiceName(workdir, ProjectServiceDetector.str(manifest.get("name")),
            profile.getDefaultName());
        return new DetectedService(name, profile.getKind(), workdir, command, effectivePort, portEnv,
            ProjectServiceDetector.loopbackReadyUrl(portEnv), profile.getReadyPattern(),
            "package.json (scripts." + chosenName + ", " + profile.getLabel() + portHint + ")");
    }

    // 按脚本内容和依赖名匹配前端/Node 框架画像（Vite preview 单独修正默认端口为 4173）
    private static NodeProfile classifyNodeProfile(String scriptName, String script, Set<String> deps) {
        String lower = script.toLowerCase(Locale.ROOT);
        for (NodeProfile p : NODE_PROFILES) {
            boolean matched = switch (p.getLabel()) {
                case "nuxt" -> lower.contains("nuxt") || lower.contains("nuxi") || deps.contains("nuxt");
                case "nest" -> lower.contains("nest") || deps.contains("@nestjs/core");
                default -> lower.contains(p.getLabel()) || deps.contains(p.getLabel());
            };
            if (!matched) continue;
            // vite preview 默认监听 4173 而不是 dev 的 5173，单独返回修正端口的画像
            boolean preview = "preview".equals(scriptName) || scriptName.startsWith("preview:")
                || scriptName.startsWith("preview-") || scriptName.startsWith("preview_");
            return "vite".equals(p.getLabel()) && preview
                ? new NodeProfile(p.getKind(), p.getLabel(), p.getDefaultName(), 4173, true, p.getReadyPattern())
                : p;
        }
        return GENERIC_NODE_PROFILE;
    }

    // 汇总 package.json 里的 dependencies 和 devDependencies 小写包名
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

    // 按当前目录 -> 仓库根顺序检查 lockfile，依次优先 pnpm / yarn / bun，最后兜底 npm
    private static String detectNodePackageManager(Path realRoot, Path dir, boolean windows) {
        // 多个子项目可能共用一份锁文件，当前目录没找到就再看仓库根目录。
        for (Path base : List.of(dir, realRoot)) {
            if (ProjectServiceDetector.isSafeRegularFile(realRoot, base.resolve("pnpm-lock.yaml"))) {
                return windows ? "pnpm.cmd" : "pnpm";
            }
            if (ProjectServiceDetector.isSafeRegularFile(realRoot, base.resolve("yarn.lock"))) {
                return windows ? "yarn.cmd" : "yarn";
            }
            if (ProjectServiceDetector.isSafeRegularFile(realRoot, base.resolve("bun.lock"))
                || ProjectServiceDetector.isSafeRegularFile(realRoot, base.resolve("bun.lockb"))) {
                return "bun";
            }
        }
        return windows ? "npm.cmd" : "npm";
    }

    // 探测单模块 Spring Boot 服务（先看 pom.xml，再看 build.gradle / build.gradle.kts），并提取配置端口和健康路径
    private static DetectedService detectSpringBoot(Path realRoot, Path dir, String workdir, boolean windows,
        boolean skipMaven) {
        String command = null;
        String source = null;

        // 1. 优先识别 Maven（若已被多模块 Reactor 认领则跳过），否则再扫 Gradle 构建脚本
        String pom = skipMaven ? "" : ProjectServiceDetector.readBoundedFile(realRoot, dir.resolve("pom.xml"));
        if (!pom.isBlank() && MavenServiceDetector.isSpringBootRunnable(realRoot, dir, pom)) {
            command = wrapperCommand(realRoot, dir, windows, MAVEN_SPRING);
            source = "pom.xml (spring-boot)";
        } else {
            String gradleFile = "build.gradle";
            String gradle = ProjectServiceDetector.readBoundedFile(realRoot, dir.resolve(gradleFile));
            if (gradle.isBlank()) {
                gradleFile = "build.gradle.kts";
                gradle = ProjectServiceDetector.readBoundedFile(realRoot, dir.resolve(gradleFile));
            }
            if (!gradle.isBlank() && SPRING_MARKER.matcher(gradle).find()) {
                command = wrapperCommand(realRoot, dir, windows, GRADLE_SPRING);
                source = gradleFile + " (spring-boot)";
            }
        }
        if (command == null) {
            return null;
        }

        // 2. 扫 application.yml/properties 推断实际端口和 actuator 健康检查路径
        MavenServiceDetector.JavaServiceConfig cfg =
            MavenServiceDetector.inspectJavaServiceConfig(realRoot, dir, pom, true);
        return new DetectedService(ProjectServiceDetector.deriveServiceName(workdir, "", "backend"), "java-spring-boot",
            workdir, command, cfg.getPort(), SPRING_PORT_ENV,
            MavenServiceDetector.resolveJavaReadyUrl(SPRING_PORT_ENV, cfg, true), SPRING_READY_LOG, source);
    }

    // 优先使用项目自带 mvnw/gradlew 包装脚本，没有再回退全局命令
    private static String wrapperCommand(Path realRoot, Path dir, boolean windows, BuildWrapper spec) {
        if (windows && ProjectServiceDetector.isSafeRegularFile(realRoot, dir.resolve(spec.getWinWrapper()))) {
            return spec.getWinWrapper() + " " + spec.getGoal();
        }
        if (!windows && ProjectServiceDetector.isSafeRegularFile(realRoot, dir.resolve(spec.getUnixWrapper()))) {
            return "./" + spec.getUnixWrapper() + " " + spec.getGoal();
        }
        return (windows ? spec.getWinTool() : spec.getUnixTool()) + " " + spec.getGoal();
    }

    // 探测 Python Web 服务：从 pyproject.toml / requirements.txt / manage.py 依次识别 FastAPI、Django 和 Flask
    private static DetectedService detectPython(Path realRoot, Path dir, String workdir, boolean windows) {
        String pyproject = ProjectServiceDetector.readBoundedFile(realRoot, dir.resolve("pyproject.toml"));
        String requirements = ProjectServiceDetector.readBoundedFile(realRoot, dir.resolve("requirements.txt"));
        boolean hasManagePy = ProjectServiceDetector.isSafeRegularFile(realRoot, dir.resolve("manage.py"));
        if (pyproject.isBlank() && requirements.isBlank() && !hasManagePy) {
            return null;
        }

        // 优先使用目录下的 .venv 虚拟环境解释器，按框架生成绑定 127.0.0.1 的启动命令
        String combined = (pyproject + "\n" + requirements).toLowerCase(Locale.ROOT);
        String sourceFile =
            !pyproject.isBlank() ? "pyproject.toml" : (!requirements.isBlank() ? "requirements.txt" : "manage.py");
        String py = resolvePythonBin(realRoot, dir, windows);
        String name = ProjectServiceDetector.deriveServiceName(workdir, "", "api");
        if (combined.contains("fastapi") || combined.contains("uvicorn")) {
            String cmd = py + " -m uvicorn " + detectAsgiTarget(realRoot, dir) + " --host 127.0.0.1 --port 8000";
            return new DetectedService(name, "python-fastapi", workdir, cmd, 8000, DEFAULT_PORT_ENV,
                ProjectServiceDetector.loopbackReadyUrl(DEFAULT_PORT_ENV),
                "(?i)Uvicorn running on|Application startup complete", sourceFile + " (fastapi/uvicorn)");
        }
        if (hasManagePy || combined.contains("django")) {
            return new DetectedService(name, "python-django", workdir, py + " manage.py runserver 127.0.0.1:8000", 8000,
                DEFAULT_PORT_ENV, ProjectServiceDetector.loopbackReadyUrl(DEFAULT_PORT_ENV),
                "(?i)Starting development server at", sourceFile + " (django)");
        }
        if (combined.contains("flask")) {
            return new DetectedService(name, "python-flask", workdir, py + " -m flask run --host 127.0.0.1 --port 5000",
                5000, DEFAULT_PORT_ENV, ProjectServiceDetector.loopbackReadyUrl(DEFAULT_PORT_ENV),
                "(?i)Running on http://", sourceFile + " (flask)");
        }
        return null;
    }

    // 优先使用工作区自带 .venv 解释器，避免沙箱里找不到全局依赖
    private static String resolvePythonBin(Path realRoot, Path dir, boolean windows) {
        Path venv = windows ? dir.resolve(".venv/Scripts/python.exe") : dir.resolve(".venv/bin/python");
        if (ProjectServiceDetector.isSafeRegularFile(realRoot, venv)) {
            return windows ? ".venv\\Scripts\\python.exe" : ".venv/bin/python";
        }
        return windows ? "python" : "python3";
    }

    // 探测常见的 FastAPI/Uvicorn 入口模块路径（如 src/main.py -> src.main:app）
    private static String detectAsgiTarget(Path realRoot, Path dir) {
        for (String candidate : PYTHON_ASGI_CANDIDATES) {
            if (ProjectServiceDetector.isSafeRegularFile(realRoot, dir.resolve(candidate))) {
                return candidate.substring(0, candidate.length() - 3).replace('/', '.') + ":app";
            }
        }
        return "main:app";
    }

    // 探测 Go 服务：存在 go.mod 且有根目录 main.go 或 cmd/<entry> 子目录时生成 go run 启动项
    private static DetectedService detectGo(Path realRoot, Path dir, String workdir) {
        if (!ProjectServiceDetector.isSafeRegularFile(realRoot, dir.resolve("go.mod"))) {
            return null;
        }
        // 优先根目录 main.go，没有再取 cmd/ 下的第一个子目录入口
        String cmdTarget = ProjectServiceDetector.isSafeRegularFile(realRoot, dir.resolve("main.go")) ? ""
            : findFirstGoCmdEntry(realRoot, dir.resolve("cmd"));
        if (cmdTarget == null) {
            return null;
        }
        String cmd = cmdTarget.isEmpty() ? "go run ." : "go run ./cmd/" + cmdTarget;
        String detail = cmdTarget.isEmpty() ? "go.mod + main.go" : "go.mod + cmd/" + cmdTarget;
        return new DetectedService(ProjectServiceDetector.deriveServiceName(workdir, "", "api"), "go", workdir, cmd,
            8080, DEFAULT_PORT_ENV, ProjectServiceDetector.loopbackReadyUrl(DEFAULT_PORT_ENV),
            "(?i)listening|serving|started", detail);
    }

    // 找 Go cmd/ 目录下字典序第一个非软链子目录作为默认启动入口
    private static String findFirstGoCmdEntry(Path realRoot, Path cmdDir) {
        if (Files.isSymbolicLink(cmdDir) || !Files.isDirectory(cmdDir)
            || !ProjectServiceDetector.isWithinRoot(realRoot, cmdDir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(cmdDir)) {
            return stream.sorted().filter(e -> !Files.isSymbolicLink(e) && Files.isDirectory(e))
                .filter(e -> ProjectServiceDetector.isWithinRoot(realRoot, e)).map(e -> e.getFileName().toString())
                .findFirst().orElse(null);
        } catch (IOException e) {
            log.debug("扫描 Go cmd 目录失败 ({}): {}", cmdDir, e.getMessage());
            return null;
        }
    }

    // 探测 Rust Web 服务：跳过纯 Cargo workspace 根，匹配 axum/actix-web/rocket 等依赖并推断默认端口
    private static DetectedService detectRust(Path realRoot, Path dir, String workdir) {
        String cargo = ProjectServiceDetector.readBoundedFile(realRoot, dir.resolve("Cargo.toml"));
        if (cargo.isBlank()) {
            return null;
        }
        // 仅声明 [workspace] 没有 [package] 的聚合根目录不能直接 cargo run
        String lower = cargo.toLowerCase(Locale.ROOT);
        if (lower.contains("[workspace]") && !lower.contains("[package]")) {
            return null;
        }
        // 识别常见 Rust Web 框架依赖并给出对应的默认端口和启动日志正则
        for (String crate : RUST_WEB_CRATES) {
            if (!Pattern.compile("(?m)^\\s*" + Pattern.quote(crate) + "\\s*=").matcher(lower).find()
                && !lower.contains("\"" + crate + "\"")) continue;
            int port = "axum".equals(crate) ? 3000 : ("rocket".equals(crate) ? 8000 : 8080);
            return new DetectedService(ProjectServiceDetector.deriveServiceName(workdir, "", "api"), "rust-" + crate,
                workdir, "cargo run", port, DEFAULT_PORT_ENV,
                ProjectServiceDetector.loopbackReadyUrl(DEFAULT_PORT_ENV),
                "(?i)listening|rocket has launched|starting", "Cargo.toml (" + crate + ")");
        }
        return null;
    }
}
