package com.pilot.core.mcp;

import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 跨平台只读外部 MCP 配置发现器
 * <p>
 * 仅以只读方式扫描常见外部工具配置（Cursor、Claude、Antigravity、Codex），
 * 计算与 {@link McpTrustStore} 一致的 SHA-256 {@code configHash} 并强制脱敏全部 {@code env}/{@code headers} 值；
 * 绝不修改外部文件，也绝不自动信任候选服务器。
 */
public class ExternalMcpDiscovery {

    public static final String SOURCE_CURSOR = "cursor"; // Cursor 来源标识
    public static final String SOURCE_CLAUDE = "claude"; // Claude 来源标识
    public static final String SOURCE_ANTIGRAVITY = "antigravity"; // Antigravity 来源标识
    public static final String SOURCE_CODEX = "codex"; // Codex 来源标识
    public static final String REDACTED_VALUE = "***"; // 敏感字段统一脱敏占位符

    private static final Set<String> REMOTE_TYPES =
            Set.of("http", "sse", "streamable-http", "streamable_http", "streamablehttp"); // 远程传输类型集合

    public enum SourceFormat {
        JSON, CODEX_TOML
    }

    public record DiscoverySource(String sourceId, Path filePath, SourceFormat format) {
        public DiscoverySource {
            sourceId = Copies.trimmed(sourceId);
            Checks.isNotNull(filePath, "外部配置文件路径不能为空");
            Checks.isNotNull(format, "外部配置格式不能为空");
        }
    }

    public record ExternalMcpCandidate(String name, String transport, String command, List<String> args, String url,
            Map<String, String> env, Map<String, String> headers, String source, String sourcePath, String configHash,
            boolean isTrusted, boolean isDisabled) {
        public ExternalMcpCandidate {
            name = Copies.trimmed(name);
            transport = McpServerConfig.normalizeTransport(transport);
            command = Copies.text(command);
            args = Copies.list(args);
            url = Copies.text(url);
            env = ExternalMcpRedactor.redactSecretMap(env);
            headers = ExternalMcpRedactor.redactSecretMap(headers);
            source = Copies.trimmed(source);
            sourcePath = Copies.trimmed(sourcePath);
            configHash = Copies.trimmed(configHash);
            // 外部发现结果严禁自动信任，必须经 Pilot 现有 SHA-256 信任流程确认
            isTrusted = false;
        }
    }

    public record DiscoveryWarning(String source, String sourcePath, String reason) {
    }

    public record DiscoveryReport(List<ExternalMcpCandidate> candidates, List<DiscoveryWarning> warnings) {
        public DiscoveryReport {
            candidates = Copies.list(candidates);
            warnings = Copies.list(warnings);
        }
    }

    private final List<DiscoverySource> sources; // 待扫描的外部配置来源列表

    private ExternalMcpDiscovery(List<DiscoverySource> sources) {
        this.sources = List.copyOf(sources);
    }

    /**
     * 使用当前操作系统用户主目录创建默认外部 MCP 发现器
     */
    public static ExternalMcpDiscovery defaultDiscovery() {
        String rawHome = System.getProperty("user.home", "");
        return rawHome.isBlank() ? new ExternalMcpDiscovery(List.of()) : forUserHome(Path.of(rawHome));
    }

    /**
     * 基于可注入用户主目录构建标准外部 MCP 发现器
     */
    public static ExternalMcpDiscovery forUserHome(Path userHome) {
        Path home = Checks.isNotNull(userHome, "用户主目录不能为空").toAbsolutePath().normalize();
        List<DiscoverySource> standardSources = List.of(
                new DiscoverySource(SOURCE_CURSOR, home.resolve(".cursor").resolve("mcp.json"), SourceFormat.JSON),
                new DiscoverySource(SOURCE_CLAUDE, home.resolve(".claude.json"), SourceFormat.JSON),
                new DiscoverySource(SOURCE_ANTIGRAVITY,
                        home.resolve(".gemini").resolve("antigravity").resolve("mcp_config.json"), SourceFormat.JSON),
                new DiscoverySource(SOURCE_CODEX, home.resolve(".codex").resolve("config.toml"), SourceFormat.CODEX_TOML));
        return new ExternalMcpDiscovery(standardSources);
    }

    /**
     * 基于显式来源清单创建外部 MCP 发现器
     */
    public static ExternalMcpDiscovery withSources(List<DiscoverySource> customSources) {
        return new ExternalMcpDiscovery(customSources == null ? List.of() : customSources);
    }

    /**
     * 只读扫描全部外部配置来源，返回按来源与名称确定性排序的候选清单与告警
     */
    public DiscoveryReport discover() {
        List<ExternalMcpCandidate> candidates = new ArrayList<>();
        List<DiscoveryWarning> warnings = new ArrayList<>();
        for (DiscoverySource source : sources) {
            scanSingleSource(source, candidates, warnings);
        }
        candidates.sort(Comparator.comparing(ExternalMcpCandidate::source)
                .thenComparing(ExternalMcpCandidate::name)
                .thenComparing(ExternalMcpCandidate::sourcePath));
        warnings.sort(Comparator.comparing(DiscoveryWarning::source).thenComparing(DiscoveryWarning::sourcePath));
        return new DiscoveryReport(candidates, warnings);
    }

    /**
     * 扫描单个外部配置文件，按格式分发给 TOML 或 JSON 解析器
     */
    private void scanSingleSource(DiscoverySource source, List<ExternalMcpCandidate> candidates,
            List<DiscoveryWarning> warnings) {
        Path filePath = source.filePath().toAbsolutePath().normalize();
        if (!Files.isRegularFile(filePath)) {
            return;
        }

        // 先把文件路径统一成正斜杠方便展示，再按 1 MiB 上限安全读入字节
        String displayPath = filePath.toString().replace('\\', '/');
        ScanContext scanContext = new ScanContext(source.sourceId(), displayPath, candidates, warnings);
        byte[] bytes = readLimitedBytes(filePath, scanContext);
        if (bytes == null) {
            return;
        }

        // Codex 用 TOML，其余外部客户端都是 JSON
        if (source.format() == SourceFormat.CODEX_TOML) {
            parseCodexToml(new String(bytes, StandardCharsets.UTF_8), scanContext);
        } else {
            parseJsonFile(bytes, scanContext);
        }
    }

    /**
     * 带 1 MiB 上限读取外部配置文件，超限或 IO 失败记告警而不是抛错中断扫描
     */
    private byte[] readLimitedBytes(Path filePath, ScanContext scanContext) {
        try {
            // 先查体积再读盘，防止异常大文件把内存打爆
            long fileSize = Files.size(filePath);
            if (fileSize > McpJson.MAX_CONFIG_BYTES) {
                scanContext.getWarnings().add(new DiscoveryWarning(scanContext.getSourceId(),
                        scanContext.getDisplayPath(), "配置文件超过 1 MiB 限制（实际 " + fileSize + " 字节），已跳过"));
                return null;
            }
            return Files.readAllBytes(filePath);
        } catch (IOException ioError) {
            // 报错信息里可能带路径或凭证片段，进告警前统一脱敏
            scanContext.getWarnings().add(new DiscoveryWarning(scanContext.getSourceId(),
                    scanContext.getDisplayPath(), "无法读取配置文件：" + SecretScrubber.scrub(ioError.getMessage())));
            return null;
        }
    }

    /**
     * 解析 JSON 格式外部配置，逐条抽取合法的 MCP 候选服务
     */
    private void parseJsonFile(byte[] bytes, ScanContext scanContext) {
        JsonNode rootNode = parseJsonRoot(bytes, scanContext);
        if (rootNode == null || !rootNode.isObject()) {
            return;
        }
        for (Map.Entry<String, JsonNode> entry : collectJsonServerNodes(rootNode).entrySet()) {
            ExternalMcpCandidate candidate = buildCandidateFromJson(entry.getKey(), entry.getValue(), scanContext);
            if (candidate != null) {
                scanContext.getCandidates().add(candidate);
            }
        }
    }

    /**
     * 解析 JSON 根节点，语法损坏时记录脱敏告警并返回 null
     */
    private JsonNode parseJsonRoot(byte[] bytes, ScanContext scanContext) {
        try {
            return McpJson.parse(bytes);
        } catch (RuntimeException parseError) {
            scanContext.getWarnings().add(new DiscoveryWarning(scanContext.getSourceId(),
                    scanContext.getDisplayPath(), "JSON 解析失败：" + SecretScrubber.scrub(parseError.getMessage())));
            return null;
        }
    }

    /**
     * 汇总全局 mcpServers 以及 Claude projects 下的项目级 mcpServers
     */
    private Map<String, JsonNode> collectJsonServerNodes(JsonNode rootNode) {
        Map<String, JsonNode> collected = new LinkedHashMap<>();
        collectServerMap(rootNode.path("mcpServers"), collected);
        JsonNode projectsNode = rootNode.path("projects");
        if (projectsNode.isObject()) {
            for (String projectPath : projectsNode.propertyNames()) {
                collectServerMap(projectsNode.path(projectPath).path("mcpServers"), collected);
            }
        }
        return collected;
    }

    /**
     * 把单个 mcpServers 对象里的有效条目并入结果表，同名服务保留先发现的
     */
    private void collectServerMap(JsonNode serversNode, Map<String, JsonNode> target) {
        if (!serversNode.isObject()) {
            return;
        }
        for (String serverName : serversNode.propertyNames()) {
            JsonNode entry = serversNode.path(serverName);
            if (entry.isObject() && !serverName.isBlank()) {
                target.putIfAbsent(serverName.strip(), entry);
            }
        }
    }

    /**
     * 将单条 JSON 服务器节点转成脱敏候选对象，既无 url 也无 command 则跳过
     */
    private ExternalMcpCandidate buildCandidateFromJson(String serverName, JsonNode entry, ScanContext scanContext) {
        String rawType = entry.path("type").asString("").strip().toLowerCase(Locale.ROOT);
        String command = entry.path("command").asString("").strip();
        String url = firstNonBlankText(entry, "url", "serverUrl", "httpUrl");
        boolean remote = REMOTE_TYPES.contains(rawType) || (!url.isEmpty() && command.isEmpty());
        if (!remote && command.isEmpty()) {
            return null;
        }
        RawServerSpec spec = new RawServerSpec(serverName, remote, command, readStringList(entry.path("args")),
                readStringMap(entry.path("env")), url, readStringMap(entry.path("headers")),
                entry.path("disabled").asBoolean(false));
        return buildCandidate(spec, scanContext);
    }

    /**
     * 解析 Codex 的 config.toml，抽取其中的 mcp_servers 配置项
     */
    private void parseCodexToml(String content, ScanContext scanContext) {
        for (ExternalMcpTomlParser.ParsedEntry parsed : ExternalMcpTomlParser.parseMcpServers(content)) {
            boolean remote = REMOTE_TYPES.contains(parsed.getTransport().toLowerCase(Locale.ROOT))
                    || (!parsed.getUrl().isBlank() && parsed.getCommand().isBlank());
            if (!remote && parsed.getCommand().isBlank()) {
                continue;
            }
            RawServerSpec spec = new RawServerSpec(parsed.getName(), remote, parsed.getCommand().strip(),
                    parsed.getArgs(), parsed.getEnv(), parsed.getUrl().strip(), parsed.getHeaders(),
                    parsed.isDisabled());
            scanContext.getCandidates().add(buildCandidate(spec, scanContext));
        }
    }

    /**
     * 先按原始配置算出与信任库一致的 SHA-256 指纹，再把展示字段全部脱敏打包
     */
    private ExternalMcpCandidate buildCandidate(RawServerSpec spec, ScanContext scanContext) {
        McpServerConfig rawConfig = spec.isRemote()
                ? McpServerConfig.remote(spec.getName(), McpServerConfig.TRANSPORT_HTTP, spec.getUrl(),
                        spec.getHeaders(), null)
                : new McpServerConfig(spec.getName(), spec.getCommand(), spec.getArgs(), spec.getEnv(), null);
        String safeCommand = spec.isRemote() ? "" : SecretScrubber.scrub(spec.getCommand());
        List<String> safeArgs = spec.isRemote() ? List.of() : ExternalMcpRedactor.scrubArgs(spec.getArgs());
        String safeUrl = spec.isRemote() ? ExternalMcpRedactor.scrubUrlDisplay(spec.getUrl()) : "";
        return new ExternalMcpCandidate(spec.getName(), rawConfig.transport(), safeCommand, safeArgs, safeUrl,
                spec.getEnv(), spec.getHeaders(), scanContext.getSourceId(), scanContext.getDisplayPath(),
                McpTrustStore.hash(rawConfig), false, spec.isDisabled());
    }

    /**
     * 按候选字段优先级取第一个非空字符串，兼容各客户端不同的 URL 键名
     */
    private static String firstNonBlankText(JsonNode node, String firstKey, String secondKey, String thirdKey) {
        for (String key : List.of(firstKey, secondKey, thirdKey)) {
            String value = node.path(key).asString("").strip();
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    /**
     * 从 JSON 数组安全提取字符串列表，忽略非字符串元素
     */
    private static List<String> readStringList(JsonNode arrayNode) {
        if (!arrayNode.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>(arrayNode.size());
        arrayNode.forEach(item -> {
            if (item.isString()) {
                values.add(item.asString());
            }
        });
        return values;
    }

    /**
     * 从 JSON 对象安全提取字符串键值表，忽略非字符串值
     */
    private static Map<String, String> readStringMap(JsonNode objectNode) {
        if (!objectNode.isObject()) {
            return Map.of();
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String key : objectNode.propertyNames()) {
            if (objectNode.path(key).isString()) {
                values.put(key, objectNode.path(key).asString());
            }
        }
        return values;
    }

    @Getter
    private static class ScanContext {

        private final String sourceId; // 配置来源标识
        private final String displayPath; // 归一化后的展示路径
        private final List<ExternalMcpCandidate> candidates; // 收集到的候选服务器
        private final List<DiscoveryWarning> warnings; // 收集到的扫描告警

        private ScanContext(String sourceId, String displayPath, List<ExternalMcpCandidate> candidates,
                List<DiscoveryWarning> warnings) {
            this.sourceId = sourceId;
            this.displayPath = displayPath;
            this.candidates = candidates;
            this.warnings = warnings;
        }
    }

    @Getter
    private static class RawServerSpec {

        private final String name; // 服务器名
        private final boolean remote; // 是否远程传输
        private final String command; // 本地启动命令
        private final List<String> args; // 启动参数列表
        private final Map<String, String> env; // 环境变量映射
        private final String url; // 远程服务地址
        private final Map<String, String> headers; // 远程请求头
        private final boolean disabled; // 是否处于禁用状态

        private RawServerSpec(String name, boolean remote, String command, List<String> args, Map<String, String> env,
                String url, Map<String, String> headers, boolean disabled) {
            this.name = name;
            this.remote = remote;
            this.command = command;
            this.args = args;
            this.env = env;
            this.url = url;
            this.headers = headers;
            this.disabled = disabled;
        }
    }
}
