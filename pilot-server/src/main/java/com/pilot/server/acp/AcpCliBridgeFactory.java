package com.pilot.server.acp;

import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.permission.PermissionMode;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.EndpointSecurity;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelRuntimeSettings;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.JdbcSettingsStore;
import com.pilot.server.store.SettingsStore;
import com.pilot.server.store.SqliteStore;

import lombok.Getter;
import tools.jackson.databind.ObjectMapper;

/**
 * ACP CLI 运行时配置解析与桥接器装配工具。
 * 负责合并命令行参数、系统属性、环境变量与 SQLite 持久化设置，校验端点安全性，并按需装配真实代理执行器。
 */
final class AcpCliBridgeFactory {

    private static final String DEFAULT_OPENAI_ENDPOINT = "https://api.openai.com/v1/chat/completions"; // 默认 OpenAI 端点
    private static final String DEFAULT_OPENAI_MODEL = "gpt-4o-mini"; // 默认 OpenAI 模型
    private static final String DEFAULT_ANTHROPIC_ENDPOINT = "https://api.anthropic.com/v1/messages"; // 默认 Anthropic 端点
    private static final String DEFAULT_ANTHROPIC_MODEL = "claude-sonnet-4-5"; // 默认 Anthropic 模型
    private static final List<String> MODEL_SETTING_KEYS = List.of("model.endpoint", "model.name", "model.api-key",
        "model.context-tokens", "model.max-output-tokens", "model.child-name", "model.browser-name",
        "model.planning-name", "model.execution-name", "agent.permission-mode", "permission.sandbox-enabled"); // 需从 SQLite 载入的设置键

    private AcpCliBridgeFactory() {
    }

    static AcpSessionBridge createBridge(AcpCli.Options options, Map<String, String> env, PrintStream err) {
        ResolvedSettings resolved = resolveSettings(options, env, err);
        BooleanSupplier sandboxEnabled = resolved.getSandboxOverride() != null
            ? () -> OsSandbox.isSandboxEnabled() || resolved.getSandboxOverride() : OsSandbox::isSandboxEnabled;
        if (!resolved.isConfigured()) {
            return AcpSessionBridge.local(err, null, sandboxEnabled);
        }
        ModelProperties defaults =
            new ModelProperties(resolved.getApiKey(), resolved.getEndpoint(), resolved.getModel(), List.of());
        ModelSettings settings = new ModelSettings(defaults, resolved.getStore());
        ObjectMapper mapper = AcpProtocol.createMapper();
        ModelRuntimeSettings runtime = new ModelRuntimeSettings(resolved.getStore(), settings, mapper);
        if (!resolved.getProtocol().isBlank() && !"auto".equals(resolved.getProtocol())) {
            applyProtocolOverride(settings.snapshot(), runtime, resolved.getProtocol());
        }
        AcpAgentPromptExecutor executor = AcpAgentPromptExecutor.fromSettings(settings, runtime,
            options.getWorkspace(), resolved.getPermissionMode(), err);
        return AcpSessionBridge.local(err, executor, sandboxEnabled);
    }

    private static void applyProtocolOverride(ModelSettings.Snapshot snapshot, ModelRuntimeSettings runtime,
        String protocol) {
        ModelRuntimeSettings.Options existing = runtime.options(snapshot);
        ModelRuntimeSettings.Options updated =
            new ModelRuntimeSettings.Options(existing.provider(), existing.cacheMode(), existing.cacheTtl(),
                existing.instructionMessages(), existing.streamUsage(), existing.compactionMode(), protocol,
                existing.pricing(), existing.timeoutSeconds(), existing.idleTimeoutSeconds(), existing.thinkingMode(),
                existing.thinkingBudgetTokens(), existing.reasoningEffort());
        runtime.update(snapshot.model(), snapshot.endpoint(), updated);
    }

    private static ResolvedSettings resolveSettings(AcpCli.Options options, Map<String, String> env, PrintStream err) {
        SettingsStore store = loadPersistedStore(options.getWorkspace(), env, err);
        String apiKey =
            firstNonBlank(options.getApiKey(), System.getProperty("pilot.model.api-key"), env.get("PILOT_MODEL_API_KEY"),
                env.get("OPENAI_API_KEY"), env.get("ANTHROPIC_API_KEY"), store.find("model.api-key").orElse(""));
        String endpoint = firstNonBlank(options.getEndpoint(), System.getProperty("pilot.model.endpoint"),
            env.get("PILOT_MODEL_ENDPOINT"), env.get("OPENAI_BASE_URL"), env.get("ANTHROPIC_BASE_URL"),
            store.find("model.endpoint").orElse(""));
        String model = firstNonBlank(options.getModel(), System.getProperty("pilot.model.name"),
            System.getProperty("pilot.model"), env.get("PILOT_MODEL"), env.get("OPENAI_MODEL"),
            env.get("ANTHROPIC_MODEL"), store.find("model.name").orElse(""));
        String rawProtocol = firstNonBlank(options.getProtocol(), System.getProperty("pilot.model.protocol"),
            env.get("PILOT_MODEL_PROTOCOL"));
        String protocol = rawProtocol.isBlank() ? "" : AcpCli.normalizeProtocol(rawProtocol);

        // 仅提供了密钥而未显式指定端点/模型时，按密钥与协议线索补齐默认值
        boolean anthropicHint = isAnthropicHint(apiKey, protocol, env);
        if (endpoint.isBlank() && !apiKey.isBlank()) {
            endpoint = anthropicHint ? DEFAULT_ANTHROPIC_ENDPOINT : DEFAULT_OPENAI_ENDPOINT;
        }
        if (model.isBlank() && !apiKey.isBlank()) {
            model = anthropicHint ? DEFAULT_ANTHROPIC_MODEL : DEFAULT_OPENAI_MODEL;
        }
        if (!endpoint.isBlank()) {
            requireHttpEndpoint(endpoint);
        }

        PermissionMode permissionMode = resolvePermissionMode(options.getPermissionMode(), env, store);
        Boolean sandboxOverride = parseOptionalBoolean(store.find("permission.sandbox-enabled").orElse(""));
        boolean configured =
            !endpoint.isBlank() && !model.isBlank() && (!apiKey.isBlank() || isLocalEndpoint(endpoint));
        if (configured && store instanceof InMemorySettingsStore memStore) {
            syncMemoryOverrides(memStore, options, env, endpoint, model, apiKey);
        }
        return new ResolvedSettings(store, endpoint, model, apiKey, protocol, permissionMode, sandboxOverride,
            configured);
    }

    private static void syncMemoryOverrides(InMemorySettingsStore store, AcpCli.Options options,
        Map<String, String> env, String endpoint, String model, String apiKey) {
        boolean explicitOverride =
            !options.getEndpoint().isBlank() || !options.getModel().isBlank() || !options.getApiKey().isBlank()
                || !firstNonBlank(System.getProperty("pilot.model.endpoint"), env.get("PILOT_MODEL_ENDPOINT"),
                    env.get("OPENAI_BASE_URL"), env.get("ANTHROPIC_BASE_URL")).isBlank()
                || !firstNonBlank(System.getProperty("pilot.model.name"), System.getProperty("pilot.model"),
                    env.get("PILOT_MODEL"), env.get("OPENAI_MODEL"), env.get("ANTHROPIC_MODEL")).isBlank()
                || !firstNonBlank(System.getProperty("pilot.model.api-key"), env.get("PILOT_MODEL_API_KEY"),
                    env.get("OPENAI_API_KEY"), env.get("ANTHROPIC_API_KEY")).isBlank();
        if (!explicitOverride) {
            return;
        }
        store.save("model.endpoint", endpoint);
        store.save("model.name", model);
        store.save("model.api-key", apiKey);
    }

    private static SettingsStore loadPersistedStore(Path workspace, Map<String, String> env, PrintStream err) {
        InMemorySettingsStore memory = new InMemorySettingsStore();
        String storeMode = firstNonBlank(System.getProperty("pilot.store"), env.get("PILOT_STORE"));
        if ("memory".equalsIgnoreCase(storeMode)) {
            return memory;
        }
        Path dbPath = resolveExistingDbPath(workspace, env);
        if (dbPath == null) {
            return memory;
        }
        try (SqliteStore sqlite = SqliteStore.openPooled(dbPath)) {
            JdbcSettingsStore jdbc = new JdbcSettingsStore(sqlite);
            for (String key : MODEL_SETTING_KEYS) {
                Optional<String> value = jdbc.find(key);
                if (value.isPresent()) {
                    memory.save(key, value.get());
                }
            }
            String endpoint = memory.find("model.endpoint").orElse("");
            String model = memory.find("model.name").orElse("");
            if (!endpoint.isBlank() && !model.isBlank()) {
                String runtimeKey = "model.runtime." + MeteredModelClient.hash(endpoint.strip() + "\n" + model);
                Optional<String> runtimeJson = jdbc.find(runtimeKey);
                if (runtimeJson.isPresent()) {
                    memory.save(runtimeKey, runtimeJson.get());
                }
            }
        } catch (RuntimeException e) {
            err.println("[pilot-acp] 读取持久化设置失败，回退环境配置：" + e.getMessage());
        }
        return memory;
    }

    private static Path resolveExistingDbPath(Path workspace, Map<String, String> env) {
        String configuredDir = firstNonBlank(System.getProperty("pilot.data.dir"), env.get("PILOT_DATA_DIR"));
        if (!configuredDir.isBlank()) {
            Path candidate = Path.of(configuredDir).toAbsolutePath().normalize().resolve("pilot.db");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        if (workspace != null) {
            Path workspaceDb = workspace.resolve(".pilot").resolve("pilot.db");
            if (Files.isRegularFile(workspaceDb)) {
                return workspaceDb;
            }
        }
        return null;
    }

    private static PermissionMode resolvePermissionMode(PermissionMode explicit, Map<String, String> env,
        SettingsStore store) {
        if (explicit != null) {
            return explicit;
        }
        String raw = firstNonBlank(System.getProperty("pilot.agent.permission-mode"), env.get("PILOT_PERMISSION_MODE"),
            store.find("agent.permission-mode").orElse(""));
        if (raw.isBlank()) {
            return PermissionMode.AUTO;
        }
        return AcpCli.parsePermissionMode(raw);
    }

    private static boolean isAnthropicHint(String apiKey, String protocol, Map<String, String> env) {
        if ("anthropic-messages".equals(protocol)) {
            return true;
        }
        if (apiKey != null && apiKey.startsWith("sk-ant-")) {
            return true;
        }
        String anthropicKey = env.get("ANTHROPIC_API_KEY");
        String openaiKey = env.get("OPENAI_API_KEY");
        String pilotKey = env.get("PILOT_MODEL_API_KEY");
        return anthropicKey != null && !anthropicKey.isBlank() && (openaiKey == null || openaiKey.isBlank())
            && (pilotKey == null || pilotKey.isBlank());
    }

    private static boolean isLocalEndpoint(String endpoint) {
        return new ModelSettings.Snapshot(endpoint, "probe", "").isLocalEndpoint();
    }

    private static void requireHttpEndpoint(String endpoint) {
        URI uri;
        try {
            uri = URI.create(endpoint.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("模型端点不是合法 URL：" + endpoint);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        Checks.isTrue("http".equals(scheme) || "https".equals(scheme),
            () -> new IllegalArgumentException("模型端点必须是 http/https 地址：" + endpoint));
        Checks.isTrue(!EndpointSecurity.isCloudMetadataHost(uri.getHost()),
            () -> new IllegalArgumentException("模型端点不能指向云元数据地址"));
    }

    private static Boolean parseOptionalBoolean(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if ("true".equalsIgnoreCase(raw.strip())) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(raw.strip())) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static String firstNonBlank(String... candidates) {
        if (candidates == null) {
            return "";
        }
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate.strip();
            }
        }
        return "";
    }

    @Getter
    private static class ResolvedSettings {

        private final SettingsStore store; // 合并后的内存设置存储
        private final String endpoint; // 最终模型端点
        private final String model; // 最终模型名
        private final String apiKey; // 最终模型密钥
        private final String protocol; // 协议覆写
        private final PermissionMode permissionMode; // 最终权限档位
        private final Boolean sandboxOverride; // 持久化沙箱覆写标记
        private final boolean configured; // 是否具备启动真实代理执行器的完整配置

        private ResolvedSettings(SettingsStore store, String endpoint, String model, String apiKey, String protocol,
            PermissionMode permissionMode, Boolean sandboxOverride, boolean configured) {
            this.store = store;
            this.endpoint = endpoint;
            this.model = model;
            this.apiKey = apiKey;
            this.protocol = protocol;
            this.permissionMode = permissionMode;
            this.sandboxOverride = sandboxOverride;
            this.configured = configured;
        }
    }
}
