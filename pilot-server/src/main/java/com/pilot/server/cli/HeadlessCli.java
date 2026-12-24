package com.pilot.server.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.lint.LintGate;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.Cancellation;
import com.pilot.core.model.ModelClient;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.server.tool.CoreWorkspaceTools;
import com.pilot.server.workspace.ProjectRulesFile;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Headless 单次批处理 CLI 入口：不启动 Spring/Tomcat、不占用本地端口、不拉起桌面窗口。
 * 退出码约定：0=成功，1=运行失败或 Schema 校验不通过，2=参数或配置无效，3=权限/步数/循环熔断受阻，130=用户中断。
 */
public final class HeadlessCli {

    public static final int EXIT_OK = 0; // 执行成功
    public static final int EXIT_ERROR = 1; // 运行异常或 Schema 校验失败
    public static final int EXIT_INVALID_ARGS = 2; // 命令行参数或模型配置无效
    public static final int EXIT_BLOCKED = 3; // 权限、步数或循环熔断受阻
    public static final int EXIT_INTERRUPTED = 130; // 用户中断执行

    private static final Set<String> BLOCKED_FAILURE_CODES = Set.of("MAX_STEPS", "NO_PROGRESS", "BLOCKED", "NEED_INPUT",
        "WAITING", "BUDGET_LIMITED", "BUDGET_EXHAUSTED", "VERIFICATION_FAILED", "PERMISSION_DENIED", "USER_DENIED"); // 映射至退出码 3 的受阻失败码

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
        // 允许省略 exec，只传提示词选项也能直接跑一次任务。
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

    /** 交互会话单独处理，单次执行则把结果和退出码一起交给调用脚本。 */
    static int run(String[] args, InputStream in, PrintStream out, PrintStream err, Map<String, String> env,
        Function<Options, ModelClient> clientFactory) {
        if (InteractiveCliRepl.matches(args)) {
            return InteractiveCliRepl.run(args, in, out, err, env, clientFactory);
        }

        // 1. 解析并校验参数、工作区、JSON Schema 与模型客户端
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
        // 先确认输出格式能解析，免得模型跑完才发现用户给的约束有误。
        JsonNode schemaNode;
        try {
            schemaNode = loadOptionalSchema(options.jsonSchema(), mapper);
        } catch (IOException | RuntimeException e) {
            err.println("参数错误：无法解析 --json-schema：" + e.getMessage());
            return EXIT_INVALID_ARGS;
        }
        ModelClient client;
        try {
            client = clientFactory.apply(options);
        } catch (IllegalArgumentException | IllegalStateException e) {
            err.println("模型配置无效：" + e.getMessage());
            return EXIT_INVALID_ARGS;
        }

        // 2. 装配工具表、AgentLoop 与退出中断钩子
        long startedAt = System.nanoTime();
        ToolRegistry tools = CoreWorkspaceTools.headless(options.workspace());
        String systemPrompt = buildSystemPrompt(options.workspace(), options.jsonSchema(), tools.names());
        AgentLoop.Config config =
            new AgentLoop.Config(options.maxSteps(), 0, 3, systemPrompt, List::of, 120_000, options.completionChecks());
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Cancellation cancellation = cancelled::get;
        Thread shutdownHook = new Thread(() -> cancelled.set(true), "pilot-headless-shutdown");
        boolean hookRegistered = registerShutdownHook(shutdownHook);

        // 批处理没有人守在终端前，遇到必须点确认的操作就拒绝。
        AgentLoop loop =
            new AgentLoop(client, tools, new PolicyPermissionGate(options.permissionMode()), ApprovalBroker.denyAll(),
                config, cancellation).withSelfReview(false).withQualityWorkspace(options.workspace())
                .withScopedRules(paths -> ProjectRulesFile.scoped(options.workspace(), paths, PromptLibrary.standard()))
                .withReadOnlySession(options.permissionMode() == PermissionMode.READ_ONLY).withLintGate(
                    options.completionChecks() ? LintGate.enabled().withShallowChecks(false) : LintGate.disabled());
        AtomicReference<RunUsageUpdated> latestUsage = new AtomicReference<>();

        HeadlessOutputFormatter.emitRunStarted(out, mapper, options);

        // 3. 执行单次批处理并处理异常与退出清理
        AgentLoop.Result result;
        try {
            String effectivePrompt = options.prompt();
            if (schemaNode != null) {
                effectivePrompt = effectivePrompt + "\n\n[输出格式约束] 最终回复必须且仅输出符合以下 JSON Schema 的合法 JSON，不要附带额外解释：\n"
                    + mapper.writeValueAsString(schemaNode);
            }
            result = loop.run(effectivePrompt, List.of(),
                event -> HeadlessOutputFormatter.handleEvent(event, options, mapper, out, latestUsage));
        } catch (RuntimeException e) {
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
            HeadlessOutputFormatter.emitFailure(options, mapper, out, err, "EXECUTION_ERROR",
                e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), durationMs);
            return EXIT_ERROR;
        } finally {
            unregisterShutdownHook(hookRegistered, shutdownHook);
        }

        // 4. 校验结构化输出、映射退出码并按目标格式输出结果
        long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
        String finalText = result.finalText() == null ? "" : result.finalText();
        SchemaCheck schemaCheck = checkStructuredOutput(result, finalText, schemaNode, mapper);
        JsonNode structuredOutput = schemaCheck.output;
        String schemaError = schemaCheck.error;

        int exitCode = classifyExitCode(result, schemaError);
        String effectiveFailure =
            result.failed() ? result.failureCode() : (schemaError != null ? "SCHEMA_INVALID" : null);
        String effectiveError = schemaError != null ? schemaError : (result.failed() ? finalText : "");
        HeadlessOutputFormatter.emitResult(options, result, exitCode, effectiveFailure, effectiveError,
            structuredOutput, latestUsage.get(), durationMs, mapper, out, err);
        return exitCode;
    }

    private static JsonNode loadOptionalSchema(String rawSchema, ObjectMapper mapper) throws IOException {
        if (rawSchema == null || rawSchema.isBlank()) return null;
        return HeadlessOutputFormatter.loadSchema(rawSchema, mapper);
    }

    /** 执行本身失败时保留原始原因，别再拿错误消息去校验 JSON。 */
    private static SchemaCheck checkStructuredOutput(AgentLoop.Result result, String finalText, JsonNode schemaNode,
        ObjectMapper mapper) {
        if (result.failed() || schemaNode == null) return SchemaCheck.NONE;
        try {
            return new SchemaCheck(extractAndValidateJson(finalText, schemaNode, mapper), null);
        } catch (IllegalArgumentException e) {
            return new SchemaCheck(null, e.getMessage());
        }
    }

    private static class SchemaCheck {
        private static final SchemaCheck NONE = new SchemaCheck(null, null); // 无需校验占位结果

        private final JsonNode output; // 校验通过后的结构化 JSON 节点
        private final String error; // 校验失败原因（通过时为 null）

        SchemaCheck(JsonNode output, String error) {
            this.output = output;
            this.error = error;
        }
    }

    static Options parseOptions(String[] args, InputStream in, Map<String, String> env) throws IOException {
        return CliOptionParser.parseHeadlessOptions(args, in, env);
    }

    static String nextValue(String[] args, int index, String flag) {
        return CliOptionParser.nextValue(args, index, flag);
    }

    static PermissionMode parsePermissionMode(String raw) {
        return CliOptionParser.parsePermissionMode(raw);
    }

    static int parseBoundedInt(String raw, int min, int max, String flag) {
        return CliOptionParser.parseBoundedInt(raw, min, max, flag);
    }

    static ModelClient defaultModelClient(Options options) {
        return CliOptionParser.defaultModelClient(options);
    }

    static String readProjectRulesSection(Path workspace) {
        String loaded = ProjectRulesFile.loadLayered(workspace, PromptLibrary.standard());
        return loaded.isEmpty() ? "" : "\n\n" + loaded;
    }

    static JsonNode extractAndValidateJson(String text, JsonNode schema, ObjectMapper mapper) {
        return HeadlessOutputFormatter.extractAndValidateJson(text, schema, mapper);
    }

    static String firstNonBlank(String... candidates) {
        return CliOptionParser.firstNonBlank(candidates);
    }

    static void printUsage(PrintStream out) {
        CliOptionParser.printUsage(out);
    }

    /** 让脚本能分清任务失败、被权限挡住和用户中断。 */
    private static int classifyExitCode(AgentLoop.Result result, String schemaError) {
        // 即使模型正常答完，结果不符合约定格式也算失败。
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

    /** 批处理只有一次输入机会，得提前说明不能停下来追问。 */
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
        // 用户要求结构化结果时，额外的解释文字会让下游无法直接解析。
        if (jsonSchema != null && !jsonSchema.isBlank()) {
            out.append("\n\n[结构化 JSON 输出]\n最终回复只输出合法 JSON，不要包含 Markdown 解释文本。");
        }
        return out.toString();
    }

    private static boolean registerShutdownHook(Thread shutdownHook) {
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
            return true;
        } catch (IllegalStateException ignored) {
            return false;
        }
    }

    private static void unregisterShutdownHook(boolean registered, Thread shutdownHook) {
        if (!registered) {
            return;
        }
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // JVM 已进入关闭阶段
        }
    }
}
