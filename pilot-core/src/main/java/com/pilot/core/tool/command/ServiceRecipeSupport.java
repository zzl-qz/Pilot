package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.wire.Jsons;

/**
 * 服务探测与运行期配方协作器：负责 Node 脚本匹配、入口/配置端口与环境变量推断、
 * 动态分配端口后的 CLI 参数改写，以及成功启动配方写入 {@code .pilot/runtime-services.json}。
 */
final class ServiceRecipeSupport {
    private static final Logger LOG = LoggerFactory.getLogger(ServiceRecipeSupport.class);

    static final String RUNTIME_SERVICES_REL = ".pilot/runtime-services.json";
    private static final long MAX_INSPECT_BYTES = 64L * 1024L;
    private static final List<String> NODE_EXACT_PRIORITY = List.of("dev", "start", "preview", "serve");
    private static final Set<String> EXCLUDED_SCRIPT_SEGMENTS =
        Set.of("build", "test", "tests", "spec", "lint", "format", "fmt", "check", "typecheck", "types", "clean",
            "dist", "bundle", "compile", "deploy", "publish", "release", "migrate", "seed", "gen", "generate",
            "codegen", "docs", "doc", "e2e", "ci", "prod", "production", "stop", "kill", "coverage", "storybook",
            "prepare", "install", "postinstall", "prebuild", "postbuild", "pretest", "posttest");
    private static final Set<String> NON_SERVER_COMMANDS =
        Set.of("eslint", "prettier", "tsc", "jest", "vitest", "mocha", "playwright", "cypress", "rimraf");
    private static final List<String> COMMON_NODE_ENTRYPOINTS =
        List.of("server.js", "src/server.js", "index.js", "src/index.js", "app.js", "src/app.js", "server.mjs",
            "src/server.mjs", "server.ts", "src/server.ts", "src/main.ts");
    private static final List<String> NODE_CONFIG_FILES = List.of("vite.config.ts", "vite.config.js", "vite.config.mjs",
        "vite.config.cjs", "astro.config.mjs", "astro.config.ts", "astro.config.js", "nuxt.config.ts", "nuxt.config.js",
        "next.config.mjs", "next.config.ts", "next.config.js");
    private static final List<String> DOTENV_FILES = List.of(".env.development", ".env.local", ".env");

    private static final Pattern EXPLICIT_PORT_FLAG = Pattern.compile("(?:--port|-p)(?:=|\\s+)(\\d{2,5})\\b");
    private static final Pattern INLINE_PORT_ENV =
        Pattern.compile("\\b([A-Z][A-Z0-9_]*PORT[A-Z0-9_]*)\\s*=\\s*(\\d{2,5})\\b");
    private static final Pattern SCRIPT_ENTRY_FILE = Pattern.compile(
        "(?:^|[\\s&;])(?:node|nodemon|tsx|ts-node|ts-node-dev|bun(?:\\s+run)?)\\s+(?:-[^\\s]++\\s++)*+['\"]?([A-Za-z0-9_./-]+\\.[cm]?[jt]s)['\"]?");
    private static final Pattern PROCESS_ENV_PORT_FALLBACK = Pattern.compile(
        "(?:Number\\(\\s*|parseInt\\(\\s*)?process\\.env(?:\\.([A-Z][A-Z0-9_]*)|\\[['\"]([A-Z][A-Z0-9_]*)['\"]\\])\\s*(?:,\\s*10\\s*)?\\)?\\s*(?:\\|\\||\\?\\?)\\s*['\"]?(\\d{2,5})['\"]?");
    private static final Pattern PROCESS_ENV_PORT_REF = Pattern
        .compile("process\\.env(?:\\.([A-Z][A-Z0-9_]*PORT[A-Z0-9_]*)|\\[['\"]([A-Z][A-Z0-9_]*PORT[A-Z0-9_]*)['\"]\\])");
    private static final Pattern LISTEN_OR_CONST_PORT =
        Pattern.compile("(?:\\.listen\\(\\s*|\\b(?:DEFAULT_)?PORT\\s*=\\s*|\\bport\\s*:\\s*)(\\d{2,5})\\b");
    private static final Pattern DOTENV_PORT_LINE =
        Pattern.compile("(?m)^\\s*([A-Z][A-Z0-9_]*PORT[A-Z0-9_]*)\\s*=\\s*['\"]?(\\d{2,5})['\"]?\\s*$");
    private static final Pattern SCRIPT_HOST_FLAG = Pattern.compile("(?i)(?:^|\\s)(?:--host(?:=|\\s|$)|-H(?:\\s|$))");
    private static final Pattern SCRIPT_VITE_TOKEN = Pattern.compile("(?i)(?:^|[\\s&;/\\\\])vite(?:$|[\\s\"'])");

    record NodeScriptSelection(String name, String script) {
    }

    record PortHint(int port, String portEnv) {
    }

    private record RankedScript(int rank, String name, String script) {
    }

    private ServiceRecipeSupport() {
    }

    /** 选择最合适的 Node 启动脚本：优先 dev/start/preview/serve，其次 start:dev、dev:ui、serve:api 等变体，排除测试/构建/lint。 */
    static NodeScriptSelection selectNodeScript(Map<?, ?> scripts) {
        if (scripts == null || scripts.isEmpty()) {
            return null;
        }
        for (String exact : NODE_EXACT_PRIORITY) {
            String body = str(scripts.get(exact));
            if (!body.isBlank() && !startsWithNonServerCommand(body)) {
                return new NodeScriptSelection(exact, body);
            }
        }
        List<RankedScript> candidates = new ArrayList<>();
        for (Map.Entry<?, ?> entry : scripts.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            String name = String.valueOf(entry.getKey()).strip();
            String body = str(entry.getValue());
            int rank = rankVariantScript(name, body);
            if (rank >= 0) {
                candidates.add(new RankedScript(rank, name, body));
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        candidates.sort(Comparator.comparingInt(RankedScript::rank).thenComparing(RankedScript::name));
        RankedScript best = candidates.getFirst();
        return new NodeScriptSelection(best.name(), best.script());
    }

    private static int rankVariantScript(String name, String body) {
        if (name.isBlank() || body.isBlank() || startsWithNonServerCommand(body)) {
            return -1;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        String[] parts = lower.split("[:_-]+");
        if (parts.length < 2) {
            return -1;
        }
        String head = parts[0];
        if (!"dev".equals(head) && !"start".equals(head) && !"serve".equals(head) && !"preview".equals(head)) {
            return -1;
        }
        for (int i = 1; i < parts.length; i++) {
            if (EXCLUDED_SCRIPT_SEGMENTS.contains(parts[i])) {
                return -1;
            }
        }
        if ("start".equals(head) && "dev".equals(parts[1])) {
            return 10;
        }
        return switch (head) {
            case "dev" -> 11;
            case "start" -> 12;
            case "serve" -> 13;
            case "preview" -> 14;
            default -> -1;
        };
    }

    private static boolean startsWithNonServerCommand(String body) {
        String[] tokens = body.strip().split("\\s+");
        if (tokens.length == 0) {
            return true;
        }
        String first = CommandPolicy.leaf(tokens[0]).toLowerCase(Locale.ROOT);
        return NON_SERVER_COMMANDS.contains(first);
    }

    /** 从脚本参数、Node 入口源码、框架配置与本地 .env 推断真实默认端口与端口环境变量名。 */
    static PortHint detectNodePortHint(Path realRoot, Path dir, Map<String, Object> manifest, String scriptBody,
        int fallbackPort) {
        int flagPort = firstPort(EXPLICIT_PORT_FLAG, scriptBody);
        if (flagPort > 0) {
            return new PortHint(flagPort, ServiceReadinessProbe.DEFAULT_PORT_ENV);
        }
        PortHint inline = matchEnvAndPort(INLINE_PORT_ENV, scriptBody);
        if (inline != null) {
            return inline;
        }
        for (Path entry : collectNodeInspectFiles(realRoot, dir, manifest, scriptBody)) {
            String code = readBounded(realRoot, entry);
            if (code.isBlank()) {
                continue;
            }
            PortHint fromCode = parseCodePortHint(code);
            if (fromCode != null) {
                return fromCode;
            }
        }
        for (String cfg : NODE_CONFIG_FILES) {
            String content = readBounded(realRoot, dir.resolve(cfg));
            if (content.isBlank()) {
                continue;
            }
            PortHint fromCfg = parseCodePortHint(content);
            if (fromCfg != null) {
                return fromCfg;
            }
        }
        for (String dotenv : DOTENV_FILES) {
            String content = readBounded(realRoot, dir.resolve(dotenv));
            PortHint fromEnv = matchEnvAndPort(DOTENV_PORT_LINE, content);
            if (fromEnv != null) {
                return fromEnv;
            }
        }
        return new PortHint(fallbackPort, ServiceReadinessProbe.DEFAULT_PORT_ENV);
    }

    private static List<Path> collectNodeInspectFiles(Path realRoot, Path dir, Map<String, Object> manifest,
        String scriptBody) {
        Set<Path> candidates = new LinkedHashSet<>();
        Matcher entryMatcher = SCRIPT_ENTRY_FILE.matcher(scriptBody == null ? "" : scriptBody);
        while (entryMatcher.find()) {
            addIfSafe(realRoot, dir, entryMatcher.group(1), candidates);
        }
        if (manifest != null) {
            addIfSafe(realRoot, dir, str(manifest.get("main")), candidates);
        }
        for (String common : COMMON_NODE_ENTRYPOINTS) {
            addIfSafe(realRoot, dir, common, candidates);
        }
        return List.copyOf(candidates);
    }

    private static void addIfSafe(Path realRoot, Path dir, String rel, Set<Path> out) {
        if (rel == null || rel.isBlank()) {
            return;
        }
        try {
            Path resolved = dir.resolve(rel.replace('\\', '/')).normalize();
            if (resolved.startsWith(realRoot) && Files.isRegularFile(resolved)) {
                Path real = resolved.toRealPath();
                if (real.startsWith(realRoot)) {
                    out.add(real);
                }
            }
        } catch (IOException | InvalidPathException e) {
            LOG.debug("跳过不可读取的 Node 入口候选 ({}): {}", rel, e.getMessage());
        }
    }

    private static PortHint parseCodePortHint(String code) {
        Matcher fallback = PROCESS_ENV_PORT_FALLBACK.matcher(code);
        while (fallback.find()) {
            String rawEnv = fallback.group(1) != null ? fallback.group(1) : fallback.group(2);
            int port = parsePort(fallback.group(3));
            if (port > 0 && isPortEnvCandidate(rawEnv)) {
                return new PortHint(port, safePortEnv(rawEnv));
            }
        }
        String detectedEnv = null;
        Matcher envRef = PROCESS_ENV_PORT_REF.matcher(code);
        if (envRef.find()) {
            String rawEnv = envRef.group(1) != null ? envRef.group(1) : envRef.group(2);
            if (isPortEnvCandidate(rawEnv)) {
                detectedEnv = safePortEnv(rawEnv);
            }
        }
        int literalPort = firstPort(LISTEN_OR_CONST_PORT, code);
        if (literalPort > 0) {
            return new PortHint(literalPort,
                detectedEnv == null ? ServiceReadinessProbe.DEFAULT_PORT_ENV : detectedEnv);
        }
        return null;
    }

    private static boolean isPortEnvCandidate(String envName) {
        return envName != null && envName.toUpperCase(Locale.ROOT).contains("PORT");
    }

    private static String safePortEnv(String envName) {
        String valid = ServiceReadinessProbe.resolvePortEnv(envName);
        return valid == null ? ServiceReadinessProbe.DEFAULT_PORT_ENV : valid;
    }

    /** 将成功就绪的服务启动配方最佳努力写入工作区 {@code .pilot/runtime-services.json}，只读或异常时静默降级。 */
    static void persistVerifiedRecipe(ServiceHarness.StartRequest request, ServiceHarness.ServiceInfo info,
        String rawReadyUrl, String rawReadyPattern) {
        if (!canPersistRecipe(request, info)) {
            return;
        }
        Path root = request.paths().root();
        Path file = root.resolve(RUNTIME_SERVICES_REL);
        try {
            Map<String, Object> services = readExistingRecipes(file);
            services.put(info.name(), buildRecipeEntry(root, request, info, rawReadyUrl, rawReadyPattern));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("services", services);
            String json = Jsons.mapper().writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n";
            Files.createDirectories(file.getParent());
            FileTrees.writeAtomic(file, json);
        } catch (IOException | RuntimeException e) {
            LOG.debug("持久化已验证服务配方失败 ({}): {}", file, e.getMessage());
        }
    }

    private static boolean canPersistRecipe(ServiceHarness.StartRequest request, ServiceHarness.ServiceInfo info) {
        if (request == null || info == null || request.paths() == null) {
            return false;
        }
        if (request.paths().scope() != null && !request.paths().scope().writable()) {
            return false;
        }
        Path root = request.paths().root();
        return root != null && Files.isDirectory(root);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readExistingRecipes(Path file) throws IOException {
        Map<String, Object> services = new LinkedHashMap<>();
        if (!Files.isRegularFile(file) || Files.size(file) > MAX_INSPECT_BYTES) {
            return services;
        }
        Map<String, Object> existing =
            Jsons.mapper().readValue(Files.readString(file, StandardCharsets.UTF_8), Map.class);
        if (existing != null && existing.get("services") instanceof Map<?, ?> existingMap) {
            existingMap.forEach((k, v) -> {
                if (k != null && v instanceof Map<?, ?>) {
                    services.put(String.valueOf(k), v);
                }
            });
        }
        return services;
    }

    private static Map<String, Object> buildRecipeEntry(Path root, ServiceHarness.StartRequest request,
        ServiceHarness.ServiceInfo info, String rawReadyUrl, String rawReadyPattern) {
        String portEnv = info.portEnv() == null || info.portEnv().isBlank() ? ServiceReadinessProbe.DEFAULT_PORT_ENV
            : info.portEnv();
        String templateReadyUrl = formatTemplateReadyUrl(rawReadyUrl, info.url(), portEnv, info.port());
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", info.name());
        entry.put("kind", "runtime-verified");
        entry.put("workdir", normalizeRelativeWorkdir(root, info.workdir()));
        entry.put("command", request.command().strip());
        if (info.port() != null && info.port() > 0) {
            entry.put("defaultPort", info.port());
        }
        entry.put("portEnv", portEnv);
        if (!templateReadyUrl.isBlank()) {
            entry.put("readyUrl", templateReadyUrl);
        }
        if (rawReadyPattern != null && !rawReadyPattern.isBlank()) {
            entry.put("readyPattern", rawReadyPattern.strip());
        }
        entry.put("updatedAt", Instant.now().toString());
        return entry;
    }

    static String normalizeRelativeWorkdir(Path root, String rawWorkdir) {
        if (rawWorkdir == null || rawWorkdir.isBlank()) {
            return ".";
        }
        try {
            Path realRoot = root.toRealPath();
            Path resolved = Path.of(rawWorkdir).toAbsolutePath().normalize();
            if (Files.exists(resolved)) {
                resolved = resolved.toRealPath();
            }
            if (resolved.startsWith(realRoot)) {
                String rel = realRoot.relativize(resolved).toString().replace('\\', '/');
                return rel.isEmpty() ? "." : rel;
            }
        } catch (IOException | InvalidPathException e) {
            LOG.debug("规范化配方工作目录失败 ({}): {}", rawWorkdir, e.getMessage());
        }
        return ".";
    }

    private static String formatTemplateReadyUrl(String rawReadyUrl, String runtimeUrl, String portEnv, Integer port) {
        if (rawReadyUrl != null && !rawReadyUrl.isBlank()) {
            return rawReadyUrl.strip();
        }
        if (runtimeUrl == null || runtimeUrl.isBlank()) {
            return "";
        }
        if (port != null && port > 0 && portEnv != null && !portEnv.isBlank()) {
            return runtimeUrl.replace(":" + port, ":${" + portEnv + "}");
        }
        return runtimeUrl;
    }

    private static PortHint matchEnvAndPort(Pattern pattern, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher m = pattern.matcher(text);
        if (!m.find()) {
            return null;
        }
        int port = parsePort(m.group(2));
        return port > 0 ? new PortHint(port, safePortEnv(m.group(1))) : null;
    }

    static int firstPort(Pattern pattern, String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        Matcher m = pattern.matcher(text);
        return m.find() ? parsePort(m.group(1)) : 0;
    }

    private static int parsePort(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            int p = Integer.parseInt(raw.strip());
            return p >= 1 && p <= 65535 ? p : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String readBounded(Path realRoot, Path candidate) {
        if (candidate == null || !Files.isRegularFile(candidate)) {
            return "";
        }
        try {
            Path real = candidate.toRealPath();
            if (!real.startsWith(realRoot) || Files.size(real) > MAX_INSPECT_BYTES) {
                return "";
            }
            return Files.readString(real, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.debug("读取 Node 端口探测候选文件失败 ({}): {}", candidate, e.getMessage());
            return "";
        }
    }

    /** 剥离 pnpm 脚本后的裸 `--` 分隔符，避免 pnpm v10 原样透传给 vite/next 导致后续参数失效。 */
    static List<String> stripPnpmDoubleDash(List<String> tokens, int scriptIndex) {
        int separatorIndex = scriptIndex >= 0 ? scriptIndex + 1 : -1;
        if (separatorIndex <= 0 || separatorIndex >= tokens.size() - 1 || !"--".equals(tokens.get(separatorIndex))) {
            return tokens;
        }
        List<String> result = new ArrayList<>(tokens.size() - 1);
        result.addAll(tokens.subList(0, separatorIndex));
        result.addAll(tokens.subList(separatorIndex + 1, tokens.size()));
        return result;
    }

    /** Vite 未显式指定 --host 时补齐 --host 127.0.0.1，避免 Windows/Node 仅绑定 ::1 导致 127.0.0.1 探活失败。 */
    static List<String> ensureViteLoopbackHost(List<String> tokens, String scriptBody, boolean insertDoubleDash) {
        if (hasHostFlag(tokens) || hasHostFlagInScript(scriptBody)) {
            return tokens;
        }
        List<String> result = new ArrayList<>(tokens);
        if (insertDoubleDash && !result.contains("--")) {
            result.add("--");
        }
        result.add("--host");
        result.add("127.0.0.1");
        return result;
    }

    static boolean isDirectViteScriptInvocation(List<String> tokens) {
        if (tokens.size() < 2) {
            return false;
        }
        String head = CommandPolicy.leaf(tokens.getFirst()).toLowerCase(Locale.ROOT);
        if (!"node".equals(head) && !"node.exe".equals(head)) {
            return false;
        }
        String entry = tokens.get(1).replace('\\', '/').toLowerCase(Locale.ROOT);
        return entry.endsWith("/vite/bin/vite.js") || entry.endsWith("/vite.js");
    }

    static boolean isViteCommand(String head, List<String> tokens) {
        return "vite".equals(head) || "vite.cmd".equals(head) || isDirectViteScriptInvocation(tokens);
    }

    static boolean invokesVite(String scriptBody) {
        return scriptBody != null && SCRIPT_VITE_TOKEN.matcher(scriptBody).find();
    }

    /** 检查已构建 JAR 是否明显早于模块 pom.xml 或 src/main 源码，避免把陈旧产物报成已就绪构件。 */
    static boolean isBuiltJarStale(Path modDir, Path jarFile, int maxSourceScanFiles) {
        try {
            long jarMillis = Files.getLastModifiedTime(jarFile).toMillis();
            Path pomFile = modDir.resolve("pom.xml");
            if (Files.isRegularFile(pomFile) && Files.getLastModifiedTime(pomFile).toMillis() - jarMillis > 1_000L) {
                return true;
            }
            Path srcMain = modDir.resolve("src/main");
            if (!Files.isDirectory(srcMain)) {
                return false;
            }
            try (Stream<Path> walk = Files.walk(srcMain, 6)) {
                return walk.filter(Files::isRegularFile).limit(maxSourceScanFiles)
                    .anyMatch(sourceFile -> isFileNewerThan(sourceFile, jarMillis));
            }
        } catch (IOException ioError) {
            LOG.debug("检查 JAR 新鲜度失败 ({}): {}", jarFile, ioError.getMessage());
            return false;
        }
    }

    private static boolean isFileNewerThan(Path file, long baselineMillis) {
        try {
            return Files.getLastModifiedTime(file).toMillis() - baselineMillis > 1_000L;
        } catch (IOException ioError) {
            LOG.debug("跳过不可读取修改时间的源文件 ({}): {}", file, ioError.getMessage());
            return false;
        }
    }

    private static boolean hasHostFlag(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if ("--host".equals(token) || "-H".equals(token) || token.startsWith("--host=")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasHostFlagInScript(String scriptBody) {
        return scriptBody != null && !scriptBody.isBlank() && SCRIPT_HOST_FLAG.matcher(scriptBody).find();
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
