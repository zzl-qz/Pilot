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

import com.pilot.core.tool.command.ProjectServiceDetector.DetectedService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 多模块 Maven Reactor 与 Spring Boot / 可执行 JAR 服务探测器：
 * 递归扫描根 {@code pom.xml} 的 {@code <modules>}（最多 2 层），识别可运行的服务模块，
 * 提取构建命令/已构建 JAR 与依赖启动顺序（registry/nameserver -> gateway -> admin）
 */
@Slf4j
final class MavenServiceDetector {

    private static final int MAX_MAVEN_DEPTH = 2; // 根 pom.xml 递归扫描子模块的最大层数
    private static final String SPRING_PORT_ENV = "SERVER_PORT"; // Spring Boot 默认端口环境变量
    private static final String SPRING_READY_LOG = "(?i)Started\\s+\\S+\\s+in\\s+[0-9.]+\\s+seconds"; // Spring Boot 启动完成日志模式
    private static final String EXEC_JAR_READY_LOG = "(?i)started|listening|running|ready"; // 普通可执行 JAR 启动日志模式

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

    @Getter
    static class JavaServiceConfig {
        private final int port; // 服务主端口
        private final boolean separateMgmtPort; // Spring Boot 是否启用独立管理端口
        private final int managePort; // 非 Spring Boot 服务的独立管理端口
        private final String healthPath; // 探测到的健康检查路径

        JavaServiceConfig(int port, boolean separateMgmtPort, int managePort, String healthPath) {
            this.port = port;
            this.separateMgmtPort = separateMgmtPort;
            this.managePort = managePort;
            this.healthPath = healthPath;
        }
    }

    @Getter
    private static class MavenCandidate {
        private final String name; // 模块服务名
        private final String kind; // 服务类型标识
        private final String workdir; // 相对工作目录
        private final String command; // 推荐启动命令
        private final int port; // 默认端口
        private final String portEnv; // 端口环境变量名
        private final String readyUrl; // 就绪探活 URL
        private final String readyPattern; // 就绪日志正则
        private final String baseSource; // 基础探测来源描述
        private final int tier; // 启动角色层级（1=registry, 2=gateway, 3=service, 4=admin）
        private final String roleLabel; // 角色展示标签
        private final int orderIndex; // POM 声明原始顺序索引

        private MavenCandidate(String name, String kind, String workdir, String command, int port, String portEnv,
            String readyUrl, String readyPattern, String baseSource, int tier, String roleLabel, int orderIndex) {
            this.name = name;
            this.kind = kind;
            this.workdir = workdir;
            this.command = command;
            this.port = port;
            this.portEnv = portEnv;
            this.readyUrl = readyUrl;
            this.readyPattern = readyPattern;
            this.baseSource = baseSource;
            this.tier = tier;
            this.roleLabel = roleLabel;
            this.orderIndex = orderIndex;
        }
    }

    private MavenServiceDetector() {
    }

    /** 探测根 pom.xml 声明的多模块 Maven Reactor 下所有可运行服务，并按可识别依赖角色排序 */
    static List<DetectedService> detectReactorServices(Path realRoot, boolean windows, Set<String> coveredWorkdirs,
        Set<Path> claimedDirs) {
        // 先检查根 pom.xml 是否真的声明了 <modules>，再最多递归两层收齐子模块目录
        String rootPom = stripXmlComments(ServiceRecipeSupport.readBounded(realRoot, realRoot.resolve("pom.xml")));
        if (rootPom.isBlank() || !rootPom.toLowerCase(Locale.ROOT).contains("<modules>")) {
            return List.of();
        }
        List<Path> moduleDirs = new ArrayList<>();
        collectMavenModules(realRoot, realRoot, rootPom, 0, new LinkedHashSet<>(), moduleDirs);
        if (moduleDirs.isEmpty()) {
            return List.of();
        }

        // 逐个检查子模块：已被配方覆盖或自带独立 mvnw 且无 <parent> 的独立子项目让给常规探测，其余归入聚合探测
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

    /**
     * 判定 Maven/Spring 模块是否真正可运行（排除 BOM、starter 库、纯 test 依赖）
     */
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
        return MavenServiceConfigInspector.scanJavaMainFiles(realRoot, dir, "@SpringBootApplication") != null;
    }

    static JavaServiceConfig inspectJavaServiceConfig(Path realRoot, Path dir, String rawPom, boolean springBoot) {
        return MavenServiceConfigInspector.inspectJavaServiceConfig(realRoot, dir, rawPom, springBoot);
    }

    static String resolveJavaReadyUrl(String portEnv, JavaServiceConfig cfg, boolean springBoot) {
        return MavenServiceConfigInspector.resolveJavaReadyUrl(portEnv, cfg, springBoot);
    }

    static String stripXmlComments(String xml) {
        return xml == null || xml.isBlank() ? "" : XML_COMMENT.matcher(xml).replaceAll("");
    }

    /** 线性剔除 <scope>test</scope> 依赖块（O(n) 不回溯），避免长 pom.xml 触发正则栈溢出 */
    static String stripTestDependencies(String xml) {
        if (xml == null || xml.isEmpty()) {
            return "";
        }
        String lower = xml.toLowerCase(Locale.ROOT);
        int openLen = "<dependency".length();
        int closeLen = "</dependency>".length();
        StringBuilder out = new StringBuilder(xml.length());
        int cursor = 0;
        while (cursor < xml.length()) { // 按游标扫每个 <dependency>...</dependency>，只保留非 test 作用域的块
            int start = lower.indexOf("<dependency", cursor);
            if (start < 0) {
                out.append(xml, cursor, xml.length());
                break;
            }
            // 排除 <dependencyManagement> 这类前缀相同的标签
            int nextIdx = start + openLen;
            char next = nextIdx < xml.length() ? lower.charAt(nextIdx) : '>';
            if (next != '>' && !Character.isWhitespace(next)) {
                out.append(xml, cursor, nextIdx);
                cursor = nextIdx;
                continue;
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

    // 递归解析 pom.xml 里的 <module> 列表（最多两层），跳过含 .. 或越出工作区的目录
    private static void collectMavenModules(Path realRoot, Path parentDir, String pom, int depth, Set<Path> seen,
        List<Path> out) {
        if (depth >= MAX_MAVEN_DEPTH) {
            return;
        }
        // 一个子模块还可能有自己的模块清单，继续从它的 pom.xml 往下找。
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

    // 分析单个 Maven 模块是不是可运行服务，并组装启动命令（优先已有 jar，其次 spring-boot:run）和端口/探活信息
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

        // 读取模块名、端口配置和已打好的可执行 jar，决定推荐直接 java -jar 还是 mvn spring-boot:run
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
                MavenServiceConfigInspector.MAX_JAVA_SCAN_FILES);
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

        // 组装探活配置、来源备注以及依赖角色层级（用于给多服务排推荐启动顺序）
        String portEnv = springBoot ? SPRING_PORT_ENV : ServiceReadinessProbe.DEFAULT_PORT_ENV;
        String readyUrl = resolveJavaReadyUrl(portEnv, cfg, springBoot);
        String readyPattern = springBoot ? SPRING_READY_LOG : EXEC_JAR_READY_LOG;
        String kind = springBoot ? "java-spring-boot" : "java-maven-app";
        String mgmtNote = cfg.getManagePort() > 0 ? "; managePort=" + cfg.getManagePort() : "";
        String privilegedPortNote = cfg.getPort() > 0 && cfg.getPort() < 1024 ? "; 低端口(<1024)本机直启可改用高位端口" : "";
        String source = relWorkdir + "/pom.xml (maven multi-module, " + kind + "; " + buildHint + mgmtNote
            + privilegedPortNote + ")";
        int tier = classifyStartupTier(name, relWorkdir);
        return new MavenCandidate(name, kind, ".", command, cfg.getPort(), portEnv, readyUrl, readyPattern, source,
            tier, startupRoleLabel(tier), index);
    }

    // 按启动角色层级排序（注册中心 -> 网关 -> 业务服务 -> 后台管理），存在明确分层时在备注里标出启动序号
    private static List<DetectedService> finalizeCandidates(List<MavenCandidate> list) {
        if (list.isEmpty()) {
            return List.of();
        }
        // 至少出现两种已知角色时，把 "#1 registry/nameserver" 这类启动顺序写进 source 提示调用方
        list.sort(Comparator.comparingInt(MavenCandidate::getTier).thenComparingInt(MavenCandidate::getOrderIndex));
        long distinctKnownTiers = list.stream().map(MavenCandidate::getTier).filter(t -> t != 3).distinct().count();
        boolean annotateOrder = list.size() >= 2 && distinctKnownTiers >= 2;
        List<DetectedService> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            MavenCandidate c = list.get(i);
            String source = c.getBaseSource();
            if (annotateOrder) {
                String role = c.getRoleLabel().isEmpty() ? "" : " " + c.getRoleLabel();
                source = source.substring(0, source.length() - 1) + "; 启动顺序: #" + (i + 1) + role + ")";
            }
            out.add(new DetectedService(c.getName(), c.getKind(), c.getWorkdir(), c.getCommand(), c.getPort(),
                c.getPortEnv(), c.getReadyUrl(), c.getReadyPattern(), source));
        }
        return out;
    }

    // 在模块 target 目录下找可执行 jar（过滤 sources/javadoc/tests/plain/original，尊重显式 finalName）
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
            // pom.xml 已显式声明固定 finalName，对应 jar 尚未生成时绝不回退到历史残留的旧 SNAPSHOT jar
            return "";
        }
        List<String> jars;
        try (Stream<Path> list = Files.list(targetDir)) {
            jars = list.filter(p -> isSafeRegularJar(realRoot, p)).map(p -> p.getFileName().toString())
                .filter(n -> n.endsWith(".jar") && !n.startsWith("original-") && !n.endsWith("-sources.jar")
                    && !n.endsWith("-javadoc.jar") && !n.endsWith("-tests.jar") && !n.endsWith("-plain.jar"))
                .sorted().toList();
        } catch (IOException e) {
            log.debug("扫描模块 target JAR 失败 ({}): {}", targetDir, e.getMessage());
            return "";
        }
        for (String jar : jars) {
            if ("app.jar".equals(jar) || (!artifactId.isBlank() && jar.startsWith(artifactId + "-"))) return jar;
        }
        return jars.isEmpty() ? "" : jars.getFirst();
    }

    // 校验文件是工作区内的普通 jar（拒绝符号链接防越界）
    private static boolean isSafeRegularJar(Path realRoot, Path file) {
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
            return false;
        }
        try {
            return file.toRealPath().startsWith(realRoot);
        } catch (IOException e) {
            log.debug("校验 JAR 路径失败 ({}): {}", file, e.getMessage());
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

    // 按操作系统优先挑根目录自带的 mvnw / mvnw.cmd，没有再回退全局 mvn
    private static String resolveRootMavenBin(Path realRoot, boolean windows) {
        if (windows && Files.isRegularFile(realRoot.resolve("mvnw.cmd"))) {
            return "mvnw.cmd";
        }
        if (!windows && Files.isRegularFile(realRoot.resolve("mvnw"))) {
            return "./mvnw";
        }
        return windows ? "mvn.cmd" : "mvn";
    }

    // 解析并校验子模块目录不是软链且真实路径仍在工作区内
    private static Path resolveSafeChildDir(Path realRoot, Path parentDir, String rel) {
        try {
            Path candidate = parentDir.resolve(rel).normalize();
            if (Files.isSymbolicLink(candidate) || !Files.isDirectory(candidate)) {
                return null;
            }
            Path real = candidate.toRealPath();
            return real.startsWith(realRoot) ? real : null;
        } catch (IOException | InvalidPathException e) {
            log.debug("跳过不可访问 Maven 子模块 ({}): {}", rel, e.getMessage());
            return null;
        }
    }

    // 按模块名/目录名关键字粗分启动顺序：1=注册/配置中心、2=网关、3=普通业务服务、4=控制台/监控
    private static int classifyStartupTier(String name, String relWorkdir) {
        // 项目名和目录名有时不一样，两边都看，避免漏掉可启动的模块。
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

    // 把角色层级转成展示用标签
    private static String startupRoleLabel(int tier) {
        return switch (tier) {
            case 1 -> "registry/nameserver";
            case 2 -> "gateway";
            case 4 -> "admin";
            default -> "";
        };
    }

    private static String firstGroup(Pattern pattern, String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1).strip() : "";
    }
}
