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

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 服务探测与运行期配方协作器：负责 Node 脚本匹配、入口/配置端口与环境变量推断、
 * JAR 新鲜度校验以及成功启动配方写入 Pilot 本机数据目录
 */
@Slf4j
final class ServiceRecipeSupport {

    static final String RUNTIME_SERVICES_REL = ".pilot/runtime-services.json"; // 兼容只读的历史项目配方相对路径

    private static final long MAX_INSPECT_BYTES = 64L * 1024L; // 静态源码/配置文件最大读取字节数
    private static final List<String> NODE_EXACT_PRIORITY = List.of("dev", "start", "preview", "serve"); // 精确匹配脚本优先级
    private static final Set<String> EXCLUDED_SCRIPT_SEGMENTS =
        Set.of("build", "test", "tests", "spec", "lint", "format", "fmt", "check", "typecheck", "types", "clean",
            "dist", "bundle", "compile", "deploy", "publish", "release", "migrate", "seed", "gen", "generate",
            "codegen", "docs", "doc", "e2e", "ci", "prod", "production", "stop", "kill", "coverage", "storybook",
            "prepare", "install", "postinstall", "prebuild", "postbuild", "pretest", "posttest"); // 非服务类脚本分段排除词
    private static final Set<String> NON_SERVER_COMMANDS =
        Set.of("eslint", "prettier", "tsc", "jest", "vitest", "mocha", "playwright", "cypress", "rimraf"); // 非服务命令头集合
    private static final List<String> COMMON_NODE_ENTRYPOINTS =
        List.of("server.js", "src/server.js", "index.js", "src/index.js", "app.js", "src/app.js", "server.mjs",
            "src/server.mjs", "server.ts", "src/server.ts", "src/main.ts"); // 常见 Node 服务入口文件
    private static final List<String> NODE_CONFIG_FILES = List.of("vite.config.ts", "vite.config.js", "vite.config.mjs",
        "vite.config.cjs", "astro.config.mjs", "astro.config.ts", "astro.config.js", "nuxt.config.ts", "nuxt.config.js",
        "next.config.mjs", "next.config.ts", "next.config.js"); // 常见前端框架配置文件
    private static final List<String> DOTENV_FILES = List.of(".env.development", ".env.local", ".env"); // 本地环境变量文件列表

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

    @Getter
    static class NodeScriptSelection {
        private final String name; // 选中的 package.json scripts 键名
        private final String script; // 对应的脚本命令体

        NodeScriptSelection(String name, String script) {
            this.name = name;
            this.script = script;
        }
    }

    @Getter
    static class PortHint {
        private final int port; // 推断出的默认监听端口
        private final String portEnv; // 推断出的端口环境变量名

        PortHint(int port, String portEnv) {
            this.port = port;
            this.portEnv = portEnv;
        }
    }

    @Getter
    private static class RankedScript {
        private final int rank; // 变体脚本排序权重（越小越优先）
        private final String name; // 脚本名
        private final String script; // 脚本命令体

        private RankedScript(int rank, String name, String script) {
            this.rank = rank;
            this.name = name;
            this.script = script;
        }
    }

    private ServiceRecipeSupport() {
    }

    /** 选择最合适的 Node 启动脚本：先找 dev/start/preview/serve，没有再挑 start:dev/dev:ui 等变体，排除构建和测试脚本 */
    static NodeScriptSelection selectNodeScript(Map<?, ?> scripts) {
        if (scripts == null || scripts.isEmpty()) {
            return null;
        }
        // 第一梯队：直接命中常见开发/启动脚本名且开头不是 eslint/jest 这类非服务命令
        for (String exact : NODE_EXACT_PRIORITY) {
            String body = str(scripts.get(exact));
            if (!body.isBlank() && !startsWithNonServerCommand(body)) {
                return new NodeScriptSelection(exact, body);
            }
        }
        // 第二梯队：给带后缀的变体脚本打分，按权重优先、同权按名字字典序挑第一个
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
        candidates.sort(Comparator.comparingInt(RankedScript::getRank).thenComparing(RankedScript::getName));
        RankedScript best = candidates.getFirst();
        return new NodeScriptSelection(best.getName(), best.getScript());
    }

    /** 按「脚本命令行参数 -> 入口源码 -> 框架配置 -> .env 文件」的顺序推断 Node 服务默认端口与端口变量 */
    static PortHint detectNodePortHint(Path realRoot, Path dir, Map<String, Object> manifest, String scriptBody,
        int fallbackPort) {
        // 1. 脚本里已经显式写了 --port / -p 或 PORT=xxx，优先级最高
        int flagPort = firstPort(EXPLICIT_PORT_FLAG, scriptBody);
        if (flagPort > 0) {
            return new PortHint(flagPort, ServiceReadinessProbe.DEFAULT_PORT_ENV);
        }
        PortHint inline = matchEnvAndPort(INLINE_PORT_ENV, scriptBody);
        if (inline != null) {
            return inline;
        }
        // 2. 扫入口源码和 vite/next/nuxt 等框架配置里的 listen/port 常量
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
        // 3. 最后查 .env.development / .env.local / .env，全都没线索就回退框架默认端口
        for (String dotenv : DOTENV_FILES) {
            String content = readBounded(realRoot, dir.resolve(dotenv));
            PortHint fromEnv = matchEnvAndPort(DOTENV_PORT_LINE, content);
            if (fromEnv != null) {
                return fromEnv;
            }
        }
        return new PortHint(fallbackPort, ServiceReadinessProbe.DEFAULT_PORT_ENV);
    }

    /** 服务探活通过后把启动配方写到本机数据目录（只读任务不写） */
    static void persistVerifiedRecipe(ServiceHarness.StartRequest request, ServiceHarness.ServiceInfo info,
        String rawReadyUrl, String rawReadyPattern) {
        if (!canPersistRecipe(request, info)) {
            return;
        }
        Path root = request.paths().root();
        RuntimeServiceRecipeStore.persist(root, info.name(),
            buildRecipeEntry(root, request, info, rawReadyUrl, rawReadyPattern));
    }

    // 把工作目录转成相对工作区根目录的正斜杠路径；越界或非法时兜底返回 "."
    static String normalizeRelativeWorkdir(Path root, String rawWorkdir) {
        if (rawWorkdir == null || rawWorkdir.isBlank()) {
            return ".";
        }
        // 先解析符号链接再算相对路径，避免同一目录因为写法不同被当成两个。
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
            log.debug("规范化配方工作目录失败 ({}): {}", rawWorkdir, e.getMessage());
        }
        return ".";
    }

    // 提取正则命中到的第一个合法端口号（1~65535），没命中返回 0
    static int firstPort(Pattern pattern, String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        Matcher m = pattern.matcher(text);
        return m.find() ? parsePort(m.group(1)) : 0;
    }

    // 有上限且限工作区内的安全读文件：超 64KB 或软链逃出工作区直接返回空串
    static String readBounded(Path realRoot, Path candidate) {
        if (candidate == null || !Files.isRegularFile(candidate)) {
            return "";
        }
        // 读之前确认链接指向的文件仍在工作区内，也别把大文件整个读进内存。
        try {
            Path real = candidate.toRealPath();
            if (!real.startsWith(realRoot) || Files.size(real) > MAX_INSPECT_BYTES) {
                return "";
            }
            return Files.readString(real, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("读取端口探测候选文件失败 ({}): {}", candidate, e.getMessage());
            return "";
        }
    }

    static List<String> stripPnpmDoubleDash(List<String> tokens, int scriptIndex) {
        return ServiceCommandPortRewriter.stripPnpmDoubleDash(tokens, scriptIndex);
    }

    static List<String> ensureViteLoopbackHost(List<String> tokens, String scriptBody, boolean insertDoubleDash) {
        return ServiceCommandPortRewriter.ensureViteLoopbackHost(tokens, scriptBody, insertDoubleDash);
    }

    static boolean isDirectViteScriptInvocation(List<String> tokens) {
        return ServiceCommandPortRewriter.isDirectViteScriptInvocation(tokens);
    }

    static boolean isViteCommand(String head, List<String> tokens) {
        return ServiceCommandPortRewriter.isViteCommand(head, tokens);
    }

    static boolean invokesVite(String scriptBody) {
        return ServiceCommandPortRewriter.invokesVite(scriptBody);
    }

    /** 检查已构建 JAR 是否比 pom.xml 或 src/main 源码更旧（超过 1 秒容差），防止拿陈旧包当最新构件 */
    static boolean isBuiltJarStale(Path modDir, Path jarFile, int maxSourceScanFiles) {
        try {
            // pom.xml 比包更新时，包里的依赖可能已经过时。
            long jarMillis = Files.getLastModifiedTime(jarFile).toMillis();
            Path pomFile = modDir.resolve("pom.xml");
            if (Files.isRegularFile(pomFile) && Files.getLastModifiedTime(pomFile).toMillis() - jarMillis > 1_000L) {
                return true;
            }
            // 再看源码的修改时间，找到一个比包新的文件就够了。
            Path srcMain = modDir.resolve("src/main");
            if (!Files.isDirectory(srcMain)) {
                return false;
            }
            try (Stream<Path> walk = Files.walk(srcMain, 6)) {
                return walk.filter(Files::isRegularFile).limit(maxSourceScanFiles)
                    .anyMatch(sourceFile -> isFileNewerThan(sourceFile, jarMillis));
            }
        } catch (IOException ioError) {
            log.debug("检查 JAR 新鲜度失败 ({}): {}", jarFile, ioError.getMessage());
            return false;
        }
    }

    // 给 start:dev / dev:api 这类变体脚本排优先级；包含 build/test/lint 等词的直接排除（返回 -1）
    private static int rankVariantScript(String name, String body) {
        if (name.isBlank() || body.isBlank() || startsWithNonServerCommand(body)) {
            return -1;
        }
        // 脚本名要分段看，像 dev:test 这样的名字虽然以 dev 开头，也不能当作启动命令。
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
        // 同一个项目有多个启动脚本时，优先用专门给本地开发准备的 start:dev。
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

    // 判断脚本第一个命令是不是 eslint/jest/tsc 这类工具命令（肯定不是常驻服务）
    private static boolean startsWithNonServerCommand(String body) {
        String[] tokens = body.strip().split("\\s+");
        if (tokens.length == 0) {
            return true;
        }
        String first = CommandPolicy.leaf(tokens[0]).toLowerCase(Locale.ROOT);
        return NON_SERVER_COMMANDS.contains(first);
    }

    // 按「脚本命令行引用的入口 -> package.json main -> 常见默认入口」收集待扫的 Node 源码文件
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

    // 仅在候选文件存在且真实路径未逃出工作区时加入列表
    private static void addIfSafe(Path realRoot, Path dir, String rel, Set<Path> out) {
        if (rel == null || rel.isBlank()) return;
        try {
            Path resolved = dir.resolve(rel.replace('\\', '/')).normalize();
            if (!resolved.startsWith(realRoot) || !Files.isRegularFile(resolved)) return;
            Path real = resolved.toRealPath();
            if (real.startsWith(realRoot)) out.add(real);
        } catch (IOException | InvalidPathException e) {
            log.debug("跳过不可读取的 Node 入口候选 ({}): {}", rel, e.getMessage());
        }
    }

    // 从源码或配置文件中提取端口：优先找 process.env.XXX || 3000，再找 listen(3000) / port: 3000
    private static PortHint parseCodePortHint(String code) {
        Matcher fallback = PROCESS_ENV_PORT_FALLBACK.matcher(code);
        while (fallback.find()) {
            String rawEnv = fallback.group(1) != null ? fallback.group(1) : fallback.group(2);
            int port = parsePort(fallback.group(3));
            if (port > 0 && isPortEnvCandidate(rawEnv)) return new PortHint(port, safePortEnv(rawEnv));
        }
        int literalPort = firstPort(LISTEN_OR_CONST_PORT, code);
        if (literalPort <= 0) return null;
        String detectedEnv = detectPortEnvRef(code);
        return new PortHint(literalPort, detectedEnv == null ? ServiceReadinessProbe.DEFAULT_PORT_ENV : detectedEnv);
    }

    // 查找代码里引用的 process.env.*PORT* 变量名
    private static String detectPortEnvRef(String code) {
        Matcher envRef = PROCESS_ENV_PORT_REF.matcher(code);
        if (!envRef.find()) return null;
        String rawEnv = envRef.group(1) != null ? envRef.group(1) : envRef.group(2);
        return isPortEnvCandidate(rawEnv) ? safePortEnv(rawEnv) : null;
    }

    private static boolean isPortEnvCandidate(String envName) {
        return envName != null && envName.toUpperCase(Locale.ROOT).contains("PORT");
    }

    private static String safePortEnv(String envName) {
        String valid = ServiceReadinessProbe.resolvePortEnv(envName);
        return valid == null ? ServiceReadinessProbe.DEFAULT_PORT_ENV : valid;
    }

    // 只有可写工作区且根目录存在时才允许落盘运行期学到的服务配方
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

    // 把探活通过的服务参数组装成可复用的 JSON 配方项（readyUrl 中的动态端口自动还原为 ${PORT} 占位符）
    private static Map<String, Object> buildRecipeEntry(Path root, ServiceHarness.StartRequest request,
        ServiceHarness.ServiceInfo info, String rawReadyUrl, String rawReadyPattern) {
        String portEnv = info.portEnv() == null || info.portEnv().isBlank() ? ServiceReadinessProbe.DEFAULT_PORT_ENV
            : info.portEnv();
        // 把这次分配的端口换成占位符，下次启动换了端口也能复用这个地址。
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

    // 把具体端口的运行地址还原成含 ${PORT} 占位符的模板地址，避免配方写死一次性的临时端口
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

    // 同时提取正则里的 (环境变量名, 端口号) 组合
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

    // 安全解析 1~65535 范围内的端口号，非法返回 0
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

    private static boolean isFileNewerThan(Path file, long baselineMillis) {
        try {
            return Files.getLastModifiedTime(file).toMillis() - baselineMillis > 1_000L;
        } catch (IOException ioError) {
            log.debug("跳过不可读取修改时间的源文件 ({}): {}", file, ioError.getMessage());
            return false;
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
