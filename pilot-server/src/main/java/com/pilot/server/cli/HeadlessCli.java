package com.pilot.server.cli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventType;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.lint.LintGate;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.Cancellation;
import com.pilot.core.model.AnthropicMessagesModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.OpenAiCompatibleModelClient;
import com.pilot.core.model.OpenAiResponsesModelClient;
import com.pilot.core.model.WireModelClient;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.kit.util.Checks;
import com.pilot.server.tool.CoreWorkspaceTools;
import com.pilot.server.workspace.ProjectRulesFile;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Headless 单次批处理 CLI 入口：不启动 Spring/Tomcat、不占用本地端口、不拉起桌面窗口。
 *
 * <p>适用于 CI 流水线、自动化代码审查与脚本调用：
 * <ul>
 *   <li>{@code java -jar pilot.jar exec "检查测试并总结" --workspace=. --output-format=json}</li>
 *   <li>{@code java -jar pilot.jar -p "列出最近改动" --permission-mode=read_only --output-format=stream-json}</li>
 * </ul>
 *
 * <p>退出码约定：0=成功，1=运行失败或 Schema 校验不通过，2=参数或配置无效，3=权限/步数/循环熔断受阻，130=用户中断。
 */
public final class HeadlessCli {
    public static final int EXIT_OK = 0;
    public static final int EXIT_ERROR = 1;
    public static final int EXIT_INVALID_ARGS = 2;
    public static final int EXIT_BLOCKED = 3;
    public static final int EXIT_INTERRUPTED = 130;

    private static final String RUN_RESULT_EVENT = "run.result";
    private static final int MAX_STDIN_BYTES = 1024 * 1024;
    private static final int DEFAULT_MAX_STEPS = 40;
    private static final int MAX_ALLOWED_STEPS = 200;
    private static final int DEFAULT_TIMEOUT_SECONDS = 120;
    private static final int MAX_TIMEOUT_SECONDS = 600;
    private static final Pattern JSON_FENCE = Pattern.compile("(?s)```(?:json)?\\s*(\\{.*\\}|\\[.*\\])\\s*```");
    private static final Set<String> BLOCKED_FAILURE_CODES = Set.of("MAX_STEPS", "NO_PROGRESS", "BLOCKED", "NEED_INPUT",
        "WAITING", "BUDGET_LIMITED", "BUDGET_EXHAUSTED", "VERIFICATION_FAILED", "PERMISSION_DENIED", "USER_DENIED");

    public enum OutputFormat {
        TEXT, JSON, STREAM_JSON
    }

    public record Options(String prompt, Path workspace, String model, String endpoint, String apiKey, String protocol,
        PermissionMode permissionMode, int maxSteps, int timeoutSeconds, OutputFormat outputFormat, String jsonSchema,
        boolean completionChecks, boolean help) {
    }

    private HeadlessCli() {
    }

    /** 判断命令行参数是否应进入 CLI 模式（单次批处理或交互式可恢复 REPL，避免启动 Web 服务）。 */
    public static boolean matches(String[] args) {
        if (args == null || args.length == 0) {
            return false;
        }
        if (InteractiveCliRepl.matches(args)) {
            return true;
        }
        String first = args[0];
        if ("exec".equals(first) || "--help".equals(first) || "-h".equals(first)) {
            return true;
        }
        for (String arg : args) {
            if ("-p".equals(arg) || "--prompt".equals(arg) || arg.startsWith("--prompt=")) {
                return true;
            }
        }
        return false;
    }

    public static int run(String[] args, InputStream in, PrintStream out, PrintStream err) {
        return run(args, in, out, err, System.getenv(), HeadlessCli::defaultModelClient);
    }

    static int run(String[] args, InputStream in, PrintStream out, PrintStream err, Map<String, String> env,
        Function<Options, ModelClient> clientFactory) {
        if (InteractiveCliRepl.matches(args)) {
            return InteractiveCliRepl.run(args, in, out, err, env, clientFactory);
        }
        ObjectMapper mapper = JsonMapper.builder().build();
        Options options;
        try {
            options = parseOptions(args, in, env);
        } catch (IllegalArgumentException | IOException e) {
            err.println("参数错误：" + e.getMessage());
            return EXIT_INVALID_ARGS;
        }
        if (options.help()) {
            printUsage(out);
            return EXIT_OK;
        }
        if (options.prompt().isBlank()) {
            err.println("参数错误：缺少任务提示词（使用 -p/--prompt、位置参数或 --stdin）");
            return EXIT_INVALID_ARGS;
        }
        if (!Files.isDirectory(options.workspace())) {
            err.println("参数错误：工作区目录不存在：" + options.workspace());
            return EXIT_INVALID_ARGS;
        }
        JsonNode schemaNode = null;
        if (options.jsonSchema() != null && !options.jsonSchema().isBlank()) {
            try {
                schemaNode = loadSchema(options.jsonSchema(), mapper);
            } catch (IOException | RuntimeException e) {
                err.println("参数错误：无法解析 --json-schema：" + e.getMessage());
                return EXIT_INVALID_ARGS;
            }
        }
        ModelClient client;
        try {
            client = clientFactory.apply(options);
        } catch (IllegalArgumentException | IllegalStateException e) {
            err.println("模型配置无效：" + e.getMessage());
            return EXIT_INVALID_ARGS;
        }

        long startedAt = System.nanoTime();
        ToolRegistry tools = CoreWorkspaceTools.headless(options.workspace());
        String systemPrompt = buildSystemPrompt(options.workspace(), options.jsonSchema(), tools.names());
        AgentLoop.Config config =
            new AgentLoop.Config(options.maxSteps(), 0, 3, systemPrompt, List::of, 120_000, options.completionChecks());
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Cancellation cancellation = cancelled::get;
        Thread shutdownHook = new Thread(() -> cancelled.set(true), "pilot-headless-shutdown");
        boolean hookRegistered = false;
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
            hookRegistered = true;
        } catch (IllegalStateException ignored) {
            // JVM 正在退出时忽略 hook 注册
        }

        AgentLoop loop =
            new AgentLoop(client, tools, new PolicyPermissionGate(options.permissionMode()), ApprovalBroker.denyAll(),
                config, cancellation).withSelfReview(false).withQualityWorkspace(options.workspace())
                .withReadOnlySession(options.permissionMode() == PermissionMode.READ_ONLY).withLintGate(
                    options.completionChecks() ? LintGate.enabled().withShallowChecks(false) : LintGate.disabled());
        AtomicReference<RunUsageUpdated> latestUsage = new AtomicReference<>();

        if (options.outputFormat() == OutputFormat.STREAM_JSON) {
            writeJsonLine(out, mapper,
                Map.of("type", EventType.RUN_STARTED.wireName(), "timestamp", Instant.now().toString(), "workspace",
                    options.workspace().toString(), "model", options.model() == null ? "" : options.model(),
                    "permissionMode", options.permissionMode().name()));
        }

        AgentLoop.Result result;
        try {
            String effectivePrompt = options.prompt();
            if (schemaNode != null) {
                effectivePrompt = effectivePrompt + "\n\n[输出格式约束] 最终回复必须且仅输出符合以下 JSON Schema 的合法 JSON，不要附带额外解释：\n"
                    + mapper.writeValueAsString(schemaNode);
            }
            result =
                loop.run(effectivePrompt, List.of(), event -> handleEvent(event, options, mapper, out, latestUsage));
        } catch (RuntimeException e) {
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
            emitFailure(options, mapper, out, err, "EXECUTION_ERROR",
                e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), durationMs);
            return EXIT_ERROR;
        } finally {
            if (hookRegistered) {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException ignored) {
                    // JVM 已进入关闭阶段
                }
            }
        }

        long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
        String finalText = result.finalText() == null ? "" : result.finalText();
        JsonNode structuredOutput = null;
        String schemaError = null;
        if (!result.failed() && schemaNode != null) {
            try {
                structuredOutput = extractAndValidateJson(finalText, schemaNode, mapper);
            } catch (IllegalArgumentException e) {
                schemaError = e.getMessage();
            }
        }

        int exitCode = classifyExitCode(result, schemaError);
        boolean ok = exitCode == EXIT_OK;
        String effectiveFailure =
            result.failed() ? result.failureCode() : (schemaError != null ? "SCHEMA_INVALID" : null);
        String effectiveError = schemaError != null ? schemaError : (result.failed() ? finalText : "");

        switch (options.outputFormat()) {
            case TEXT -> {
                if (ok) {
                    out.println(finalText);
                } else {
                    if (!finalText.isBlank()) {
                        out.println(finalText);
                    }
                    err.println("执行未成功（" + effectiveFailure + "）：" + effectiveError);
                }
            }
            case JSON -> {
                Map<String, Object> payload = buildResultPayload(options, result, ok, exitCode, effectiveFailure,
                    effectiveError, structuredOutput, latestUsage.get(), durationMs);
                writeJsonLine(out, mapper, payload);
            }
            case STREAM_JSON -> {
                Map<String, Object> payload = buildResultPayload(options, result, ok, exitCode, effectiveFailure,
                    effectiveError, structuredOutput, latestUsage.get(), durationMs);
                payload.put("type", RUN_RESULT_EVENT);
                writeJsonLine(out, mapper, payload);
            }
        }
        return exitCode;
    }

    private static void handleEvent(SessionEvent event, Options options, ObjectMapper mapper, PrintStream out,
        AtomicReference<RunUsageUpdated> latestUsage) {
        if (event instanceof RunUsageUpdated usage) {
            latestUsage.set(usage);
        }
        if (options.outputFormat() != OutputFormat.STREAM_JSON) {
            return;
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("type", event.type().wireName());
        line.put("timestamp", Instant.now().toString());
        if (event instanceof AssistantBlockEvent block && block.settled() && !block.isAborted()
            && block.kind() == AssistantBlockKind.TEXT) {
            line.put("blockId", block.blockId());
            line.put("text", block.text() == null ? "" : block.text());
            if (block.phase() != null) {
                line.put("phase", block.phase().wireName());
            }
        } else if (event instanceof ToolStarted started) {
            line.put("callId", started.callId());
            line.put("name", started.name());
            line.put("args", started.summary());
        } else if (event instanceof ToolCompleted completed) {
            line.put("callId", completed.callId());
            line.put("summary", completed.resultSummary());
            line.put("latencyMs", completed.latencyMs());
        } else if (event instanceof RunUsageUpdated usage) {
            line.put("inputTokens", usage.inputTokens());
            line.put("outputTokens", usage.outputTokens());
            line.put("totalTokens", usage.inputTokens() + usage.outputTokens());
        } else {
            return;
        }
        writeJsonLine(out, mapper, line);
    }

    private static Map<String, Object> buildResultPayload(Options options, AgentLoop.Result result, boolean ok,
        int exitCode, String failureCode, String errorMessage, JsonNode structuredOutput, RunUsageUpdated usage,
        long durationMs) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", ok);
        payload.put("exitCode", exitCode);
        payload.put("outcome", result.outcome().name());
        if (failureCode != null) {
            payload.put("failureCode", failureCode);
        }
        if (errorMessage != null && !errorMessage.isBlank() && !ok) {
            payload.put("error", errorMessage);
        }
        payload.put("finalText", result.finalText() == null ? "" : result.finalText());
        if (structuredOutput != null) {
            payload.put("structuredOutput", structuredOutput);
        }
        payload.put("changedFiles", result.changedFiles());
        payload.put("checks", result.checks());
        payload.put("workspace", options.workspace().toString());
        payload.put("model", options.model() == null ? "" : options.model());
        payload.put("permissionMode", options.permissionMode().name());
        payload.put("durationMs", durationMs);
        if (usage != null) {
            payload.put("usage", Map.of("inputTokens", usage.inputTokens(), "outputTokens", usage.outputTokens(),
                "totalTokens", usage.inputTokens() + usage.outputTokens()));
        }
        return payload;
    }

    private static void emitFailure(Options options, ObjectMapper mapper, PrintStream out, PrintStream err, String code,
        String message, long durationMs) {
        if (options.outputFormat() == OutputFormat.TEXT) {
            err.println("执行异常（" + code + "）：" + message);
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        if (options.outputFormat() == OutputFormat.STREAM_JSON) {
            payload.put("type", RUN_RESULT_EVENT);
        }
        payload.put("ok", false);
        payload.put("exitCode", EXIT_ERROR);
        payload.put("failureCode", code);
        payload.put("error", message);
        payload.put("durationMs", durationMs);
        writeJsonLine(out, mapper, payload);
    }

    private static int classifyExitCode(AgentLoop.Result result, String schemaError) {
        if (schemaError != null) {
            return EXIT_ERROR;
        }
        if (!result.failed()) {
            return EXIT_OK;
        }
        String code = result.failureCode();
        if ("CANCELLED".equals(code)) {
            return EXIT_INTERRUPTED;
        }
        if (BLOCKED_FAILURE_CODES.contains(code)) {
            return EXIT_BLOCKED;
        }
        return EXIT_ERROR;
    }

    static Options parseOptions(String[] args, InputStream in, Map<String, String> env) throws IOException {
        int start = args.length > 0 && "exec".equals(args[0]) ? 1 : 0;
        String prompt = null;
        boolean readStdin = false;
        Path workspace = Path.of("").toAbsolutePath().normalize();
        String model = firstNonBlank(env.get("PILOT_MODEL"), env.get("OPENAI_MODEL"), env.get("ANTHROPIC_MODEL"));
        String endpoint =
            firstNonBlank(env.get("PILOT_MODEL_ENDPOINT"), env.get("OPENAI_BASE_URL"), env.get("ANTHROPIC_BASE_URL"));
        String apiKey =
            firstNonBlank(env.get("PILOT_MODEL_API_KEY"), env.get("OPENAI_API_KEY"), env.get("ANTHROPIC_API_KEY"));
        String protocol = firstNonBlank(env.get("PILOT_MODEL_PROTOCOL"), "auto");
        PermissionMode permissionMode = PermissionMode.READ_ONLY;
        int maxSteps = DEFAULT_MAX_STEPS;
        int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        OutputFormat format = OutputFormat.TEXT;
        String jsonSchema = null;
        boolean completionChecks = false;
        boolean help = false;
        List<String> positionals = new ArrayList<>();

        for (int i = start; i < args.length; i++) {
            String arg = args[i];
            if ("-h".equals(arg) || "--help".equals(arg) || ("help".equals(arg) && start == 1 && i == 1)) {
                help = true;
                continue;
            }
            if ("--stdin".equals(arg)) {
                readStdin = true;
                continue;
            }
            if ("--completion-checks".equals(arg)) {
                completionChecks = true;
                continue;
            }
            if ("--no-completion-checks".equals(arg)) {
                completionChecks = false;
                continue;
            }
            if ("-p".equals(arg) || "--prompt".equals(arg)) {
                prompt = nextValue(args, ++i, arg);
                continue;
            }
            if (arg.startsWith("--prompt=")) {
                prompt = arg.substring("--prompt=".length());
                continue;
            }
            if ("-C".equals(arg) || "--workspace".equals(arg)) {
                workspace = Path.of(nextValue(args, ++i, arg)).toAbsolutePath().normalize();
                continue;
            }
            if (arg.startsWith("--workspace=")) {
                workspace = Path.of(arg.substring("--workspace=".length())).toAbsolutePath().normalize();
                continue;
            }
            if ("--model".equals(arg)) {
                model = nextValue(args, ++i, arg);
                continue;
            }
            if (arg.startsWith("--model=")) {
                model = arg.substring("--model=".length());
                continue;
            }
            if ("--endpoint".equals(arg)) {
                endpoint = nextValue(args, ++i, arg);
                continue;
            }
            if (arg.startsWith("--endpoint=")) {
                endpoint = arg.substring("--endpoint=".length());
                continue;
            }
            if ("--api-key".equals(arg)) {
                apiKey = nextValue(args, ++i, arg);
                continue;
            }
            if (arg.startsWith("--api-key=")) {
                apiKey = arg.substring("--api-key=".length());
                continue;
            }
            if ("--protocol".equals(arg)) {
                protocol = nextValue(args, ++i, arg);
                continue;
            }
            if (arg.startsWith("--protocol=")) {
                protocol = arg.substring("--protocol=".length());
                continue;
            }
            if ("--permission-mode".equals(arg)) {
                permissionMode = parsePermissionMode(nextValue(args, ++i, arg));
                continue;
            }
            if (arg.startsWith("--permission-mode=")) {
                permissionMode = parsePermissionMode(arg.substring("--permission-mode=".length()));
                continue;
            }
            if ("--max-steps".equals(arg)) {
                maxSteps = parseBoundedInt(nextValue(args, ++i, arg), 1, MAX_ALLOWED_STEPS, "--max-steps");
                continue;
            }
            if (arg.startsWith("--max-steps=")) {
                maxSteps = parseBoundedInt(arg.substring("--max-steps=".length()), 1, MAX_ALLOWED_STEPS, "--max-steps");
                continue;
            }
            if ("--timeout-seconds".equals(arg)) {
                timeoutSeconds =
                    parseBoundedInt(nextValue(args, ++i, arg), 5, MAX_TIMEOUT_SECONDS, "--timeout-seconds");
                continue;
            }
            if (arg.startsWith("--timeout-seconds=")) {
                timeoutSeconds = parseBoundedInt(arg.substring("--timeout-seconds=".length()), 5, MAX_TIMEOUT_SECONDS,
                    "--timeout-seconds");
                continue;
            }
            if ("--output-format".equals(arg)) {
                format = parseOutputFormat(nextValue(args, ++i, arg));
                continue;
            }
            if (arg.startsWith("--output-format=")) {
                format = parseOutputFormat(arg.substring("--output-format=".length()));
                continue;
            }
            if ("--json-schema".equals(arg)) {
                jsonSchema = nextValue(args, ++i, arg);
                continue;
            }
            if (arg.startsWith("--json-schema=")) {
                jsonSchema = arg.substring("--json-schema=".length());
                continue;
            }
            Checks.isTrue(!arg.startsWith("-") || "-".equals(arg), () -> new IllegalArgumentException("不支持的参数：" + arg));
            positionals.add(arg);
        }

        if (prompt == null && !positionals.isEmpty()) {
            prompt = String.join(" ", positionals);
        }
        if ("-".equals(prompt)) {
            prompt = "";
            readStdin = true;
        }
        if (readStdin && in != null) {
            String stdinText = readBoundedStdin(in).strip();
            if (!stdinText.isEmpty()) {
                prompt = (prompt == null || prompt.isBlank()) ? stdinText : prompt + "\n\n" + stdinText;
            }
        }
        return new Options(prompt == null ? "" : prompt.strip(), workspace, model, endpoint, apiKey, protocol,
            permissionMode, maxSteps, timeoutSeconds, format, jsonSchema, completionChecks, help);
    }

    static String nextValue(String[] args, int index, String flag) {
        Checks.isTrue(index < args.length, () -> new IllegalArgumentException(flag + " 缺少参数值"));
        return args[index];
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

    private static OutputFormat parseOutputFormat(String raw) {
        String normalized = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "text" -> OutputFormat.TEXT;
            case "json" -> OutputFormat.JSON;
            case "stream-json", "stream_json", "ndjson" -> OutputFormat.STREAM_JSON;
            default ->
                throw new IllegalArgumentException("未知的 --output-format：" + raw + "（支持 text / json / stream-json）");
        };
    }

    static int parseBoundedInt(String raw, int min, int max, String flag) {
        try {
            int value = Integer.parseInt(raw.strip());
            Checks.isTrue(value >= min && value <= max,
                () -> new IllegalArgumentException(flag + " 必须在 " + min + " 到 " + max + " 之间"));
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(flag + " 必须是整数：" + raw);
        }
    }

    private static String readBoundedStdin(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(chunk)) != -1) {
            int take = Math.min(n, MAX_STDIN_BYTES - total);
            if (take > 0) {
                buffer.write(chunk, 0, take);
                total += take;
            }
            if (total >= MAX_STDIN_BYTES) {
                break;
            }
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    static ModelClient defaultModelClient(Options options) {
        String endpointRaw = Checks.isNotBlank(options.endpoint(),
            () -> new IllegalArgumentException("缺少模型端点（请传 --endpoint 或设置 PILOT_MODEL_ENDPOINT / OPENAI_BASE_URL）"));
        String modelName = Checks.isNotBlank(options.model(),
            () -> new IllegalArgumentException("缺少模型名称（请传 --model 或设置 PILOT_MODEL / OPENAI_MODEL）"));
        URI endpoint = URI.create(endpointRaw);
        String apiKey = options.apiKey() == null ? "" : options.apiKey().strip();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        ObjectMapper mapper = JsonMapper.builder().build();
        Duration timeout = Duration.ofSeconds(options.timeoutSeconds());
        String proto = options.protocol() == null ? "auto" : options.protocol().strip().toLowerCase(Locale.ROOT);
        String lowerEndpoint = endpoint.toString().toLowerCase(Locale.ROOT);
        if ("gemini-generate-content".equals(proto) || "gemini".equals(proto)
            || ("auto".equals(proto) && (lowerEndpoint.contains("generativelanguage.googleapis.com")
                || lowerEndpoint.contains(":generatecontent") || lowerEndpoint.contains(":streamgeneratecontent")))) {
            return WireModelClient.gemini(http, mapper, endpoint, apiKey, modelName, timeout)
                .withProfile(ModelProfile.resolve(endpoint, modelName, ModelProfile.PROVIDER_GEMINI, ModelProfile.AUTO,
                    "", null, null, ModelProfile.COMPACTION_SHORT, null));
        }
        if ("anthropic-messages".equals(proto) || "anthropic".equals(proto)
            || ("auto".equals(proto) && (lowerEndpoint.contains("anthropic") || lowerEndpoint.endsWith("/messages")))) {
            return new AnthropicMessagesModelClient(http, mapper, endpoint, apiKey, modelName, timeout,
                ModelProfile.generic(), Set.of());
        }
        if ("openai-responses".equals(proto) || "responses".equals(proto)
            || ("auto".equals(proto) && lowerEndpoint.endsWith("/responses"))) {
            return new OpenAiResponsesModelClient(http, mapper, endpoint, apiKey, modelName, timeout,
                ModelProfile.generic(), Set.of());
        }
        Checks.isTrue("auto".equals(proto) || "chat-completions".equals(proto) || "openai".equals(proto),
            () -> new IllegalArgumentException("未知的 --protocol：" + options.protocol()
                + "（支持 auto / chat-completions / openai-responses / anthropic-messages / gemini-generate-content）"));
        return new OpenAiCompatibleModelClient(http, mapper, endpoint, apiKey, modelName, timeout);
    }

    private static String buildSystemPrompt(Path workspace, String jsonSchema, Set<String> toolNames) {
        Map<String, String> vars = new LinkedHashMap<>(PromptLibrary.environment(workspace.toString()));
        vars.put("skills", "");
        String basePrompt = PromptLibrary.standard().system(vars, toolNames);
        StringBuilder out = new StringBuilder(basePrompt);
        out.append("\n\n[Headless CLI 模式]\n").append("当前运行在无界面的单次批处理模式（工作区：").append(workspace).append("）。\n")
            .append("不要向用户追问或等待交互审批（无需调用 classify_request / request_plan_approval）；直接基于工作区证据完成任务并给出简洁准确的结果。");
        String rulesSection = readProjectRulesSection(workspace);
        if (!rulesSection.isEmpty()) {
            out.append(rulesSection);
        }
        if (jsonSchema != null && !jsonSchema.isBlank()) {
            out.append("\n\n[结构化 JSON 输出]\n最终回复只输出合法 JSON，不要包含 Markdown 解释文本。");
        }
        return out.toString();
    }

    static String readProjectRulesSection(Path workspace) {
        try {
            ProjectRulesFile.Preview preview = ProjectRulesFile.read(ProjectRulesFile.path(workspace));
            String rules = preview.text().strip();
            if (rules.isEmpty()) {
                return "";
            }
            String suffix = preview.truncated() ? "\n…（约定文件过长，已截断）" : "";
            return "\n\n[项目约定 AGENTS.md]\n" + rules + suffix;
        } catch (IOException e) {
            return "";
        }
    }

    private static JsonNode loadSchema(String raw, ObjectMapper mapper) throws IOException {
        String content = raw.strip();
        if (content.startsWith("@")) {
            Path file = Path.of(content.substring(1).strip());
            content = Files.readString(file, StandardCharsets.UTF_8);
        }
        JsonNode node = mapper.readTree(content);
        Checks.isTrue(node != null && node.isObject(), () -> new IllegalArgumentException("JSON Schema 必须是 JSON 对象"));
        return node;
    }

    static JsonNode extractAndValidateJson(String text, JsonNode schema, ObjectMapper mapper) {
        String candidate = text == null ? "" : text.strip();
        Matcher fence = JSON_FENCE.matcher(candidate);
        if (fence.find()) {
            candidate = fence.group(1).strip();
        }
        JsonNode parsed;
        try {
            parsed = mapper.readTree(candidate);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("模型最终输出不是合法 JSON：" + e.getMessage());
        }
        Checks.isNotNull(parsed, () -> new IllegalArgumentException("模型最终输出为空，无法满足 JSON Schema"));
        validateNode(parsed, schema, "$");
        return parsed;
    }

    private static void validateNode(JsonNode value, JsonNode schema, String path) {
        if (schema == null || !schema.isObject()) {
            return;
        }
        JsonNode typeNode = schema.get("type");
        if (typeNode != null && typeNode.isTextual()) {
            String expected = typeNode.asText();
            boolean ok = switch (expected) {
                case "object" -> value.isObject();
                case "array" -> value.isArray();
                case "string" -> value.isTextual();
                case "integer" -> value.isIntegralNumber();
                case "number" -> value.isNumber();
                case "boolean" -> value.isBoolean();
                case "null" -> value.isNull();
                default -> true;
            };
            Checks.isTrue(ok,
                () -> new IllegalArgumentException(path + " 期望类型 " + expected + "，实际为 " + value.getNodeType()));
        }
        if (value.isObject()) {
            JsonNode required = schema.get("required");
            if (required != null && required.isArray()) {
                for (JsonNode req : required) {
                    String key = req.asText("");
                    Checks.isTrue(key.isEmpty() || value.has(key),
                        () -> new IllegalArgumentException(path + " 缺少必填字段：" + key));
                }
            }
            JsonNode props = schema.get("properties");
            if (props != null && props.isObject()) {
                for (String key : props.propertyNames()) {
                    if (value.has(key)) {
                        validateNode(value.get(key), props.get(key), path + "." + key);
                    }
                }
            }
        }
        if (value.isArray() && schema.has("items")) {
            JsonNode itemSchema = schema.get("items");
            for (int i = 0; i < value.size(); i++) {
                validateNode(value.get(i), itemSchema, path + "[" + i + "]");
            }
        }
    }

    private static void writeJsonLine(PrintStream out, ObjectMapper mapper, Object value) {
        out.println(mapper.writeValueAsString(value));
        out.flush();
    }

    static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate.strip();
            }
        }
        return "";
    }

    static void printUsage(PrintStream out) {
        out.println("Pilot Headless CLI（无界面批处理 & 交互式可恢复会话模式，不启动 HTTP 端口与桌面窗口）");
        out.println();
        out.println("用法：");
        out.println("  java -jar pilot.jar exec [选项] \"任务提示词\"");
        out.println("  java -jar pilot.jar -p \"任务提示词\" [选项]");
        out.println("  java -jar pilot.jar repl [选项]                  启动多轮交互式可恢复 REPL");
        out.println("  java -jar pilot.jar acp [选项]                   启动 Stdio ACP（Agent Client Protocol）服务端");
        out.println("  java -jar pilot.jar --resume <id|latest> [选项]  恢复指定或最近一次 CLI 会话");
        out.println("  java -jar pilot.jar --list-sessions [选项]       列出当前工作区已保存的 CLI 会话");
        out.println();
        out.println("常用选项：");
        out.println("  -p, --prompt <文本>             任务提示词（传 - 表示从标准输入读取）");
        out.println("  --stdin                         从标准输入读取附加/全部提示词");
        out.println("  -C, --workspace <目录>          工作区根目录（默认当前目录）");
        out.println("  --model <名称>                  模型名（默认读 PILOT_MODEL / OPENAI_MODEL）");
        out.println("  --endpoint <URL>                模型端点（默认读 PILOT_MODEL_ENDPOINT / OPENAI_BASE_URL）");
        out.println("  --api-key <密钥>                API 密钥（默认读 PILOT_MODEL_API_KEY / OPENAI_API_KEY）");
        out.println("  --protocol <类型>               auto | chat-completions | openai-responses | anthropic-messages");
        out.println(
            "  --permission-mode <档位>        read_only | ask | auto_edit | full_auto（exec 默认 read_only，repl 默认 ask）");
        out.println("  --max-steps <数量>              单轮最大执行步数（exec 默认 40 上限 200；repl 默认 100 上限 500）");
        out.println("  --timeout-seconds <秒>          单次模型请求超时（exec 默认 120 上限 600；repl 会话总时长不限）");
        out.println("  --output-format <格式>          text（默认）| json | stream-json");
        out.println("  --json-schema <JSON|@文件>      要求最终回复输出并校验指定 JSON Schema");
        out.println("  --completion-checks             开启严格收尾门禁校验（默认关闭）");
        out.println("  --no-completion-checks          关闭严格收尾门禁校验（默认，兼容既有脚本）");
        out.println("  --resume <id|latest>            恢复历史交互会话并载入多轮上下文");
        out.println("  --list-sessions                 列出当前工作区的历史交互会话");
        out.println("  -h, --help                      显示此帮助信息");
        out.println();
        out.println("退出码：0=成功，1=运行/Schema 失败，2=参数/配置错误，3=权限或步数受阻，130=中断");
    }
}
