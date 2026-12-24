package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台陌生项目服务自动探测器：按「自定义配置优先、受限目录扫描、主流技术栈启发式识别」顺序
 * 自动识别工作区内可启动的本地开发/测试服务，输出可直接传给 {@code manage_service(action="start")} 的结构化建议
 */
@Slf4j
public final class ProjectServiceDetector {

    private static final int MAX_SCAN_DEPTH = 2; // 最多向下扫描的子目录层数
    private static final int MAX_SCANNED_DIRS = 64; // 单次探测最多扫描的目录总数
    private static final long MAX_MANIFEST_BYTES = 512L * 1024L; // 配置文件最大读取字节上限
    private static final String DEFAULT_PORT_ENV = "PORT"; // 默认端口环境变量名

    private static final List<String> COMMON_SERVICE_DIRS =
        List.of("frontend", "web", "client", "app", "backend", "server", "api", "service"); // 优先扫描的常见服务子目录名
    private static final Set<String> IGNORED_DIRS =
        Set.of("node_modules", ".git", "target", "dist", "build", ".venv", "venv", "__pycache__", ".idea", ".gradle",
            ".next", ".nuxt", ".output", ".cache", "out", "coverage", ".pilot", "vendor"); // 扫描时忽略的构建/依赖目录
    private static final Pattern NON_NAME_CHARS = Pattern.compile("[^A-Za-z0-9._-]+"); // 服务名非法字符替换模式

    public record DetectedService(String name, String kind, String workdir, String command, int defaultPort,
        String portEnv, String readyUrl, String readyPattern, String source) {
    }

    private ProjectServiceDetector() {
    }

    /**
     * 探测工作区根目录及常见子目录（最多 2 层）中可启动的服务
     */
    public static List<DetectedService> detect(Path workspace) {
        return detect(workspace, HostOs.isWindows());
    }

    /**
     * 支持显式指定 Windows / Unix 形态的重载，便于跨平台单测覆盖全部分支
     */
    public static List<DetectedService> detect(Path workspace, boolean windows) {
        Path realRoot = workspace != null && Files.isDirectory(workspace) ? toRealPathSafe(workspace) : null;
        if (realRoot == null) {
            return List.of();
        }

        // 1. 优先加载运行期记录与项目显式配置，记录已覆盖目录避免重复自动探测
        List<DetectedService> configured = readConfiguredServices(realRoot);
        Set<String> coveredWorkdirs = new LinkedHashSet<>();
        configured.forEach(svc -> coveredWorkdirs.add(svc.workdir()));
        List<DetectedService> raw = new ArrayList<>(configured);

        // 2. 扫描多模块 Maven Reactor 服务，再对未覆盖目录执行多技术栈启发式识别
        Set<Path> claimedMavenDirs = new LinkedHashSet<>();
        raw.addAll(MavenServiceDetector.detectReactorServices(realRoot, windows, coveredWorkdirs, claimedMavenDirs));
        for (Path dir : collectScanDirectories(realRoot)) {
            String relWorkdir = toRelativeWorkdir(realRoot, dir);
            if (!coveredWorkdirs.contains(relWorkdir)) {
                ProjectServiceStackDetectors.detectDirectory(realRoot, dir, relWorkdir, windows,
                    claimedMavenDirs.contains(dir), raw);
            }
        }
        return deduplicateNames(raw);
    }

    static String deriveServiceName(String workdir, String manifestName, String fallback) {
        if (!".".equals(workdir)) {
            return sanitizeServiceName(workdir.replace('/', '-'), fallback);
        }
        if (manifestName != null && !manifestName.isBlank()) {
            int slash = manifestName.lastIndexOf('/');
            return sanitizeServiceName(slash >= 0 ? manifestName.substring(slash + 1) : manifestName, fallback);
        }
        return sanitizeServiceName(fallback, "service");
    }

    static String loopbackReadyUrl(String portEnv) {
        return "http://127.0.0.1:${" + portEnv + "}/";
    }

    static String nonBlankOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    static String str(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    static boolean isWithinRoot(Path realRoot, Path candidate) {
        Path real = toRealPathSafe(candidate);
        return real != null && real.startsWith(realRoot);
    }

    static boolean isSafeRegularFile(Path realRoot, Path candidate) {
        return candidate != null && Files.isRegularFile(candidate) && isWithinRoot(realRoot, candidate);
    }

    static String readBoundedFile(Path realRoot, Path candidate) {
        if (!isSafeRegularFile(realRoot, candidate)) {
            return "";
        }
        try {
            return Files.size(candidate) > MAX_MANIFEST_BYTES ? ""
                : Files.readString(candidate, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("读取配置文件失败 ({}): {}", candidate, e.getMessage());
            return "";
        }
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
            log.debug("扫描服务子目录失败 ({}): {}", dir, e.getMessage());
        }
        return dirs;
    }

    private static int dirPriority(Path dir) {
        int idx = COMMON_SERVICE_DIRS.indexOf(dir.getFileName().toString().toLowerCase(Locale.ROOT));
        return idx >= 0 ? idx : COMMON_SERVICE_DIRS.size();
    }

    @SuppressWarnings("unchecked")
    private static List<DetectedService> readConfiguredServices(Path realRoot) {
        Map<String, DetectedService> merged = new LinkedHashMap<>();
        // 旧项目记录只读兼容；本机新记录覆盖旧记录，显式项目配置仍然优先
        for (String rel : List.of(ServiceRecipeSupport.RUNTIME_SERVICES_REL, RuntimeServiceRecipeStore.SOURCE,
            ".pilot/settings.json", ".pilot/settings.local.json")) {
            String raw = RuntimeServiceRecipeStore.SOURCE.equals(rel) ? RuntimeServiceRecipeStore.read(realRoot)
                : readBoundedFile(realRoot, realRoot.resolve(rel));
            if (raw.isBlank()) {
                continue;
            }
            try {
                Map<String, Object> root = Jsons.mapper().readValue(raw, Map.class);
                parseConfiguredEntries(realRoot, root == null ? null : root.get("services"), rel, merged);
            } catch (RuntimeException e) {
                log.debug("解析 {} 的 services 配置失败: {}", rel, e.getMessage());
            }
        }
        return List.copyOf(merged.values());
    }

    private static void parseConfiguredEntries(Path realRoot, Object servicesObj, String source,
        Map<String, DetectedService> out) {
        if (servicesObj instanceof List<?> list) {
            parseConfiguredList(realRoot, list, source, out);
            return;
        }
        if (!(servicesObj instanceof Map<?, ?> map)) return;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() == null || !(entry.getValue() instanceof Map<?, ?> cfg)) continue;
            putConfigured(realRoot, cfg, String.valueOf(entry.getKey()), source, out);
        }
    }

    private static void parseConfiguredList(Path realRoot, List<?> list, String source,
        Map<String, DetectedService> out) {
        int idx = 0;
        for (Object item : list) {
            idx++;
            if (item instanceof Map<?, ?> map) putConfigured(realRoot, map, "service-" + idx, source, out);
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

    private static String sanitizeServiceName(String raw, String fallback) {
        String cleaned = raw == null ? "" : NON_NAME_CHARS.matcher(raw.strip()).replaceAll("-");
        cleaned = cleaned.replaceAll("^[^A-Za-z0-9]+", "").replaceAll("-+$", "");
        if (cleaned.isEmpty()) {
            cleaned = fallback;
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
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

    private static String toRelativeWorkdir(Path realRoot, Path dir) {
        String rel = realRoot.relativize(dir).toString().replace('\\', '/');
        return rel.isEmpty() ? "." : rel;
    }

    private static Path toRealPathSafe(Path path) {
        try {
            return path.toAbsolutePath().normalize().toRealPath();
        } catch (IOException e) {
            return null;
        }
    }
}
