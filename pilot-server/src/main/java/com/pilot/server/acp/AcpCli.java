package com.pilot.server.acp;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import com.pilot.core.permission.PermissionMode;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * pilot acp / --acp 标准 Stdio ACP 命令行入口。
 * 不启动 Spring/Tomcat、不占用本地端口；严格将 JSON-RPC 线缆流量保留在 out，
 * 所有诊断与错误信息全部输出到 err，防止污染编辑器客户端的协议流。
 */
public final class AcpCli {

    public static final int EXIT_OK = 0; // 正常退出码
    public static final int EXIT_ERROR = 1; // 运行期服务异常退出码
    public static final int EXIT_INVALID_ARGS = 2; // 命令行参数非法退出码

    private static final Set<String> VALUE_OPTIONS =
        Set.of("--workspace", "--model", "--endpoint", "--api-key", "--protocol", "--permission-mode"); // 支持带值的长参数集合

    @Getter
    static class Options {

        private final Path workspace; // 工作区根目录
        private final String model; // 显式指定模型名
        private final String endpoint; // 显式指定模型端点
        private final String apiKey; // 显式指定模型密钥
        private final String protocol; // 显式指定协议类型
        private final PermissionMode permissionMode; // 显式指定权限档位
        private final boolean help; // 是否仅打印帮助信息

        Options(Path workspace, String model, String endpoint, String apiKey, String protocol,
            PermissionMode permissionMode, boolean help) {
            this.workspace = workspace;
            this.model = model;
            this.endpoint = endpoint;
            this.apiKey = apiKey;
            this.protocol = protocol;
            this.permissionMode = permissionMode;
            this.help = help;
        }

        Options(Path workspace, boolean help) {
            this(workspace, "", "", "", "", null, help);
        }
    }

    private AcpCli() {
    }

    /** 匹配首参为 acp，或在 -- 之前任意位置包含 --acp 的命令行参数。 */
    public static boolean matches(String[] args) {
        if (args == null || args.length == 0) {
            return false;
        }
        if ("acp".equals(args[0])) {
            return true;
        }
        for (String arg : args) {
            // 分隔符后面的内容原样交给下游，出现 --acp 也不算开关。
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

    /** 先把命令行和模型配置检查完，再开始占用标准输入输出。 */
    static int run(String[] args, InputStream in, PrintStream out, PrintStream err, Map<String, String> env) {
        Options options;
        AcpSessionBridge bridge;
        try {
            options = parseOptions(args);
            // 只看帮助不需要工作区，也不需要配置模型。
            if (options.isHelp()) {
                printUsage(out);
                return EXIT_OK;
            }
            if (!Files.isDirectory(options.getWorkspace())) {
                err.println("参数错误：工作区目录不存在：" + options.getWorkspace());
                return EXIT_INVALID_ARGS;
            }
            bridge = AcpCliBridgeFactory.createBridge(options, env == null ? Map.of() : env, err);
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            return EXIT_INVALID_ARGS;
        }
        return serveWithBridge(options.getWorkspace(), bridge, in, out, err);
    }

    /** 由调用方提供会话实现，命令行参数照常检查。 */
    static int run(String[] args, InputStream in, PrintStream out, PrintStream err,
        Function<PrintStream, AcpSessionBridge> bridgeFactory) {
        Options options;
        try {
            options = parseOptions(args);
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            return EXIT_INVALID_ARGS;
        }
        if (options.isHelp()) {
            printUsage(out);
            return EXIT_OK;
        }
        // 目录不对就直接退出，省得先启动服务再清理。
        if (!Files.isDirectory(options.getWorkspace())) {
            err.println("参数错误：工作区目录不存在：" + options.getWorkspace());
            return EXIT_INVALID_ARGS;
        }
        return serveWithBridge(options.getWorkspace(), bridgeFactory.apply(err), in, out, err);
    }

    /** 两种入口共用一套参数，既可以写 acp 子命令，也可以用 --acp。 */
    static Options parseOptions(String[] args) {
        MutableOptions parsed = new MutableOptions();
        if (args == null) {
            return parsed.toOptions();
        }
        // 子命令占了第一个位置，开关则可能夹在其他选项中间。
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
            // 值跟在下一个参数里时要多跳一格，避免把值当成选项。
            i += applyOption(parsed, args, i, arg);
        }
        return parsed.toOptions();
    }

    /** 把命令行简写换成模型设置里用的协议名。 */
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

    /** 命令行里的 plan 和 read-only 都只允许查看。 */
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

    /** 标准输出留给协议消息，服务异常走错误输出。 */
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
            // 正常读到输入结束也要关服务，不必等 JVM 退出。
            server.close();
            if (hookRegistered) {
                unregisterShutdownHook(shutdownHook, err);
            }
        }
    }

    /** 返回额外吃掉的参数个数，例如 --model=x 是 0，--model x 是 1。 */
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

    /** 开始退出后 JVM 不再接受新钩子，告诉调用方后面无需注销。 */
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
        // 提醒手工启动的用户，调试日志不能混进客户端要读的消息。
        out.println("协议说明：");
        out.println("  stdin/stdout 专用于 JSON-RPC 2.0 消息（支持 NDJSON 与 Content-Length 帧头）；");
        out.println("  所有诊断日志仅输出到 stderr。");
    }

    private static class MutableOptions {

        private Path workspace = Path.of("").toAbsolutePath().normalize(); // 解析中的工作区路径
        private String model = ""; // 模型名
        private String endpoint = ""; // 端点地址
        private String apiKey = ""; // API 密钥
        private String protocol = ""; // 协议标识
        private PermissionMode permissionMode; // 权限档位
        private boolean help; // 帮助标记

        private void apply(String name, String value, String rawArg) {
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

        private Options toOptions() {
            return new Options(workspace, model, endpoint, apiKey, protocol, permissionMode, help);
        }
    }
}
