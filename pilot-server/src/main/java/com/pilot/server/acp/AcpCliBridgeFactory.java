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

    /** 有可用的模型就接上真实对话，否则仍可用本地会话读写工作区。 */
    static AcpSessionBridge createBridge(AcpCli.Options options, Map<String, String> env, PrintStream err) {
        ResolvedSettings resolved = resolveSettings(options, env, err);
        // 进程本身启用了沙箱时，单个会话不能靠配置把它关掉。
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
        // 选 auto 时沿用模型原有设置，明确指定才替换。
        if (!resolved.getProtocol().isBlank() && !"auto".equals(resolved.getProtocol())) {
            applyProtocolOverride(settings.snapshot(), runtime, resolved.getProtocol());
        }
        AcpAgentPromptExecutor executor = AcpAgentPromptExecutor.fromSettings(settings, runtime,
            options.getWorkspace(), resolved.getPermissionMode(), err);
        return AcpSessionBridge.local(err, executor, sandboxEnabled);
    }

    /** 只换请求协议，别把用户调过的超时、计费和思考参数一起重置。 */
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

    /** 密钥、地址和模型各自按命令行、系统属性、环境变量、已保存设置的顺序取值。 */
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
        // 本机端点可以免密钥，远端还要有密钥才算配齐。
        boolean configured =
            !endpoint.isBlank() && !model.isBlank() && (!apiKey.isBlank() || isLocalEndpoint(endpoint));
        if (configured && store instanceof InMemorySettingsStore memStore) {
            syncMemoryOverrides(memStore, options, env, endpoint, model, apiKey);
        }
        return new ResolvedSettings(store, endpoint, model, apiKey, protocol, permissionMode, sandboxOverride,
            configured);
    }

    /** 把本次启动传入的模型参数写进内存副本，后面按设置读取时才能拿到同一组值。 */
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
        // 没有显式指定就保留原先读到的配置。
        if (!explicitOverride) {
            return;
        }
        store.save("model.endpoint", endpoint);
        store.save("model.name", model);
        store.save("model.api-key", apiKey);
    }

    /** 只借已有的库读一次设置，后续修改留在当前进程。 */
    private static SettingsStore loadPersistedStore(Path workspace, Map<String, String> env, PrintStream err) {
        InMemorySettingsStore memory = new InMemorySettingsStore();
        String storeMode = firstNonBlank(System.getProperty("pilot.store"), env.get("PILOT_STORE"));
        if ("memory".equalsIgnoreCase(storeMode)) {
            return memory;
        }
        // 没有现成的库就用内存配置，别为了启动 ACP 新建一个库。
        Path dbPath = resolveExistingDbPath(workspace, env);
        if (dbPath == null) {
            return memory;
        }
        try (SqliteStore sqlite = SqliteStore.openPooled(dbPath)) {
            copyModelSettings(new JdbcSettingsStore(sqlite), memory);
        } catch (RuntimeException e) {
            err.println("[pilot-acp] 读取持久化设置失败，回退环境配置：" + e.getMessage());
        }
        return memory;
    }

    /** 先取模型和地址，才能拼出这对组合对应的运行参数键。 */
    private static void copyModelSettings(JdbcSettingsStore jdbc, InMemorySettingsStore memory) {
        for (String key : MODEL_SETTING_KEYS) {
            Optional<String> value = jdbc.find(key);
            if (value.isPresent()) memory.save(key, value.get());
        }
        String endpoint = memory.find("model.endpoint").orElse("");
        String model = memory.find("model.name").orElse("");
        if (endpoint.isBlank() || model.isBlank()) return;
        String runtimeKey = "model.runtime." + MeteredModelClient.hash(endpoint.strip() + "\n" + model);
        Optional<String> runtimeJson = jdbc.find(runtimeKey);
        if (runtimeJson.isPresent()) memory.save(runtimeKey, runtimeJson.get());
    }

    /** 先查指定的数据目录，找不到再查工作区自己的 .pilot 目录。 */
    private static Path resolveExistingDbPath(Path workspace, Map<String, String> env) {
        String configuredDir = firstNonBlank(System.getProperty("pilot.data.dir"), env.get("PILOT_DATA_DIR"));
        Path configuredDb = configuredDir.isBlank() ? null
            : Path.of(configuredDir).toAbsolutePath().normalize().resolve("pilot.db");
        if (configuredDb != null && Files.isRegularFile(configuredDb)) return configuredDb;
        if (workspace == null) return null;
        Path workspaceDb = workspace.resolve(".pilot").resolve("pilot.db");
        return Files.isRegularFile(workspaceDb) ? workspaceDb : null;
    }

    /** 权限先看命令行，其次是系统属性、环境变量和保存的设置。 */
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

    /** 从协议和密钥判断是否该用 Anthropic 默认值，多个来源同时配置时不能单凭环境变量猜。 */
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

    /** 只接受 HTTP 或 HTTPS，不能把模型请求发到云主机的元数据地址。 */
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

    /** 没填或不认识时保留“未指定”，避免误当成用户明确关掉了开关。 */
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
