package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.tool.command.MavenServiceDetector.JavaServiceConfig;

import lombok.extern.slf4j.Slf4j;

/**
 * Java/Spring Boot 服务配置与健康检查路径分析器：负责解析 application/自定义资源文件中的服务端口与管理端口，
 * 以及扫描主源码与资源文件中的健康检查路由
 */
@Slf4j
final class MavenServiceConfigInspector {

    static final int MAX_JAVA_SCAN_FILES = 32; // 单模块最多扫描的 Java 主源文件数

    private static final List<String> SPRING_CONFIG_FILES = List.of("application.properties", "application.yml",
        "application.yaml", "application-dev.yml", "application-dev.yaml", "application-dev.properties",
        "application-local.yml", "application-local.yaml", "application-local.properties"); // Spring Boot 常见配置文件列表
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

    private MavenServiceConfigInspector() {
    }

    /**
     * 解析 Spring Boot 或可执行 Java 模块的端口、独立管理口与健康检查路径
     */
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
        if (!springBoot && cfg.getManagePort() > 0) {
            return cfg.getHealthPath() == null || cfg.getHealthPath().isBlank() ? ""
                : "http://127.0.0.1:" + cfg.getManagePort() + cfg.getHealthPath();
        }
        String path = cfg.getHealthPath() == null || cfg.getHealthPath().isBlank() ? "/" : cfg.getHealthPath();
        return "http://127.0.0.1:${" + portEnv + "}" + path;
    }

    static String scanJavaMainFiles(Path realRoot, Path dir, String literalNeedle) {
        Path srcMain = dir.resolve("src/main/java");
        if (!Files.isDirectory(srcMain)) {
            return null;
        }
        try (Stream<Path> walk = Files.walk(srcMain, 8)) {
            List<Path> files =
                walk.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().endsWith(".java"))
                    .sorted(Comparator.comparingInt(MavenServiceConfigInspector::javaFileScanPriority))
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
            log.debug("扫描 Java 主源码失败 ({}): {}", srcMain, e.getMessage());
        }
        return null;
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
            log.debug("扫描自定义资源端口配置失败 ({}): {}", resDir, e.getMessage());
        }
        return new int[] {0, 0};
    }

    private static String detectJavaHealthPath(Path realRoot, Path dir, String rawPom, boolean springBoot,
        boolean separateMgmtPort, int managePort) {
        if (springBoot) {
            String runtimePom = MavenServiceDetector.stripTestDependencies(MavenServiceDetector.stripXmlComments(rawPom));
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
            log.debug("扫描资源文件健康检查路径失败 ({}): {}", resDir, e.getMessage());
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

    private static int leadingSpaces(String line) {
        int count = 0;
        while (count < line.length() && line.charAt(count) == ' ') {
            count++;
        }
        return count;
    }
}
