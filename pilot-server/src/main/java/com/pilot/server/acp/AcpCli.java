package com.pilot.server.acp;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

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

import tools.jackson.databind.ObjectMapper;

/**
 * {@code pilot acp} / {@code --acp} 标准 Stdio ACP 命令行入口。
 *
 * <p>不启动 Spring/Tomcat、不占用本地端口；严格将 JSON-RPC 线缆流量保留在 {@code out}，
 * 所有诊断与错误信息全部输出到 {@code err}，防止污染编辑器客户端的协议流。
 */
public final class AcpCli {
    public static final int EXIT_OK = 0;
    public static final int EXIT_ERROR = 1;
    public static final int EXIT_INVALID_ARGS = 2;

    private static final String DEFAULT_OPENAI_ENDPOINT = "https://api.openai.com/v1/chat/completions";
    private static final String DEFAULT_OPENAI_MODEL = "gpt-4o-mini";
    private static final String DEFAULT_ANTHROPIC_ENDPOINT = "https://api.anthropic.com/v1/messages";
    private static final String DEFAULT_ANTHROPIC_MODEL = "claude-sonnet-4-5";
    private static final List<String> MODEL_SETTING_KEYS = List.of("model.endpoint", "model.name", "model.api-key",
        "model.context-tokens", "model.max-output-tokens", "model.child-name", "model.browser-name",
        "model.planning-name", "model.execution-name", "agent.permission-mode", "permission.sandbox-enabled");
    private static final Set<String> VALUE_OPTIONS =
        Set.of("--workspace", "--model", "--endpoint", "--api-key", "--protocol", "--permission-mode");

    record Options(Path workspace, String model, String endpoint, String apiKey, String protocol,
        PermissionMode permissionMode, boolean help) {
        Options(Path workspace, boolean help) {
            this(workspace, "", "", "", "", null, help);
        }
    }

    private record ResolvedSettings(SettingsStore store, String endpoint, String model, String apiKey, String protocol,
        PermissionMode permissionMode, Boolean sandboxOverride, boolean configured) {
    }

    private AcpCli() {
    }

    /** 匹配首参为 {@code acp}，或在 {@code --} 之前任意位置包含 {@code --acp} 的命令行参数。 */
    public static boolean matches(String[] args) {
        if (args == null || args.length == 0) {
            return false;
        }
        if ("acp".equals(args[0])) {
            return true;
        }
        for (String arg : args) {
            if ("--".equals(arg)) {
                return false;
            }
            if ("--acp".equals(arg)) {
                return true;
            }
        }
        return false;
    }

    public static int run(String[] args, InputStream in, PrintStream out, PrintStream err) {
        return run(args, in, out, err, System.getenv());
    }

    static int run(String[] args, InputStream in, PrintStream out, PrintStream err, Map<String, String> env) {
        Options options;
        AcpSessionBridge bridge;
        try {
            options = parseOptions(args);
            if (options.help()) {
                printUsage(out);
                return EXIT_OK;
            }
            if (!Files.isDirectory(options.workspace())) {
                err.println("参数错误：工作区目录不存在：" + options.workspace());
                return EXIT_INVALID_ARGS;
            }
            bridge = createBridge(options, env == null ? Map.of() : env, err);
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            return EXIT_INVALID_ARGS;
        }
        return serveWithBridge(options.workspace(), bridge, in, out, err);
    }

    static int run(String[] args, InputStream in, PrintStream out, PrintStream err,
        Function<PrintStream, AcpSessionBridge> bridgeFactory) {
        Options options;
        try {
            options = parseOptions(args);
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            return EXIT_INVALID_ARGS;
        }
        if (options.help()) {
            printUsage(out);
            return EXIT_OK;
        }
        if (!Files.isDirectory(options.workspace())) {
            err.println("参数错误：工作区目录不存在：" + options.workspace());
            return EXIT_INVALID_ARGS;
        }
        return serveWithBridge(options.workspace(), bridgeFactory.apply(err), in, out, err);
    }

    private static int serveWithBridge(Path workspace, AcpSessionBridge bridge, InputStream in, PrintStream out,
        PrintStream err) {
        AcpServer server = new AcpServer(workspace, bridge, err);
        Thread shutdownHook = new Thread(server::close, "pilot-acp-shutdown");
        boolean hookRegistered = registerShutdownHook(shutdownHook, err);
        try {
            server.serve(in, out);
            return EXIT_OK;
        } catch (IOException | RuntimeException e) {
            err.println("[pilot-acp] 服务异常退出：" + e.getMessage());
            return EXIT_ERROR;
        } finally {
            server.close();
            if (hookRegistered) {
                unregisterShutdownHook(shutdownHook, err);
            }
        }
    }

    static Options parseOptions(String[] args) {
        MutableOptions parsed = new MutableOptions();
        if (args == null) {
            return parsed.toOptions();
        }
        int start = args.length > 0 && "acp".equals(args[0]) ? 1 : 0;
        for (int i = start; i < args.length; i++) {
            String arg = args[i];
            if ("--".equals(arg)) {
                break;
            }
            if ("--acp".equals(arg)) {
                continue;
            }
            if ("-h".equals(arg) || "--help".equals(arg)) {
                parsed.help = true;
                continue;
            }
            i += applyOption(parsed, args, i, arg);
        }
        return parsed.toOptions();
    }

    private static int applyOption(MutableOptions parsed, String[] args, int index, String arg) {
        if ("-C".equals(arg)) {
            parsed.workspace = Path.of(nextArg(args, index, arg)).toAbsolutePath().normalize();
            return 1;
        }
        int eq = arg.indexOf('=');
        String name = eq >= 0 ? arg.substring(0, eq) : arg;
        if (!VALUE_OPTIONS.contains(name)) {
            throw new IllegalArgumentException("不支持的参数：" + arg);
        }
        String value = eq >= 0 ? arg.substring(eq + 1).strip() : nextArg(args, index, name);
        parsed.apply(name, value, arg);
        return eq >= 0 ? 0 : 1;
    }

    private static String nextArg(String[] args, int index, String flag) {
        Checks.isTrue(index + 1 < args.length, () -> new IllegalArgumentException(flag + " 缺少参数值"));
        return args[index + 1].strip();
    }

    private static final class MutableOptions {
        Path workspace = Path.of("").toAbsolutePath().normalize();
        String model = "";
        String endpoint = "";
        String apiKey = "";
        String protocol = "";
        PermissionMode permissionMode;
        boolean help;

        void apply(String name, String value, String rawArg) {
            switch (name) {
                case "--workspace" -> {
                    String dir = Checks.isNotBlank(value, () -> new IllegalArgumentException(rawArg + " 缺少目录参数"));
                    workspace = Path.of(dir).toAbsolutePath().normalize();
                }
                case "--model" -> model = value;
                case "--endpoint" -> endpoint = value;
                case "--api-key" -> apiKey = value;
                case "--protocol" -> protocol = normalizeProtocol(value);
                case "--permission-mode" -> permissionMode = parsePermissionMode(value);
                default -> throw new IllegalArgumentException("不支持的参数：" + rawArg);
            }
        }

        Options toOptions() {
            return new Options(workspace, model, endpoint, apiKey, protocol, permissionMode, help);
        }
    }

    private static AcpSessionBridge createBridge(Options options, Map<String, String> env, PrintStream err) {
        ResolvedSettings resolved = resolveSettings(options, env, err);
        BooleanSupplier sandboxEnabled = resolved.sandboxOverride() != null
            ? () -> OsSandbox.isSandboxEnabled() || resolved.sandboxOverride() : OsSandbox::isSandboxEnabled;
        if (!resolved.configured()) {
            return AcpSessionBridge.local(err, null, sandboxEnabled);
        }
        ModelProperties defaults =
            new ModelProperties(resolved.apiKey(), resolved.endpoint(), resolved.model(), List.of());
        ModelSettings settings = new ModelSettings(defaults, resolved.store());
        ObjectMapper mapper = AcpProtocol.createMapper();
        ModelRuntimeSettings runtime = new ModelRuntimeSettings(resolved.store(), settings, mapper);
        if (!resolved.protocol().isBlank() && !"auto".equals(resolved.protocol())) {
            applyProtocolOverride(settings.snapshot(), runtime, resolved.protocol());
        }
        AcpAgentPromptExecutor executor =
            AcpAgentPromptExecutor.fromSettings(settings, runtime, options.workspace(), resolved.permissionMode(), err);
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

    private static ResolvedSettings resolveSettings(Options options, Map<String, String> env, PrintStream err) {
        SettingsStore store = loadPersistedStore(options.workspace(), env, err);
        String apiKey =
            firstNonBlank(options.apiKey(), System.getProperty("pilot.model.api-key"), env.get("PILOT_MODEL_API_KEY"),
                env.get("OPENAI_API_KEY"), env.get("ANTHROPIC_API_KEY"), store.find("model.api-key").orElse(""));
        String endpoint = firstNonBlank(options.endpoint(), System.getProperty("pilot.model.endpoint"),
            env.get("PILOT_MODEL_ENDPOINT"), env.get("OPENAI_BASE_URL"), env.get("ANTHROPIC_BASE_URL"),
            store.find("model.endpoint").orElse(""));
        String model = firstNonBlank(options.model(), System.getProperty("pilot.model.name"),
            System.getProperty("pilot.model"), env.get("PILOT_MODEL"), env.get("OPENAI_MODEL"),
            env.get("ANTHROPIC_MODEL"), store.find("model.name").orElse(""));
        String rawProtocol = firstNonBlank(options.protocol(), System.getProperty("pilot.model.protocol"),
            env.get("PILOT_MODEL_PROTOCOL"));
        String protocol = rawProtocol.isBlank() ? "" : normalizeProtocol(rawProtocol);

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

        PermissionMode permissionMode = resolvePermissionMode(options.permissionMode(), env, store);
        Boolean sandboxOverride = parseOptionalBoolean(store.find("permission.sandbox-enabled").orElse(""));
        boolean configured =
            !endpoint.isBlank() && !model.isBlank() && (!apiKey.isBlank() || isLocalEndpoint(endpoint));
        if (configured && store instanceof InMemorySettingsStore memStore) {
            syncMemoryOverrides(memStore, options, env, endpoint, model, apiKey);
        }
        return new ResolvedSettings(store, endpoint, model, apiKey, protocol, permissionMode, sandboxOverride,
            configured);
    }

    private static void syncMemoryOverrides(InMemorySettingsStore store, Options options, Map<String, String> env,
        String endpoint, String model, String apiKey) {
        boolean explicitOverride =
            !options.endpoint().isBlank() || !options.model().isBlank() || !options.apiKey().isBlank()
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
        return parsePermissionMode(raw);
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

    static String normalizeProtocol(String raw) {
        String normalized = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "", "auto" -> "auto";
            case "local", "chat-completions", "openai" -> "local";
            case "openai-responses", "responses" -> "openai-responses";
            case "anthropic-messages", "anthropic" -> "anthropic-messages";
            case "gemini-generate-content", "gemini" -> "gemini-generate-content";
            default -> throw new IllegalArgumentException("未知的 --protocol：" + raw
                + "（支持 auto / chat-completions / openai-responses / anthropic-messages / gemini-generate-content）");
        };
    }

    static PermissionMode parsePermissionMode(String raw) {
        String normalized = raw == null ? "" : raw.strip().toUpperCase(Locale.ROOT).replace('-', '_');
        return switch (normalized) {
            case "READ_ONLY", "READONLY", "PLAN" -> PermissionMode.READ_ONLY;
            case "ASK" -> PermissionMode.ASK;
            case "AUTO_EDIT", "AUTOEDIT" -> PermissionMode.AUTO_EDIT;
            case "AUTO", "FULL_AUTO", "FULLAUTO" -> PermissionMode.AUTO;
            default -> throw new IllegalArgumentException(
                "未知的 --permission-mode：" + raw + "（支持 read_only / ask / auto_edit / full_auto）");
        };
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

    private static boolean registerShutdownHook(Thread hook, PrintStream err) {
        try {
            Runtime.getRuntime().addShutdownHook(hook);
            return true;
        } catch (IllegalStateException e) {
            err.println("[pilot-acp] JVM 正在退出，跳过 shutdown hook 注册：" + e.getMessage());
            return false;
        }
    }

    private static void unregisterShutdownHook(Thread hook, PrintStream err) {
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException e) {
            err.println("[pilot-acp] JVM 已进入关闭阶段：" + e.getMessage());
        }
    }

    private static void printUsage(PrintStream out) {
        out.println("Pilot ACP Server（标准 Stdio JSON-RPC 2.0 Agent Client Protocol 服务端）");
        out.println();
        out.println("用法：");
        out.println("  pilot acp [选项]");
        out.println("  java -jar pilot.jar --acp [选项]");
        out.println();
        out.println("选项：");
        out.println("  -C, --workspace <目录>          默认工作区根目录（默认当前目录）");
        out.println("  --model <模型名>                指定模型名称（覆盖环境变量与已保存配置）");
        out.println("  --endpoint <URL>                指定模型端点（支持本机回环免密钥端点）");
        out.println("  --api-key <密钥>                指定模型 API Key");
        out.println(
            "  --protocol <协议>               auto / chat-completions / openai-responses / anthropic-messages / gemini-generate-content");
        out.println("  --permission-mode <档位>        read_only / ask / auto_edit / full_auto（默认 full_auto）");
        out.println("  -h, --help                      显示此帮助信息");
        out.println();
        out.println("协议说明：");
        out.println("  stdin/stdout 专用于 JSON-RPC 2.0 消息（支持 NDJSON 与 Content-Length 帧头）；");
        out.println("  所有诊断日志仅输出到 stderr。");
    }
}
