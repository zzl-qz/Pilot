package com.pilot.server.acp;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Function;

import com.pilot.kit.util.Checks;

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

    record Options(Path workspace, boolean help) {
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
        return run(args, in, out, err, AcpSessionBridge::local);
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

        AcpSessionBridge bridge = bridgeFactory.apply(err);
        AcpServer server = new AcpServer(options.workspace(), bridge, err);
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
        Path workspace = Path.of("").toAbsolutePath().normalize();
        boolean help = false;
        if (args == null) {
            return new Options(workspace, false);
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
                help = true;
                continue;
            }
            if ("-C".equals(arg) || "--workspace".equals(arg)) {
                Checks.isTrue(i + 1 < args.length, () -> new IllegalArgumentException(arg + " 缺少目录参数"));
                workspace = Path.of(args[++i]).toAbsolutePath().normalize();
                continue;
            }
            if (arg.startsWith("--workspace=")) {
                String value = Checks.isNotBlank(arg.substring("--workspace=".length()),
                    () -> new IllegalArgumentException("--workspace= 缺少目录参数"));
                workspace = Path.of(value).toAbsolutePath().normalize();
                continue;
            }
            throw new IllegalArgumentException("不支持的参数：" + arg);
        }
        return new Options(workspace, help);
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
        out.println("  -C, --workspace <目录>    默认工作区根目录（默认当前目录）");
        out.println("  -h, --help                显示此帮助信息");
        out.println();
        out.println("协议说明：");
        out.println("  stdin/stdout 专用于 JSON-RPC 2.0 消息（支持 NDJSON 与 Content-Length 帧头）；");
        out.println("  所有诊断日志仅输出到 stderr。");
    }
}
