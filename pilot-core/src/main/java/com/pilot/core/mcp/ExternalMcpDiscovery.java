// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.mcp;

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
import java.util.Objects;
import java.util.Set;

import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.util.Copies;

import tools.jackson.databind.JsonNode;

/**
 * 跨平台只读外部 MCP 配置发现器。
 *
 * <p>仅以只读方式扫描常见外部工具配置（Cursor、Claude、Antigravity、Codex），
 * 计算与 {@link McpTrustStore} 一致的 SHA-256 {@code configHash} 并强制脱敏全部 {@code env}/{@code headers} 值；
 * 绝不修改外部文件，也绝不自动信任候选服务器。
 */
public final class ExternalMcpDiscovery {
    public static final String SOURCE_CURSOR = "cursor";
    public static final String SOURCE_CLAUDE = "claude";
    public static final String SOURCE_ANTIGRAVITY = "antigravity";
    public static final String SOURCE_CODEX = "codex";
    public static final String REDACTED_VALUE = "***";

    private static final Set<String> REMOTE_TYPES =
        Set.of("http", "sse", "streamable-http", "streamable_http", "streamablehttp");

    public enum SourceFormat {
        JSON, CODEX_TOML
    }

    public record DiscoverySource(String sourceId, Path filePath, SourceFormat format) {
        public DiscoverySource {
            sourceId = Copies.trimmed(sourceId);
            Objects.requireNonNull(filePath, "filePath must not be null");
            Objects.requireNonNull(format, "format must not be null");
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
            // 外部发现结果严禁自动信任，必须经 Pilot 现有 SHA-256 信任流程确认。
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

    private final List<DiscoverySource> sources;

    private ExternalMcpDiscovery(List<DiscoverySource> sources) {
        this.sources = List.copyOf(sources);
    }

    /** 使用当前操作系统用户主目录创建默认外部 MCP 发现器。示例：{@code ExternalMcpDiscovery.defaultDiscovery();} */
    public static ExternalMcpDiscovery defaultDiscovery() {
        String rawHome = System.getProperty("user.home", "");
        return rawHome.isBlank() ? new ExternalMcpDiscovery(List.of()) : forUserHome(Path.of(rawHome));
    }

    /** 基于可注入用户主目录构建标准外部 MCP 发现器。示例：{@code ExternalMcpDiscovery.forUserHome(tempHome);} */
    public static ExternalMcpDiscovery forUserHome(Path userHome) {
        Path home = Objects.requireNonNull(userHome, "userHome must not be null").toAbsolutePath().normalize();
        List<DiscoverySource> standardSources = List.of(
            new DiscoverySource(SOURCE_CURSOR, home.resolve(".cursor").resolve("mcp.json"), SourceFormat.JSON),
            new DiscoverySource(SOURCE_CLAUDE, home.resolve(".claude.json"), SourceFormat.JSON),
            new DiscoverySource(SOURCE_ANTIGRAVITY,
                home.resolve(".gemini").resolve("antigravity").resolve("mcp_config.json"), SourceFormat.JSON),
            new DiscoverySource(SOURCE_CODEX, home.resolve(".codex").resolve("config.toml"), SourceFormat.CODEX_TOML));
        return new ExternalMcpDiscovery(standardSources);
    }

    /**
     * 基于显式来源清单创建外部 MCP 发现器。
     *
     * <p>示例：{@code ExternalMcpDiscovery discovery = ExternalMcpDiscovery.withSources(customSources);}
     */
    public static ExternalMcpDiscovery withSources(List<DiscoverySource> customSources) {
        return new ExternalMcpDiscovery(customSources == null ? List.of() : customSources);
    }

    /**
     * 只读扫描全部外部配置来源，返回按来源与名称确定性排序的候选清单与告警。
     *
     * <p>示例：{@code DiscoveryReport report = discovery.discover();}
     */
    public DiscoveryReport discover() {
        List<ExternalMcpCandidate> candidates = new ArrayList<>();
        List<DiscoveryWarning> warnings = new ArrayList<>();
        for (DiscoverySource source : sources) {
            scanSingleSource(source, candidates, warnings);
        }
        candidates.sort(Comparator.comparing(ExternalMcpCandidate::source).thenComparing(ExternalMcpCandidate::name)
            .thenComparing(ExternalMcpCandidate::sourcePath));
        warnings.sort(Comparator.comparing(DiscoveryWarning::source).thenComparing(DiscoveryWarning::sourcePath));
        return new DiscoveryReport(candidates, warnings);
    }

    private void scanSingleSource(DiscoverySource source, List<ExternalMcpCandidate> candidates,
        List<DiscoveryWarning> warnings) {
        Path filePath = source.filePath().toAbsolutePath().normalize();
        if (!Files.isRegularFile(filePath)) {
            return;
        }
        String displayPath = filePath.toString().replace('\\', '/');
        byte[] bytes = readLimitedBytes(filePath, source.sourceId(), displayPath, warnings);
        if (bytes == null) {
            return;
        }
        if (source.format() == SourceFormat.CODEX_TOML) {
            parseCodexToml(new String(bytes, StandardCharsets.UTF_8), source.sourceId(), displayPath, candidates);
        } else {
            parseJsonFile(bytes, source.sourceId(), displayPath, candidates, warnings);
        }
    }

    private byte[] readLimitedBytes(Path filePath, String sourceId, String displayPath,
        List<DiscoveryWarning> warnings) {
        try {
            long fileSize = Files.size(filePath);
            if (fileSize > McpJson.MAX_CONFIG_BYTES) {
                warnings
                    .add(new DiscoveryWarning(sourceId, displayPath, "配置文件超过 1 MiB 限制（实际 " + fileSize + " 字节），已跳过"));
                return null;
            }
            return Files.readAllBytes(filePath);
        } catch (IOException ioError) {
            warnings.add(
                new DiscoveryWarning(sourceId, displayPath, "无法读取配置文件：" + SecretScrubber.scrub(ioError.getMessage())));
            return null;
        }
    }

    private void parseJsonFile(byte[] bytes, String sourceId, String displayPath, List<ExternalMcpCandidate> candidates,
        List<DiscoveryWarning> warnings) {
        JsonNode rootNode;
        try {
            rootNode = McpJson.parse(bytes);
        } catch (RuntimeException parseError) {
            warnings.add(new DiscoveryWarning(sourceId, displayPath,
                "JSON 解析失败：" + SecretScrubber.scrub(parseError.getMessage())));
            return;
        }
        if (rootNode == null || !rootNode.isObject()) {
            return;
        }
        Map<String, JsonNode> serverEntries = collectJsonServerNodes(rootNode);
        for (Map.Entry<String, JsonNode> entry : serverEntries.entrySet()) {
            ExternalMcpCandidate candidate =
                buildCandidateFromJson(entry.getKey(), entry.getValue(), sourceId, displayPath);
            if (candidate != null) {
                candidates.add(candidate);
            }
        }
    }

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

    private ExternalMcpCandidate buildCandidateFromJson(String serverName, JsonNode entry, String sourceId,
        String displayPath) {
        String rawType = entry.path("type").asString("").strip().toLowerCase(Locale.ROOT);
        String command = entry.path("command").asString("").strip();
        String url = firstNonBlankText(entry, "url", "serverUrl", "httpUrl");
        boolean isRemote = REMOTE_TYPES.contains(rawType) || (!url.isEmpty() && command.isEmpty());
        if (!isRemote && command.isEmpty()) {
            return null;
        }
        List<String> args = readStringList(entry.path("args"));
        Map<String, String> env = readStringMap(entry.path("env"));
        Map<String, String> headers = readStringMap(entry.path("headers"));
        boolean isDisabled = entry.path("disabled").asBoolean(false);
        return buildCandidate(new RawServerSpec(serverName, isRemote, command, args, env, url, headers, isDisabled),
            sourceId, displayPath);
    }

    private void parseCodexToml(String content, String sourceId, String displayPath,
        List<ExternalMcpCandidate> candidates) {
        for (ExternalMcpTomlParser.ParsedEntry parsed : ExternalMcpTomlParser.parseMcpServers(content)) {
            boolean isRemote = REMOTE_TYPES.contains(parsed.transport().toLowerCase(Locale.ROOT))
                || (!parsed.url().isBlank() && parsed.command().isBlank());
            if (!isRemote && parsed.command().isBlank()) {
                continue;
            }
            RawServerSpec spec = new RawServerSpec(parsed.name(), isRemote, parsed.command().strip(), parsed.args(),
                parsed.env(), parsed.url().strip(), parsed.headers(), parsed.isDisabled());
            candidates.add(buildCandidate(spec, sourceId, displayPath));
        }
    }

    private ExternalMcpCandidate buildCandidate(RawServerSpec spec, String sourceId, String displayPath) {
        McpServerConfig rawConfig = spec.isRemote()
            ? McpServerConfig.remote(spec.name(), McpServerConfig.TRANSPORT_HTTP, spec.url(), spec.headers(), null)
            : new McpServerConfig(spec.name(), spec.command(), spec.args(), spec.env(), null);
        String configHash = McpTrustStore.hash(rawConfig);
        String safeCommand = spec.isRemote() ? "" : SecretScrubber.scrub(spec.command());
        List<String> safeArgs = spec.isRemote() ? List.of() : ExternalMcpRedactor.scrubArgs(spec.args());
        String safeUrl = spec.isRemote() ? ExternalMcpRedactor.scrubUrlDisplay(spec.url()) : "";
        return new ExternalMcpCandidate(spec.name(), rawConfig.transport(), safeCommand, safeArgs, safeUrl, spec.env(),
            spec.headers(), sourceId, displayPath, configHash, false, spec.isDisabled());
    }

    private static String firstNonBlankText(JsonNode node, String firstKey, String secondKey, String thirdKey) {
        for (String key : List.of(firstKey, secondKey, thirdKey)) {
            String value = node.path(key).asString("").strip();
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static List<String> readStringList(JsonNode arrayNode) {
        if (!arrayNode.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>(arrayNode.size());
        arrayNode.forEach(item -> {
            if (item.isTextual()) {
                values.add(item.asString());
            }
        });
        return values;
    }

    private static Map<String, String> readStringMap(JsonNode objectNode) {
        if (!objectNode.isObject()) {
            return Map.of();
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String key : objectNode.propertyNames()) {
            if (objectNode.path(key).isTextual()) {
                values.put(key, objectNode.path(key).asString());
            }
        }
        return values;
    }

    private record RawServerSpec(String name, boolean isRemote, String command, List<String> args,
        Map<String, String> env, String url, Map<String, String> headers, boolean isDisabled) {
    }
}
