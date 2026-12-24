package com.pilot.server.ide.debug;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.debug.DebugAdapter.ProcessContext;
import com.pilot.server.ide.debug.DebugModels.AttachRequest;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.DebugRuntime;
import com.pilot.server.ide.debug.DebugModels.ExceptionBreakpointState;
import com.pilot.server.ide.debug.DebugModels.LaunchDebugRequest;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.StdioDapDebugAdapter.DapInitConfig;

/**
 * 多语言调试适配器启动与附着装配器：统一处理路径安全校验、端口占位展开、运行时分发与进程清理钩子绑定。
 */
final class DebugSessionLauncher {

    private static final int LAUNCH_ATTACH_TIMEOUT_MS = 12_000; // 原子 Launch+Attach 连接超时毫秒数
    private static final int MAX_TCP_PORT = 65_535; // 有效 TCP 端口上限

    private DebugSessionLauncher() {
    }

    /** 按 LaunchRequest 启动 Java / Node / Stdio DAP 调试适配器 */
    static DebugAdapter launch(PathValidator validator, LaunchRequest request) {
        Checks.isNotNull(request, "缺少启动参数");
        DebugRuntime runtime = DebugRuntime.parse(request.runtime());
        Path workdir = DebugAdapterSupport.resolveDirectory(validator, request.workdir());
        // 断点路径出错应在启动前报告，避免程序跑起来才发现无法调试。
        Map<Path, String> bpPaths =
            DebugAdapterSupport.validateBreakpointPaths(validator, request.initialBreakpoints());
        String debugId = nextDebugId();

        return switch (runtime) {
            case JAVA -> {
                String classpath = DebugAdapterSupport.resolveValidatedClasspath(validator, request.classpath());
                yield JavaJdiDebugAdapter.launch(debugId, validator.root(), workdir, classpath, request, bpPaths);
            }
            case NODE -> {
                String rawScript = Checks.isNotBlank(request.script(), "Node Launch 模式必须提供 script 路径");
                Path script = validator.resolve(rawScript);
                Checks.isTrue(Files.isRegularFile(script), "Node 脚本文件不存在: " + request.script());
                yield NodeInspectorDebugAdapter.launch(debugId, validator.root(), workdir, script, request, bpPaths);
            }
            case DAP -> {
                // 这里的参数用于启动调试适配器，目标工作目录另放在启动请求里。
                Checks.isTrue(request.args() != null && !request.args().isEmpty(), "DAP Launch 模式必须提供适配器命令 args");
                DapInitConfig cfg = new DapInitConfig(Map.of("cwd", workdir.toString()), request.initialBreakpoints(),
                    bpPaths, ExceptionBreakpointState.NONE, request.effectiveTimeoutMs());
                yield StdioDapDebugAdapter.launch(debugId, validator.root(), workdir, request.args(), cfg);
            }
        };
    }

    /** 原子化服务端 Launch + Attach：拉起目标进程、附着本机端口或 Stdio DAP，并挂接子进程回收钩子 */
    static DebugAdapter launchAndAttach(PathValidator validator, LaunchDebugRequest request) {
        Checks.isNotNull(request, "缺少启动参数");
        DebugRuntime runtime = DebugRuntime.parse(request.runtime());
        Map<String, List<BreakpointSpec>> groupedBps =
            DebugAdapterSupport.groupAndValidateBreakpoints(validator, request.initialBreakpoints());
        Map<Path, String> bpPaths = DebugAdapterSupport.validateBreakpointPaths(validator, groupedBps);
        ExceptionBreakpointState initialExc =
            new ExceptionBreakpointState(request.shouldBreakOnCaught(), request.shouldBreakOnUncaught());
        String debugId = nextDebugId();

        return runtime == DebugRuntime.DAP
            ? launchDapAtomic(debugId, validator.root(), request, groupedBps, bpPaths, initialExc)
            : launchPortAtomic(debugId, validator.root(), runtime, request, groupedBps, bpPaths, initialExc);
    }

    /** 按 AttachRequest 附着已有 JVM 或 Node.js 调试端口 */
    static DebugAdapter attach(PathValidator validator, AttachRequest request) {
        Checks.isNotNull(request, "缺少附着参数");
        DebugRuntime runtime = DebugRuntime.parse(request.runtime());
        Map<Path, String> bpPaths =
            DebugAdapterSupport.validateBreakpointPaths(validator, request.initialBreakpoints());
        String debugId = nextDebugId();

        return switch (runtime) {
            case JAVA -> JavaJdiDebugAdapter.attach(debugId, validator.root(), request, bpPaths);
            case NODE -> NodeInspectorDebugAdapter.attach(debugId, validator.root(), request, bpPaths);
            case DAP -> throw new IllegalArgumentException("Stdio DAP 适配器请使用 Launch 模式启动");
        };
    }

    /** 调试适配器是服务端拉起的，结束会话时要一并收回子进程。 */
    private static DebugAdapter launchDapAtomic(String debugId, Path root, LaunchDebugRequest req,
        Map<String, List<BreakpointSpec>> groupedBps, Map<Path, String> bpPaths, ExceptionBreakpointState initialExc) {
        List<String> dapCmd = DebugAdapterSupport.resolveDapCommand(req);
        DapInitConfig cfg = new DapInitConfig(Map.of("cwd", root.toString()), groupedBps, bpPaths, initialExc,
            LAUNCH_ATTACH_TIMEOUT_MS);
        StdioDapDebugAdapter adapter = StdioDapDebugAdapter.launch(debugId, root, root, dapCmd, cfg);
        Process child = adapter.launchedProcess;
        adapter.addTerminateHook(() -> ProcessSupport.terminate(child));
        return adapter;
    }

    /** 先启动目标，随后连接它开放的调试端口。两步中用的端口必须一致。 */
    private static DebugAdapter launchPortAtomic(String debugId, Path root, DebugRuntime runtime,
        LaunchDebugRequest req, Map<String, List<BreakpointSpec>> groupedBps, Map<Path, String> bpPaths,
        ExceptionBreakpointState initialExc) {
        String command = Checks.isNotBlank(req.command(), "Launch+Attach 必须提供启动命令 command");
        int port = req.port() != null && req.port() > 0 ? req.port() : DebugProcessSupport.allocateFreePort();
        Checks.isTrue(port >= 1 && port <= MAX_TCP_PORT, "调试端口超出有效范围（1-65535）: " + port);

        // 先替换命令里的占位符，再把同一个端口交给下方的连接请求。
        String expanded = command.replace("{{DEBUG_PORT}}", String.valueOf(port));
        StringBuilder stderr = new StringBuilder();
        ProcessContext proc =
            DebugProcessSupport.launchProcessContext(debugId, ProcessSupport.shell(expanded), root, null, stderr);
        try {
            AttachRequest attachReq =
                new AttachRequest(runtime.wire(), "127.0.0.1", port, LAUNCH_ATTACH_TIMEOUT_MS, groupedBps);
            DebugAdapter adapter = runtime == DebugRuntime.JAVA
                ? JavaJdiDebugAdapter.attachManaged(debugId, root, attachReq, proc, stderr, bpPaths, initialExc)
                : NodeInspectorDebugAdapter.attachManaged(debugId, root, attachReq, proc, stderr, bpPaths, initialExc);
            // 连上后由结束回调收进程，连接失败则走下面的异常分支立即清理。
            Process child = proc.getProcess();
            adapter.addTerminateHook(() -> ProcessSupport.terminate(child));
            return adapter;
        } catch (RuntimeException e) {
            ProcessSupport.terminate(proc.getProcess());
            throw e;
        }
    }

    private static String nextDebugId() {
        return "dbg-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
