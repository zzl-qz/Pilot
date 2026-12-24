package com.pilot.server.cli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.model.AnthropicMessagesModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.OpenAiCompatibleModelClient;
import com.pilot.core.model.OpenAiResponsesModelClient;
import com.pilot.core.model.WireModelClient;
import com.pilot.core.permission.PermissionMode;
import com.pilot.kit.util.Checks;
import com.pilot.server.cli.HeadlessCli.Options;
import com.pilot.server.cli.HeadlessCli.OutputFormat;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * CLI 参数解析、用法输出与模型客户端装配工具。
 */
final class CliOptionParser {

    private static final int MAX_STDIN_BYTES = 1024 * 1024; // 标准输入读取上限（1 MiB）
    private static final int DEFAULT_MAX_STEPS = 40; // 单次批处理默认最大执行步数
    private static final int MAX_ALLOWED_STEPS = 200; // 单次批处理步数上限
    private static final int DEFAULT_TIMEOUT_SECONDS = 120; // 单次模型请求默认超时（秒）
    private static final int MAX_TIMEOUT_SECONDS = 600; // 单次模型请求超时上限（秒）
    private static final Set<String> HEADLESS_SPACE_FLAGS = Set.of("-p", "--prompt", "-C", "--workspace", "--model",
        "--endpoint", "--api-key", "--protocol", "--permission-mode", "--max-steps", "--timeout-seconds",
        "--output-format", "--json-schema"); // 支持空格传值的批处理选项
    private static final Set<String> HEADLESS_EQ_FLAGS = Set.of("--prompt", "--workspace", "--model", "--endpoint",
        "--api-key", "--protocol", "--permission-mode", "--max-steps", "--timeout-seconds", "--output-format",
        "--json-schema"); // 支持等号传值的批处理长选项

    private CliOptionParser() {
    }

    /** 解析 headless 批处理参数并按需读取受限标准输入。 */
    static Options parseHeadlessOptions(String[] args, InputStream in, Map<String, String> env) throws IOException {
        Map<String, String> safeEnv = env == null ? Map.of() : env;
        int start = args.length > 0 && "exec".equals(args[0]) ? 1 : 0;
        HeadlessParseState state = new HeadlessParseState(safeEnv);
        List<String> positionals = new ArrayList<>();

        for (int i = start; i < args.length; i++) {
            String arg = args[i];
            if ("-h".equals(arg) || "--help".equals(arg) || ("help".equals(arg) && start == 1 && i == 1)) {
                state.help = true;
                continue;
            }
            if ("--stdin".equals(arg)) {
                state.readStdin = true;
                continue;
            }
            if ("--completion-checks".equals(arg)) {
                state.completionChecks = true;
                continue;
            }
            if ("--no-completion-checks".equals(arg)) {
                state.completionChecks = false;
                continue;
            }

            // 解析带值选项（长选项支持 --flag=value，所有带值选项支持 --flag value）
            int eq = arg.indexOf('=');
            String flagName = null;
            String value = null;
            if (eq > 0 && HEADLESS_EQ_FLAGS.contains(arg.substring(0, eq))) {
                flagName = arg.substring(0, eq);
                value = arg.substring(eq + 1);
            } else if (HEADLESS_SPACE_FLAGS.contains(arg)) {
                flagName = arg;
                value = nextValue(args, ++i, arg);
            }

            if (flagName != null) {
                applyHeadlessValueFlag(state, flagName, value);
                continue;
            }

            Checks.isTrue(!arg.startsWith("-") || "-".equals(arg),
                () -> new IllegalArgumentException("不支持的参数：" + arg));
            positionals.add(arg);
        }

        // 合并位置参数与标准输入提示词
        if (state.prompt == null && !positionals.isEmpty()) state.prompt = String.join(" ", positionals);
        if ("-".equals(state.prompt)) {
            state.prompt = "";
            state.readStdin = true;
        }
        String finalPrompt = mergeStdinPrompt(state.prompt, state.readStdin, in);
        return new Options(finalPrompt, state.workspace, state.model, state.endpoint, state.apiKey, state.protocol,
            state.permissionMode, state.maxSteps, state.timeoutSeconds, state.format, state.jsonSchema,
            state.completionChecks, state.help);
    }

    /** 参数写成两段还是用等号连接，取出值后都走这里。 */
    private static void applyHeadlessValueFlag(HeadlessParseState state, String flagName, String value) {
        switch (flagName) {
            case "-p", "--prompt" -> state.prompt = value;
            case "-C", "--workspace" -> state.workspace = Path.of(value).toAbsolutePath().normalize();
            case "--model" -> state.model = value;
            case "--endpoint" -> state.endpoint = value;
            case "--api-key" -> state.apiKey = value;
            case "--protocol" -> state.protocol = value;
            case "--permission-mode" -> state.permissionMode = parsePermissionMode(value);
            // 在启动前就把步数和超时限制在允许范围，别等到发请求才报错。
            case "--max-steps" -> state.maxSteps = parseBoundedInt(value, 1, MAX_ALLOWED_STEPS, "--max-steps");
            case "--timeout-seconds" ->
                state.timeoutSeconds = parseBoundedInt(value, 5, MAX_TIMEOUT_SECONDS, "--timeout-seconds");
            case "--output-format" -> state.format = parseOutputFormat(value);
            case "--json-schema" -> state.jsonSchema = value;
            default -> throw new IllegalArgumentException("不支持的参数：" + flagName);
        }
    }

    /** 管道里的内容接在命令行提示词后面，两段之间空一行。 */
    private static String mergeStdinPrompt(String prompt, boolean readStdin, InputStream in) throws IOException {
        if (!readStdin || in == null) return prompt == null ? "" : prompt.strip();
        String stdinText = readBoundedStdin(in).strip();
        if (stdinText.isEmpty()) return prompt == null ? "" : prompt.strip();
        String merged = (prompt == null || prompt.isBlank()) ? stdinText : prompt + "\n\n" + stdinText;
        return merged.strip();
    }

    private static class HeadlessParseState {
        private String prompt; // 任务提示词
        private boolean readStdin; // 是否从标准输入读取提示词
        private Path workspace = Path.of("").toAbsolutePath().normalize(); // 工作区根目录
        private String model; // 模型名称
        private String endpoint; // 模型端点
        private String apiKey; // 模型密钥
        private String protocol; // 模型协议
        private PermissionMode permissionMode = PermissionMode.READ_ONLY; // 权限档位
        private int maxSteps = DEFAULT_MAX_STEPS; // 单轮最大步数
        private int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS; // 模型请求超时秒数
        private OutputFormat format = OutputFormat.TEXT; // 输出格式
        private String jsonSchema; // 结构化输出 Schema
        private boolean completionChecks; // 是否开启收尾门禁
        private boolean help; // 是否展示帮助信息

        /** 先用环境变量填初值，后面遇到命令行选项再逐项覆盖。 */
        HeadlessParseState(Map<String, String> env) {
            this.model = firstNonBlank(env.get("PILOT_MODEL"), env.get("OPENAI_MODEL"), env.get("ANTHROPIC_MODEL"));
            this.endpoint = firstNonBlank(env.get("PILOT_MODEL_ENDPOINT"), env.get("OPENAI_BASE_URL"),
                env.get("ANTHROPIC_BASE_URL"));
            this.apiKey =
                firstNonBlank(env.get("PILOT_MODEL_API_KEY"), env.get("OPENAI_API_KEY"), env.get("ANTHROPIC_API_KEY"));
            this.protocol = firstNonBlank(env.get("PILOT_MODEL_PROTOCOL"), "auto");
        }
    }

    static String nextValue(String[] args, int index, String flag) {
        Checks.isTrue(index < args.length, () -> new IllegalArgumentException(flag + " 缺少参数值"));
        return args[index];
    }

    /** 兼容连字符、下划线和旧写法，例如 plan 仍按只读处理。 */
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

    /** 区分“填的不是整数”和“超出范围”，报错时带上具体选项。 */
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

    static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate.strip();
            }
        }
        return "";
    }

    /** 根据协议与端点自动装配对应的模型客户端。 */
    static ModelClient defaultModelClient(Options options) {
        Checks.isNotNull(options, "options 不能为空");
        String endpointRaw = Checks.isNotBlank(options.endpoint(),
            "缺少模型端点（请传 --endpoint 或设置 PILOT_MODEL_ENDPOINT / OPENAI_BASE_URL）");
        String modelName = Checks.isNotBlank(options.model(),
            "缺少模型名称（请传 --model 或设置 PILOT_MODEL / OPENAI_MODEL）");
        URI endpoint = URI.create(endpointRaw);
        String apiKey = options.apiKey() == null ? "" : options.apiKey().strip();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        ObjectMapper mapper = JsonMapper.builder().build();
        Duration timeout = Duration.ofSeconds(options.timeoutSeconds());
        String proto = options.protocol() == null ? "auto" : options.protocol().strip().toLowerCase(Locale.ROOT);
        String lowerEndpoint = endpoint.toString().toLowerCase(Locale.ROOT);

        // 用户没选协议时才看端点特征，代理地址未必能反映背后的模型。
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
        // 自动识别不出来时按 Chat Completions 发，手工拼错协议名则直接报错。
        Checks.isTrue("auto".equals(proto) || "chat-completions".equals(proto) || "openai".equals(proto),
            () -> new IllegalArgumentException("未知的 --protocol：" + options.protocol()
                + "（支持 auto / chat-completions / openai-responses / anthropic-messages / gemini-generate-content）"));
        return new OpenAiCompatibleModelClient(http, mapper, endpoint, apiKey, modelName, timeout);
    }

    /** 输出统一的 CLI 帮助与退出码说明。 */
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
        // 同名选项在批处理和交互会话里默认值不同，帮助里要分开写。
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

    /** ndjson 和 stream-json 都是一行一个事件。 */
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

    /** 标准输入可能来自很大的文件，只取上限内的内容。 */
    private static String readBoundedStdin(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(chunk)) != -1) {
            // 最后一块可能只有一部分放得下，按剩余字节数截取。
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
}
