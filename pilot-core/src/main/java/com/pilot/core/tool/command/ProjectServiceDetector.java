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

    // 根据子目录名或 manifest 包名推导干净的服务名（根目录服务优先用包名，子目录服务直接用相对路径）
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

    // 拼出带端口环境变量占位符的本机健康检查地址
    static String loopbackReadyUrl(String portEnv) {
        return "http://127.0.0.1:${" + portEnv + "}/";
    }

    static String nonBlankOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    static String str(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    // 校验目标路径的真实位置仍落在工作区根目录内，防止符号链接跳出工作区
    static boolean isWithinRoot(Path realRoot, Path candidate) {
        Path real = toRealPathSafe(candidate);
        return real != null && real.startsWith(realRoot);
    }

    // 确认候选文件是工作区内的普通文件
    static boolean isSafeRegularFile(Path realRoot, Path candidate) {
        return candidate != null && Files.isRegularFile(candidate) && isWithinRoot(realRoot, candidate);
    }

    // 安全读取体积受限的配置文件（超过 512 KiB 或读取失败直接返回空串）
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

    // 收集需要扫描的目录列表：根目录排第一，再向下最多扫 2 层子目录
    private static List<Path> collectScanDirectories(Path realRoot) {
        List<Path> ordered = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        seen.add(realRoot);
        ordered.add(realRoot);
        collectSubdirs(realRoot, realRoot, 0, seen, ordered);
        return ordered;
    }

    // 递归收集工作区内的安全子目录，常见服务目录优先排前面，同时守住深度与目录总数上限
    private static void collectSubdirs(Path realRoot, Path current, int depth, Set<Path> seen, List<Path> out) {
        if (depth >= MAX_SCAN_DEPTH || out.size() >= MAX_SCANNED_DIRS) {
            return;
        }

        // 先按常见目录名（frontend/backend/api 等）优先排序，确保大仓里优先扫到核心服务目录
        List<Path> children = listSafeChildDirs(realRoot, current);
        children.sort(Comparator.comparingInt(ProjectServiceDetector::dirPriority)
            .thenComparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)));

        // 按真实路径去重后递归下一层，防止超上限把大仓拖慢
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

    // 列出直接子目录，跳过符号链接、隐藏目录和 node_modules/target 等构建依赖目录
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

    // 计算子目录扫描优先级：命中常见服务目录名排前面，其余按默认优先级排后面
    private static int dirPriority(Path dir) {
        int idx = COMMON_SERVICE_DIRS.indexOf(dir.getFileName().toString().toLowerCase(Locale.ROOT));
        return idx >= 0 ? idx : COMMON_SERVICE_DIRS.size();
    }

    // 按优先级依次读取运行期记录与项目配置文件里的 services 定义，同名服务后者覆盖前者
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

    // 兼容 services 字段写成数组或按服务名映射的 Map 两种配置写法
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

    // 解析数组形态的 services 列表，缺省名称按序号兜底为 service-1、service-2
    private static void parseConfiguredList(Path realRoot, List<?> list, String source,
        Map<String, DetectedService> out) {
        int idx = 0;
        for (Object item : list) {
            idx++;
            if (item instanceof Map<?, ?> map) putConfigured(realRoot, map, "service-" + idx, source, out);
        }
    }

    // 校验单条自定义服务配置并写入结果表，缺失 command 或 workdir 越界时静默跳过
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

    // 归一化配置里的 workdir，禁止通过 .. 或符号链接指向工作区外部，越界时返回 null
    private static String sanitizeConfiguredWorkdir(Path realRoot, String rawWorkdir) {
        if (rawWorkdir.isBlank() || ".".equals(rawWorkdir)) {
            return ".";
        }
        try {
            // 先做词法归一化拦住明显的 ../ 越界，目录已存在时再解析真实路径防符号链接逃逸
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

    // 给重名的探测结果追加 -2 / -3 后缀去重，同时控制总长度不超过 64 字符
    private static List<DetectedService> deduplicateNames(List<DetectedService> raw) {
        List<DetectedService> out = new ArrayList<>(raw.size());
        Set<String> used = new LinkedHashSet<>();

        // 逐个清洗并检查重名，撞名时截断前缀腾出 "-序号" 空间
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

    // 清洗服务名中的非法字符并裁剪首尾横线，保证结果符合服务名格式且不超过 64 字符
    private static String sanitizeServiceName(String raw, String fallback) {
        String cleaned = raw == null ? "" : NON_NAME_CHARS.matcher(raw.strip()).replaceAll("-");
        cleaned = cleaned.replaceAll("^[^A-Za-z0-9]+", "").replaceAll("-+$", "");
        if (cleaned.isEmpty()) {
            cleaned = fallback;
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    // 解析合法端口号（1~65535），兼容 JSON 数字和字符串两种写法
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
