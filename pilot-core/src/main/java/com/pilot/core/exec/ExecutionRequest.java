package com.pilot.core.exec;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 一次受控命令执行请求（同时兼容本地子进程后端与容器隔离后端）。
 */
public record ExecutionRequest(List<String> argv, String script, Path workdir, Path workspaceRoot,
        Map<String, String> env, boolean network, ExecutionLimits limits, Path dependencyCache, String stdin) {

    /** 校验并规整请求字段：确保命令与工作目录有效，未填的根目录与上限按默认值补齐 */
    public ExecutionRequest {
        // argv 是已分词参数，空参数和首尾空格都有语义，不能裁剪
        argv = Copies.list(argv);
        script = Copies.trimmed(script);
        Checks.isTrue(!argv.isEmpty() || !script.isEmpty(), "argv 与 script 不能同时为空");
        Checks.isTrue(argv.isEmpty() || !argv.getFirst().isBlank(), "executable 不能为空白");
        Checks.isNotNull(workdir, "workdir 不能为空");
        workspaceRoot = workspaceRoot == null ? workdir : workspaceRoot;
        env = Copies.map(env);
        limits = limits == null ? ExecutionLimits.defaults() : limits;
        stdin = Copies.text(stdin);
    }

    /** 便捷构造：指定依赖缓存，标准输入留空 */
    public ExecutionRequest(List<String> argv, String script, Path workdir, Path workspaceRoot, Map<String, String> env,
            boolean network, ExecutionLimits limits, Path dependencyCache) {
        this(argv, script, workdir, workspaceRoot, env, network, limits, dependencyCache, "");
    }

    /** 便捷构造：不挂依赖缓存、不喂标准输入 */
    public ExecutionRequest(List<String> argv, String script, Path workdir, Path workspaceRoot, Map<String, String> env,
            boolean network, ExecutionLimits limits) {
        this(argv, script, workdir, workspaceRoot, env, network, limits, null, "");
    }

    /**
     * 绑定专用项目依赖缓存（不能指向宿主用户的 .m2、.npm 或真实工作区）
     */
    public ExecutionRequest withDependencyCache(Path cache) {
        return new ExecutionRequest(argv, script, workdir, workspaceRoot, env, network, limits, cache, stdin);
    }

    /**
     * 附带写给子进程标准输入的文本载荷（例如 Hook 的 JSON 上下文）
     */
    public ExecutionRequest withStdin(String payload) {
        return new ExecutionRequest(argv, script, workdir, workspaceRoot, env, network, limits, dependencyCache,
                payload);
    }

    /**
     * 以宿主平台 shell 执行一条命令行（LOCAL 后端常用入口）
     */
    public static ExecutionRequest shell(String command, Path workdir, Path workspaceRoot, Map<String, String> env,
            boolean network, ExecutionLimits limits) {
        return new ExecutionRequest(ProcessSupport.shell(command), command, workdir, workspaceRoot, env, network,
                limits);
    }

    /** 返回用于日志与展示的完整命令行文本 */
    public String commandLine() {
        return script.isEmpty() ? String.join(" ", argv) : script;
    }
}
