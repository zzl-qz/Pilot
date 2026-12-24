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
        if (!Files.isDirectory(options.getWorkspace())) {
            err.println("参数错误：工作区目录不存在：" + options.getWorkspace());
            return EXIT_INVALID_ARGS;
        }
        return serveWithBridge(options.getWorkspace(), bridgeFactory.apply(err), in, out, err);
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
