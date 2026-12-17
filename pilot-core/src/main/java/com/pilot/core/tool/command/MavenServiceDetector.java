package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.tool.command.ProjectServiceDetector.DetectedService;

/**
 * 多模块 Maven Reactor 与 Spring Boot / 可执行 JAR 服务探测器：
 * 递归扫描根 {@code pom.xml} 的 {@code <modules>}（最多 2 层），识别真正可运行的服务模块，
 * 提取真实端口、健康检查路径、构建命令/已构建 JAR 与依赖启动顺序（registry/nameserver → gateway → admin）。
 */
final class MavenServiceDetector {
    private static final Logger LOG = LoggerFactory.getLogger(MavenServiceDetector.class);

    private static final int MAX_MAVEN_DEPTH = 2;
    private static final int MAX_JAVA_SCAN_FILES = 32;
    private static final String SPRING_PORT_ENV = "SERVER_PORT";
    private static final String SPRING_READY_LOG = "(?i)Started\\s+\\S+\\s+in\\s+[0-9.]+\\s+seconds";
    private static final String EXEC_JAR_READY_LOG = "(?i)started|listening|running|ready";
    private static final List<String> SPRING_CONFIG_FILES = List.of("application.properties", "application.yml",
        "application.yaml", "application-dev.yml", "application-dev.yaml", "application-dev.properties",
        "application-local.yml", "application-local.yaml", "application-local.properties");

    private static final Pattern XML_COMMENT = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern XML_MODULE = Pattern.compile("<module>\\s*([^<\\s][^<]*?)\\s*</module>");
    private static final Pattern XML_ARTIFACT_ID = Pattern.compile("<artifactId>\\s*([^<\\s][^<]*?)\\s*</artifactId>");
    private static final Pattern XML_FINAL_NAME = Pattern.compile("<finalName>\\s*([^<\\s][^<]*?)\\s*</finalName>");
    private static final Pattern XML_STRIP_SECTIONS =
        Pattern.compile("(?s)<(?:parent|dependencies|dependencyManagement|build|profiles|reporting)\\b[^>]*>.*?"
            + "</(?:parent|dependencies|dependencyManagement|build|profiles|reporting)>");
    private static final Pattern XML_TEST_SCOPE = Pattern.compile("(?is)<scope>\\s*test\\s*</scope>");
    private static final Pattern XML_DEP_MGMT =
        Pattern.compile("(?s)<dependencyManagement\\b[^>]*>.*?</dependencyManagement>");
    private static final Pattern SPRING_WEB_STARTER =
        Pattern.compile("(?i)spring-boot-starter-(?:web|webflux|jersey|rsocket|graphql)\\b");
    private static final Pattern EXEC_JAR_PLUGIN =
        Pattern.compile("(?i)(?:maven-shade-plugin|maven-assembly-plugin|maven-jar-plugin|exec-maven-plugin)");
    private static final Pattern PROP_SERVER_PORT =
        Pattern.compile("(?m)^\\s*server\\.port\\s*=\\s*['\"]?(?:\\$\\{[^}:]+:)?(\\d{2,5})\\}?['\"]?\\s*$");
    private static final Pattern PROP_MGMT_PORT = Pattern
        .compile("(?m)^\\s*management\\.server\\.port\\s*=\\s*['\"]?(?:\\$\\{[^}:]+:)?(\\d{2,5})\\}?['\"]?\\s*$");
    private static final Pattern YAML_FLAT_SERVER_PORT =
        Pattern.compile("(?i)^\\s*server\\.port\\s*:\\s*['\"]?(?:\\$\\{[^}:]+:)?(\\d{2,5})\\}?['\"]?(?:\\s+#.*)?$");
    private static final Pattern YAML_FLAT_MGMT_PORT = Pattern.compile(
        "(?i)^\\s*management\\.server\\.port\\s*:\\s*['\"]?(?:\\$\\{[^}:]+:)?(\\d{2,5})\\}?['\"]?(?:\\s+#.*)?$");
    private static final Pattern YAML_PORT_VALUE =
        Pattern.compile("(?i)^\\s*port\\s*:\\s*['\"]?(?:\\$\\{[^}:]+:)?(\\d{2,5})\\}?['\"]?(?:\\s+#.*)?$");
    private static final Pattern YAML_MANAGE_PORT =
        Pattern.compile("(?i)^\\s*managePort\\s*:\\s*['\"]?(?:\\$\\{[^}:]+:)?(\\d{2,5})\\}?['\"]?(?:\\s+#.*)?$");
    private static final Pattern HEALTH_ROUTE_MAPPING =
        Pattern.compile("@(?:Get|Request)Mapping\\s*\\([^)]*\"(/(?:healthz?|api/health|_manage/health))\"");
    private static final Pattern MANAGE_HEALTH_LITERAL = Pattern.compile("(?<![A-Za-z0-9_])/_manage/health\\b");

    record JavaServiceConfig(int port, boolean separateMgmtPort, int managePort, String healthPath) {
    }

    private record MavenCandidate(String name, String kind, String workdir, String command, int port, String portEnv,
        String readyUrl, String readyPattern, String baseSource, int tier, String roleLabel, int orderIndex) {
    }

    private MavenServiceDetector() {
    }

    /** 探测根 {@code pom.xml} 声明的多模块 Maven Reactor 下所有可运行服务，并按可识别依赖角色排序。 */
    static List<DetectedService> detectReactorServices(Path realRoot, boolean windows, Set<String> coveredWorkdirs,
        Set<Path> claimedDirs) {
        String rootPom = stripXmlComments(ServiceRecipeSupport.readBounded(realRoot, realRoot.resolve("pom.xml")));
        if (rootPom.isBlank() || !rootPom.toLowerCase(Locale.ROOT).contains("<modules>")) {
            return List.of();
        }
        List<Path> moduleDirs = new ArrayList<>();
        collectMavenModules(realRoot, realRoot, rootPom, 0, new LinkedHashSet<>(), moduleDirs);
        if (moduleDirs.isEmpty()) {
            return List.of();
        }
        String rootMvn = resolveRootMavenBin(realRoot, windows);
        List<MavenCandidate> candidates = new ArrayList<>();
        int index = 0;
        for (Path modDir : moduleDirs) {
            String relWorkdir = ServiceRecipeSupport.normalizeRelativeWorkdir(realRoot, modDir.toString());
            if (coveredWorkdirs.contains(relWorkdir)) {
                continue;
            }
            String modPom = stripXmlComments(ServiceRecipeSupport.readBounded(realRoot, modDir.resolve("pom.xml")));
            boolean standaloneOwnWrapper = !modPom.contains("<parent>")
                && (Files.isRegularFile(modDir.resolve("mvnw")) || Files.isRegularFile(modDir.resolve("mvnw.cmd")));
            if (standaloneOwnWrapper) {
                continue;
            }
            claimedDirs.add(modDir);
            MavenCandidate candidate = inspectMavenModule(realRoot, modDir, relWorkdir, modPom, rootMvn, index++);
            if (candidate != null) {
                candidates.add(candidate);
            }
        }
        return finalizeCandidates(candidates);
    }

    private static void collectMavenModules(Path realRoot, Path parentDir, String pom, int depth, Set<Path> seen,
        List<Path> out) {
        if (depth >= MAX_MAVEN_DEPTH) {
            return;
        }
        Matcher m = XML_MODULE.matcher(pom);
        while (m.find()) {
            String rel = m.group(1).strip().replace('\\', '/');
            if (rel.isEmpty() || rel.contains("..")) {
                continue;
            }
            Path child = resolveSafeChildDir(realRoot, parentDir, rel);
            if (child == null || !seen.add(child)) {
                continue;
            }
            out.add(child);
            String childPom = stripXmlComments(ServiceRecipeSupport.readBounded(realRoot, child.resolve("pom.xml")));
            if (childPom.toLowerCase(Locale.ROOT).contains("<modules>")) {
                collectMavenModules(realRoot, child, childPom, depth + 1, seen, out);
            }
        }
    }

    private static MavenCandidate inspectMavenModule(Path realRoot, Path modDir, String relWorkdir, String modPom,
        String rootMvn, int index) {
        if (modPom.isBlank() || isAggregatorModule(modPom)) {
            return null;
        }
        boolean springBoot = isSpringBootRunnable(realRoot, modDir, modPom);
        boolean execJar = !springBoot && hasExecutableMainClass(modPom);
        if (!springBoot && !execJar) {
            return null;
        }
        String artifactId = extractModuleArtifactId(modPom);
        String name = artifactId.isBlank() ? modDir.getFileName().toString() : artifactId;
        String finalName = firstGroup(XML_FINAL_NAME, modPom);
        JavaServiceConfig cfg = inspectJavaServiceConfig(realRoot, modDir, modPom, springBoot);
        String builtJar = findBuiltExecutableJar(realRoot, modDir, finalName, artifactId);
        String command;
        String buildHint;
        if (!builtJar.isBlank()) {
            command = "java -jar " + relWorkdir + "/target/" + builtJar;
            boolean staleJar = ServiceRecipeSupport.isBuiltJarStale(modDir, modDir.resolve("target").resolve(builtJar),
                MAX_JAVA_SCAN_FILES);
            buildHint =
                (staleJar ? "检测到旧 jar（早于 pom.xml/源码），建议先重打: " : "已构建 jar，重打: ") + rootMvn + " -DskipTests install";
        } else if (springBoot) {
            command = rootMvn + " -pl " + relWorkdir + " -am spring-boot:run";
            buildHint = "构建前提: " + rootMvn + " -DskipTests install";
        } else {
            String jarName = (!finalName.isBlank() ? finalName : name) + ".jar";
            command = "java -jar " + relWorkdir + "/target/" + jarName;
            buildHint = "构建前提: " + rootMvn + " -DskipTests install";
        }
        String portEnv = springBoot ? SPRING_PORT_ENV : ServiceReadinessProbe.DEFAULT_PORT_ENV;
        String readyUrl = resolveJavaReadyUrl(portEnv, cfg, springBoot);
        String readyPattern = springBoot ? SPRING_READY_LOG : EXEC_JAR_READY_LOG;
        String kind = springBoot ? "java-spring-boot" : "java-maven-app";
        String mgmtNote = cfg.managePort() > 0 ? "; managePort=" + cfg.managePort() : "";
        String privilegedPortNote = cfg.port() > 0 && cfg.port() < 1024 ? "; 低端口(<1024)本机直启可改用高位端口" : "";
        String source = relWorkdir + "/pom.xml (maven multi-module, " + kind + "; " + buildHint + mgmtNote
            + privilegedPortNote + ")";
        int tier = classifyStartupTier(name, relWorkdir);
        return new MavenCandidate(name, kind, ".", command, cfg.port(), portEnv, readyUrl, readyPattern, source, tier,
            startupRoleLabel(tier), index);
    }

    private static List<DetectedService> finalizeCandidates(List<MavenCandidate> list) {
        if (list.isEmpty()) {
            return List.of();
        }
        list.sort(Comparator.comparingInt(MavenCandidate::tier).thenComparingInt(MavenCandidate::orderIndex));
        long distinctKnownTiers = list.stream().map(MavenCandidate::tier).filter(t -> t != 3).distinct().count();
        boolean annotateOrder = list.size() >= 2 && distinctKnownTiers >= 2;
        List<DetectedService> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            MavenCandidate c = list.get(i);
            String source = c.baseSource();
            if (annotateOrder) {
                String role = c.roleLabel().isEmpty() ? "" : " " + c.roleLabel();
                source = source.substring(0, source.length() - 1) + "; 启动顺序: #" + (i + 1) + role + ")";
            }
            out.add(new DetectedService(c.name(), c.kind(), c.workdir(), c.command(), c.port(), c.portEnv(),
                c.readyUrl(), c.readyPattern(), source));
        }
        return out;
    }

    /** 判定 Maven/Spring 模块是否真正可运行（排除 BOM、starter 库、纯 test 依赖）。 */
    static boolean isSpringBootRunnable(Path realRoot, Path dir, String rawPom) {
        String pom = stripXmlComments(rawPom);
        if (pom.isBlank() || isAggregatorModule(pom)) {
            return false;
        }
        if (pom.toLowerCase(Locale.ROOT).contains("spring-boot-maven-plugin")) {
            return true;
        }
        String runtimePom = stripTestDependencies(XML_DEP_MGMT.matcher(pom).replaceAll(""));
        if (SPRING_WEB_STARTER.matcher(runtimePom).find()) {
            return true;
        }
        return scanJavaMainFiles(realRoot, dir, "@SpringBootApplication") != null;
    }

    /** 解析 Spring Boot 或可执行 Java 模块的端口、独立管理口与健康检查路径。 */
    static JavaServiceConfig inspectJavaServiceConfig(Path realRoot, Path dir, String rawPom, boolean springBoot) {
        int port = 0;
        boolean separateMgmtPort = false;
        int managePort = 0;
        Path resDir = dir.resolve("src/main/resources");
        for (String cfgName : SPRING_CONFIG_FILES) {
            String text = ServiceRecipeSupport.readBounded(realRoot, resDir.resolve(cfgName));
            if (text.isBlank()) {
                continue;
            }
            int[] parsed = cfgName.endsWith(".properties") ? parsePropertiesPorts(text) : parseYamlPorts(text, true);
            if (port == 0 && parsed[0] > 0) {
                port = parsed[0];
            }
            if (parsed[1] > 0) {
                separateMgmtPort = true;
            }
        }
        if (port == 0 && !springBoot && Files.isDirectory(resDir)) {
            int[] custom = inspectCustomResourcePorts(realRoot, resDir);
            port = custom[0];
            managePort = custom[1];
        }
        if (port == 0) {
            port = 8080;
        }
        String healthPath = detectJavaHealthPath(realRoot, dir, rawPom, springBoot, separateMgmtPort, managePort);
        return new JavaServiceConfig(port, separateMgmtPort, managePort, healthPath);
    }

    static String resolveJavaReadyUrl(String portEnv, JavaServiceConfig cfg, boolean springBoot) {
        if (!springBoot && cfg.managePort() > 0) {
            return cfg.healthPath() == null || cfg.healthPath().isBlank() ? ""
                : "http://127.0.0.1:" + cfg.managePort() + cfg.healthPath();
        }
        String path = cfg.healthPath() == null || cfg.healthPath().isBlank() ? "/" : cfg.healthPath();
        return "http://127.0.0.1:${" + portEnv + "}" + path;
    }

    private static int[] parsePropertiesPorts(String text) {
        return new int[] {ServiceRecipeSupport.firstPort(PROP_SERVER_PORT, text),
            ServiceRecipeSupport.firstPort(PROP_MGMT_PORT, text)};
    }

    private static int[] parseYamlPorts(String text, boolean springMode) {
        int serverPort = 0;
        int mgmtPort = 0;
        String topSection = "";
        boolean inMgmtServer = false;
        for (String line : text.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int flatServer = ServiceRecipeSupport.firstPort(YAML_FLAT_SERVER_PORT, line);
            if (flatServer > 0 && serverPort == 0) {
                serverPort = flatServer;
                continue;
            }
            int flatMgmt = ServiceRecipeSupport.firstPort(YAML_FLAT_MGMT_PORT, line);
            if (flatMgmt > 0 && mgmtPort == 0) {
                mgmtPort = flatMgmt;
                continue;
            }
            int indent = leadingSpaces(line);
            if (indent == 0 && trimmed.endsWith(":")) {
                topSection = trimmed.substring(0, trimmed.length() - 1).toLowerCase(Locale.ROOT);
                inMgmtServer = false;
                continue;
            }
            if ("management".equals(topSection) && indent <= 2 && trimmed.endsWith(":")) {
                inMgmtServer = "server:".equalsIgnoreCase(trimmed);
                continue;
            }
            int matchedPort = ServiceRecipeSupport.firstPort(YAML_PORT_VALUE, line);
            if (matchedPort > 0) {
                if (inMgmtServer) {
                    mgmtPort = matchedPort;
                } else if (!springMode || "server".equals(topSection)) {
                    serverPort = serverPort == 0 ? matchedPort : serverPort;
                }
            }
            if (!springMode && mgmtPort == 0) {
                mgmtPort = ServiceRecipeSupport.firstPort(YAML_MANAGE_PORT, line);
            }
        }
        return new int[] {serverPort, mgmtPort};
    }

    private static int[] inspectCustomResourcePorts(Path realRoot, Path resDir) {
        try (Stream<Path> files = Files.list(resDir)) {
            List<Path> candidates = files.filter(Files::isRegularFile).sorted().toList();
            for (Path file : candidates) {
                String fn = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (fn.startsWith("logback") || fn.startsWith("log4j")
                    || (!fn.endsWith(".yml") && !fn.endsWith(".yaml") && !fn.endsWith(".properties"))) {
                    continue;
                }
                String text = ServiceRecipeSupport.readBounded(realRoot, file);
                int[] parsed = fn.endsWith(".properties") ? parsePropertiesPorts(text) : parseYamlPorts(text, false);
                if (parsed[0] > 0) {
                    return parsed;
                }
            }
        } catch (IOException e) {
            LOG.debug("扫描自定义资源端口配置失败 ({}): {}", resDir, e.getMessage());
        }
        return new int[] {0, 0};
    }

    private static String detectJavaHealthPath(Path realRoot, Path dir, String rawPom, boolean springBoot,
        boolean separateMgmtPort, int managePort) {
        if (springBoot) {
            String runtimePom = stripTestDependencies(stripXmlComments(rawPom));
            if (runtimePom.toLowerCase(Locale.ROOT).contains("spring-boot-starter-actuator") && !separateMgmtPort) {
                return "/actuator/health";
            }
        }
        String found = scanJavaMainFiles(realRoot, dir, null);
        if (found == null) {
            found = scanResourceManageHealth(realRoot, dir.resolve("src/main/resources"));
        }
        if (found != null) {
            return found;
        }
        return !springBoot && managePort > 0 ? "" : "/";
    }

    private static String scanResourceManageHealth(Path realRoot, Path resDir) {
        if (!Files.isDirectory(resDir)) {
            return null;
        }
        try (Stream<Path> files = Files.list(resDir)) {
            List<Path> candidates = files.filter(Files::isRegularFile).sorted().toList();
            for (Path file : candidates) {
                String fn = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!fn.endsWith(".yml") && !fn.endsWith(".yaml") && !fn.endsWith(".properties")) {
                    continue;
                }
                if (MANAGE_HEALTH_LITERAL.matcher(ServiceRecipeSupport.readBounded(realRoot, file)).find()) {
                    return "/_manage/health";
                }
            }
        } catch (IOException e) {
            LOG.debug("扫描资源文件健康检查路径失败 ({}): {}", resDir, e.getMessage());
        }
        return null;
    }

    private static String scanJavaMainFiles(Path realRoot, Path dir, String literalNeedle) {
        Path srcMain = dir.resolve("src/main/java");
        if (!Files.isDirectory(srcMain)) {
            return null;
        }
        try (Stream<Path> walk = Files.walk(srcMain, 8)) {
            List<Path> files =
                walk.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().endsWith(".java"))
                    .sorted(Comparator.comparingInt(MavenServiceDetector::javaFileScanPriority))
                    .limit(MAX_JAVA_SCAN_FILES).toList();
            for (Path file : files) {
                String code = ServiceRecipeSupport.readBounded(realRoot, file);
                if (literalNeedle != null) {
                    if (code.contains(literalNeedle)) {
                        return literalNeedle;
                    }
                } else {
                    Matcher m = HEALTH_ROUTE_MAPPING.matcher(code);
                    if (m.find()) {
                        return m.group(1);
                    }
                    if (MANAGE_HEALTH_LITERAL.matcher(code).find()) {
                        return "/_manage/health";
                    }
                }
            }
        } catch (IOException e) {
            LOG.debug("扫描 Java 主源码失败 ({}): {}", srcMain, e.getMessage());
        }
        return null;
    }

    private static int javaFileScanPriority(Path file) {
        String name = file.getFileName().toString();
        if (name.endsWith("Application.java") || name.endsWith("Bootstrap.java") || name.contains("Health")) {
            return 0;
        }
        return name.endsWith("Controller.java") || name.endsWith("Server.java") ? 1 : 2;
    }

    private static String findBuiltExecutableJar(Path realRoot, Path modDir, String finalName, String artifactId) {
        Path targetDir = modDir.resolve("target");
        if (Files.isSymbolicLink(targetDir) || !Files.isDirectory(targetDir)) {
            return "";
        }
        if (!finalName.isBlank() && !finalName.contains("${")) {
            Path preferred = targetDir.resolve(finalName + ".jar");
            if (isSafeRegularJar(realRoot, preferred)) {
                return finalName + ".jar";
            }
            Path shaded = targetDir.resolve(finalName + "-shaded.jar");
            if (isSafeRegularJar(realRoot, shaded)) {
                return finalName + "-shaded.jar";
            }
            // pom.xml 已显式声明固定 finalName，对应 jar 尚未生成时绝不回退到历史残留的旧 SNAPSHOT jar。
            return "";
        }
        try (Stream<Path> list = Files.list(targetDir)) {
            List<String> jars = list.filter(p -> isSafeRegularJar(realRoot, p)).map(p -> p.getFileName().toString())
                .filter(n -> n.endsWith(".jar") && !n.startsWith("original-") && !n.endsWith("-sources.jar")
                    && !n.endsWith("-javadoc.jar") && !n.endsWith("-tests.jar") && !n.endsWith("-plain.jar"))
                .sorted().toList();
            for (String jar : jars) {
                if ("app.jar".equals(jar) || (!artifactId.isBlank() && jar.startsWith(artifactId + "-"))) {
                    return jar;
                }
            }
            return jars.isEmpty() ? "" : jars.getFirst();
        } catch (IOException e) {
            LOG.debug("扫描模块 target JAR 失败 ({}): {}", targetDir, e.getMessage());
            return "";
        }
    }

    private static boolean isSafeRegularJar(Path realRoot, Path file) {
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
            return false;
        }
        try {
            return file.toRealPath().startsWith(realRoot);
        } catch (IOException e) {
            LOG.debug("校验 JAR 路径失败 ({}): {}", file, e.getMessage());
            return false;
        }
    }

    private static boolean isAggregatorModule(String pom) {
        return pom.toLowerCase(Locale.ROOT).contains("<packaging>pom</packaging>");
    }

    private static boolean hasExecutableMainClass(String pom) {
        return pom.contains("<mainClass>") && EXEC_JAR_PLUGIN.matcher(pom).find();
    }

    private static String extractModuleArtifactId(String pom) {
        return firstGroup(XML_ARTIFACT_ID, XML_STRIP_SECTIONS.matcher(pom).replaceAll(""));
    }

    private static String resolveRootMavenBin(Path realRoot, boolean windows) {
        if (windows && Files.isRegularFile(realRoot.resolve("mvnw.cmd"))) {
            return "mvnw.cmd";
        }
        if (!windows && Files.isRegularFile(realRoot.resolve("mvnw"))) {
            return "./mvnw";
        }
        return windows ? "mvn.cmd" : "mvn";
    }

    private static Path resolveSafeChildDir(Path realRoot, Path parentDir, String rel) {
        try {
            Path candidate = parentDir.resolve(rel).normalize();
            if (Files.isSymbolicLink(candidate) || !Files.isDirectory(candidate)) {
                return null;
            }
            Path real = candidate.toRealPath();
            return real.startsWith(realRoot) ? real : null;
        } catch (IOException | InvalidPathException e) {
            LOG.debug("跳过不可访问 Maven 子模块 ({}): {}", rel, e.getMessage());
            return null;
        }
    }

    private static int classifyStartupTier(String name, String relWorkdir) {
        int slash = relWorkdir.lastIndexOf('/');
        String leaf = slash >= 0 ? relWorkdir.substring(slash + 1) : relWorkdir;
        String lower = (name + " " + leaf).toLowerCase(Locale.ROOT);
        if (lower.contains("nameserver") || lower.contains("registry") || lower.contains("eureka")
            || lower.contains("discovery") || lower.contains("config-server") || lower.contains("configserver")) {
            return 1;
        }
        if (lower.contains("gateway") || lower.contains("edge") || lower.contains("proxy") || lower.contains("router")
            || lower.contains("ingress")) {
            return 2;
        }
        if (lower.contains("admin") || lower.contains("console") || lower.contains("dashboard")
            || lower.contains("monitor") || lower.contains("portal")) {
            return 4;
        }
        return 3;
    }

    private static String startupRoleLabel(int tier) {
        return switch (tier) {
            case 1 -> "registry/nameserver";
            case 2 -> "gateway";
            case 4 -> "admin";
            default -> "";
        };
    }

    private static String stripXmlComments(String xml) {
        return xml == null || xml.isBlank() ? "" : XML_COMMENT.matcher(xml).replaceAll("");
    }

    /** 线性剔除 {@code <scope>test</scope>} 依赖块（O(n) 时间、O(1) 栈深），避免长依赖块触发正则栈溢出。 */
    static String stripTestDependencies(String xml) {
        if (xml == null || xml.isEmpty()) {
            return "";
        }
        String lower = xml.toLowerCase(Locale.ROOT);
        int openLen = "<dependency".length();
        int closeLen = "</dependency>".length();
        StringBuilder out = new StringBuilder(xml.length());
        int cursor = 0;
        while (cursor < xml.length()) {
            int start = lower.indexOf("<dependency", cursor);
            if (start < 0) {
                out.append(xml, cursor, xml.length());
                break;
            }
            int nextIdx = start + openLen;
            if (nextIdx < xml.length()) {
                char next = lower.charAt(nextIdx);
                if (next != '>' && !Character.isWhitespace(next)) {
                    out.append(xml, cursor, nextIdx);
                    cursor = nextIdx;
                    continue;
                }
            }
            int end = lower.indexOf("</dependency>", nextIdx);
            if (end < 0) {
                out.append(xml, cursor, xml.length());
                break;
            }
            int blockEnd = end + closeLen;
            out.append(xml, cursor, start);
            String block = xml.substring(start, blockEnd);
            if (!XML_TEST_SCOPE.matcher(block).find()) {
                out.append(block);
            }
            cursor = blockEnd;
        }
        return out.toString();
    }

    private static String firstGroup(Pattern pattern, String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1).strip() : "";
    }

    private static int leadingSpaces(String line) {
        int count = 0;
        while (count < line.length() && line.charAt(count) == ' ') {
            count++;
        }
        return count;
    }
}
