package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 受管本地服务生命周期工具（{@code manage_service}）：支持在工作区内安全探测、启动、原地重启、
 * 就绪探活、查看状态/日志并回收本地开发或测试服务
 */
@ToolMeta(name = ToolNames.MANAGE_SERVICE)
public class ManageServiceTool extends BoundTool<ManageServiceTool.Args> {

    private static final Set<String> READ_ONLY_ACTIONS = Set.of("status", "logs", "list", "detect"); // 只读动作集合
    private static final Set<String> ALL_ACTIONS =
        Set.of("start", "restart", "status", "logs", "stop", "stop_all", "list", "detect"); // 全部合法动作集合
    private static final int MAX_CACHED_SESSIONS = 128; // 跨轮次 restart 配置缓存的最大会话数
    private static final Map<String, Map<String, SavedStartConfig>> SESSION_CONFIGS = new ConcurrentHashMap<>(); // 会话级启动配置缓存

    @Getter
    private static class SavedStartConfig {
        private final String command; // 启动命令
        private final String workdir; // 相对工作目录
        private final Integer port; // 首选端口
        private final boolean autoPort; // 是否启用端口自动避让
        private final String portEnv; // 端口环境变量名
        private final Map<String, String> env; // 附加环境变量映射
        private final String readyUrl; // 回环 HTTP 探活地址
        private final Integer readyPort; // 回环 TCP 探活端口
        private final String readyPattern; // 日志就绪正则
        private final Integer readyTimeoutSeconds; // 探活超时秒数

        private SavedStartConfig(String command, String workdir, Integer port, boolean autoPort, String portEnv,
            Map<String, String> env, String readyUrl, Integer readyPort, String readyPattern,
            Integer readyTimeoutSeconds) {
            this.command = command;
            this.workdir = workdir;
            this.port = port;
            this.autoPort = autoPort;
            this.portEnv = portEnv;
            this.env = env == null ? Map.of() : Map.copyOf(env);
            this.readyUrl = readyUrl;
            this.readyPort = readyPort;
            this.readyPattern = readyPattern;
            this.readyTimeoutSeconds = readyTimeoutSeconds;
        }
    }

    public record Args(@Param(required = true, enumValues = {
        "start", "restart", "status", "logs", "stop", "stop_all", "list", "detect"},
        desc = "动作：detect 探测、start 启动并探活、restart 复用上次配置原地重启、status 查状态、logs 读日志、stop/stop_all 停止、list 列表") String action,
        @Param(required = false, desc = "服务名（start/restart/status/logs/stop 必填）") String name,
        @Param(required = false, desc = "start 必填：启动命令（restart 可省略以复用上次配置）") String command,
        @Param(required = false, desc = "工作区内相对目录，默认根目录") String workdir,
        @Param(required = false, min = 1, max = 65535, desc = "首选端口（配 autoPort=true 时空闲优先绑定，冲突才避让）") Integer port,
        @Param(required = false, desc = "true 时自动避让端口冲突并注入 portEnv（默认 PORT）") Boolean autoPort,
        @Param(required = false, desc = "端口环境变量名，默认 PORT") String portEnv,
        @Param(required = false, desc = "附加环境变量映射（禁覆盖 PATH/PILOT_* 等）") Map<String, String> env,
        @Param(required = false, desc = "本机回环 HTTP 就绪探活 URL（支持 ${PORT}）") String readyUrl,
        @Param(required = false, min = 1, max = 65535, desc = "TCP 回环就绪探活端口") Integer readyPort,
        @Param(required = false, desc = "日志正则就绪模式") String readyPattern,
        @Param(required = false, min = 1, max = ServiceHarness.MAX_READY_TIMEOUT_SECONDS, clamp = true,
            desc = "探活超时秒数（默认 30，上限 120）") Integer readyTimeoutSeconds,
        @Param(required = false, min = 0, desc = "logs 起始 offset；不传时默认启用 tail=true 读取最新日志") Long offset,
        @Param(required = false, min = 1, max = ServiceHarness.MAX_LOG_LIMIT, clamp = true,
            desc = "logs 读取字符上限，默认 8000") Integer limit,
        @Param(required = false, desc = "logs 是否读取尾部最新日志（未传 offset 时默认 true；显式传 offset 时默认 false）") Boolean tail,
        @Param(required = false, desc = "logs 可选关键词过滤（不区分大小写，仅保留匹配行）") String grep) {
    }

    private final ServiceHarness harness; // 受管服务生命周期引擎
    private final PathValidator paths; // 工作区路径校验器
    private final String sessionId; // 当前会话标识
    private volatile Supplier<String> runIdSupplier = () -> ""; // 当前运行标识提供器
    private volatile BooleanSupplier sandboxEnabled; // 沙箱开关提供器
    private volatile Supplier<SandboxMode> sandboxMode; // 沙箱模式提供器

    public ManageServiceTool(ServiceHarness harness, PathValidator paths, String sessionId) {
        super(Args.class);
        this.harness = Checks.isNotNull(harness, "服务管理器不能为空");
        this.paths = Checks.isNotNull(paths, "路径校验器不能为空");
        this.sessionId = Checks.isNotNull(sessionId, "会话标识不能为空");
    }

    public ManageServiceTool withRunId(String runId) {
        String fixed = runId == null ? "" : runId.strip();
        this.runIdSupplier = () -> fixed;
        return this;
    }

    public ManageServiceTool withRunIdSupplier(Supplier<String> supplier) {
        this.runIdSupplier = supplier == null ? () -> "" : supplier;
        return this;
    }

    public ManageServiceTool withSandboxEnabled(BooleanSupplier sandboxEnabled) {
        this.sandboxEnabled = sandboxEnabled;
        return this;
    }

    public ManageServiceTool withSandboxMode(Supplier<SandboxMode> sandboxMode) {
        this.sandboxMode = sandboxMode;
        return this;
    }

    @Override
    public String description() {
        return "管理本地开发/测试服务（detect / start / restart / status / logs / stop / stop_all / list）。"
            + "陌生项目先调 action=\"detect\" 探测服务与参数；start 建议传 autoPort=true 与回环 readyUrl/readyPort/readyPattern 探活（支持 ${PORT}），"
            + "改代码后可用 action=\"restart\" 复用上次配置原地重启；logs 默认 tail=true 返回最新 8KB 并支持 grep 过滤；"
            + "早退崩溃即返退出码与日志尾，同名重起自动替换；会话最多 6 个活跃服务，结束时自动回收进程树。";
    }

    // 只读动作直接放行；start/restart 如果注定被硬拦也当只读放给执行层直接报错，避免先弹审批卡再失败
    @Override
    public boolean readOnly(Map<String, Object> args) {
        String action = rawAction(args);
        if (action == null || !ALL_ACTIONS.contains(action) || READ_ONLY_ACTIONS.contains(action)) {
            return true;
        }
        return isStartLike(action) && hardBlocked(args);
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        RunCommandTool.Preparation prep = prepareForAction(args);
        return prep != null && prep.error() == null && prep.prepared().confirmReason() != null;
    }

    // 预检 start/restart 命令和 readyUrl 是否命中硬阻断（Windows 缺 PowerShell 除外）
    @Override
    public boolean hardBlocked(Map<String, Object> args) {
        String action = rawAction(args);
        if (!isStartLike(action)) {
            return false;
        }
        // 先跑受管服务命令预检，再静态核对 readyUrl 是否越出回环地址
        Map<String, Object> effective = resolveEffectiveStartMap(args, action);
        RunCommandTool.Preparation prep = prepareStart(effective);
        if (prep != null && prep.error() != null && !prep.error().contains("Windows 上执行命令需要 PowerShell")) {
            return true;
        }
        String readyUrl = ToolSupport.stringArg(effective, "readyUrl");
        boolean hasPort =
            effective != null && (effective.get("port") != null || Boolean.TRUE.equals(effective.get("autoPort")));
        return readyUrl != null && ServiceReadinessProbe.validateStaticReadyUrl(readyUrl,
            ToolSupport.stringArg(effective, "portEnv"), hasPort) != null;
    }

    // 命中二次确认时生成带脱敏命令文本的审批卡说明
    @Override
    public String approvalDescription(Map<String, Object> args) {
        String action = rawAction(args);
        Map<String, Object> effective = isStartLike(action) ? resolveEffectiveStartMap(args, action) : null;
        RunCommandTool.Preparation prep = effective == null ? null : prepareStart(effective);
        if (prep == null || prep.error() != null || prep.prepared().confirmReason() == null) {
            return null;
        }
        String raw = ToolSupport.stringArg(effective, "command");
        String redacted = raw == null || raw.isBlank() ? "" : RunCommandTool.redact(raw.strip());
        String reason = prep.prepared().confirmReason();
        return redacted.isEmpty() ? reason : reason + "（命令：" + redacted + "）";
    }

    @Override
    public String execute(Args args) {
        String action = args.action() == null ? "" : args.action().strip().toLowerCase(Locale.ROOT);
        return switch (action) {
            case "detect" -> handleDetect(args);
            case "start" -> handleStart(args);
            case "restart" -> handleRestart(args);
            case "status" -> handleStatus(args);
            case "logs" -> handleLogs(args);
            case "stop" -> handleStop(args);
            case "stop_all" -> ServiceToolFormatter.renderStopAll(harness.stopAll(sessionId));
            case "list" -> ServiceToolFormatter.renderList(harness.list(sessionId));
            default -> "ERROR: 不支持的动作：" + action;
        };
    }

    // 扫描工作区（或指定子目录）识别可启动的本地服务及推荐参数
    private String handleDetect(Args args) {
        if (args.workdir() == null || args.workdir().isBlank()) {
            return ServiceToolFormatter.renderDetect(ProjectServiceDetector.detect(paths.root()), "");
        }
        // 指定了子目录时先做工作区越界校验，并把相对前缀传给格式化器拼回完整 workdir 建议
        Path scanRoot;
        try {
            scanRoot = paths.resolve(args.workdir());
        } catch (WorkspaceViolationException | IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        }
        if (!Files.isDirectory(scanRoot)) return "ERROR: 探测目录不存在或不是目录：" + args.workdir();
        String rel = paths.display(scanRoot);
        String basePrefix = ".".equals(rel) ? "" : rel;
        return ServiceToolFormatter.renderDetect(ProjectServiceDetector.detect(scanRoot), basePrefix);
    }

    // 校验必填 name/command 后组装配置并启动服务
    private String handleStart(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: start 缺少参数 name";
        }
        if (args.command() == null || args.command().isBlank()) {
            return "ERROR: start 缺少参数 command";
        }
        return startWithConfig(args.name().strip(),
            new SavedStartConfig(args.command(), args.workdir(), args.port(), Boolean.TRUE.equals(args.autoPort()),
                args.portEnv(), args.env(), args.readyUrl(), args.readyPort(), args.readyPattern(),
                args.readyTimeoutSeconds()));
    }

    // 取出同名服务的历史启动配置，叠加上本次传的新字段后原地重启
    private String handleRestart(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: restart 缺少参数 name";
        }
        String name = args.name().strip();
        SavedStartConfig previous = lookupSavedConfig(name);
        return previous == null ? "ERROR: 当前会话没有服务 \"" + name + "\" 的历史启动配置，无法 restart；请先用 action=\"start\" 启动"
            : startWithConfig(name, mergeRestartConfig(previous, args));
    }

    private String handleStatus(Args args) {
        return args.name() == null || args.name().isBlank() ? "ERROR: status 缺少参数 name"
            : ServiceToolFormatter.renderOutcome(harness.status(sessionId, args.name()));
    }

    // 读取服务日志：未传 offset 时默认从末尾 tail 模式读最新 8KB，支持按关键词过滤行
    private String handleLogs(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: logs 缺少参数 name";
        }
        boolean tailMode = args.tail() != null ? args.tail() : args.offset() == null;
        int limit = args.limit() == null ? ServiceHarness.DEFAULT_LOG_LIMIT : args.limit();
        String grep = args.grep() == null || args.grep().isBlank() ? null : args.grep().strip();
        long startOffset = args.offset() == null ? 0L : args.offset();
        return ServiceToolFormatter.readAndFormatLogs(harness, sessionId, args.name(), tailMode, startOffset, limit,
            grep);
    }

    private String handleStop(Args args) {
        return args.name() == null || args.name().isBlank() ? "ERROR: stop 缺少参数 name"
            : ServiceToolFormatter.renderOutcome(harness.stop(sessionId, args.name()));
    }

    // 调 ServiceHarness 真正起服务；只要拉出了实例（哪怕探活失败）就记住本次配置方便下次直接 restart
    private String startWithConfig(String name, SavedStartConfig config) {
        String currentRunId = runIdSupplier == null ? "" : runIdSupplier.get();
        var request = new ServiceHarness.StartRequest(sessionId, currentRunId, name, config.getCommand(), paths,
            config.getWorkdir(), config.getPort(), config.isAutoPort(), config.getPortEnv(), config.getEnv(),
            config.getReadyUrl(), config.getReadyPort(), config.getReadyPattern(), config.getReadyTimeoutSeconds(),
            sandboxEnabled, sandboxMode);
        ServiceHarness.ServiceOutcome outcome = harness.start(request);
        if (outcome.ok() || outcome.service() != null) {
            rememberConfig(name, config);
        }
        return ServiceToolFormatter.renderOutcome(outcome);
    }

    // 合并历史配置与本次 restart 覆盖参数，只覆盖显式传了的非空项
    private SavedStartConfig mergeRestartConfig(SavedStartConfig prev, Args o) {
        return new SavedStartConfig(firstNonBlank(o.command(), prev.getCommand()),
            firstNonBlank(o.workdir(), prev.getWorkdir()), o.port() != null ? o.port() : prev.getPort(),
            o.autoPort() != null ? o.autoPort() : prev.isAutoPort(), firstNonBlank(o.portEnv(), prev.getPortEnv()),
            o.env() != null ? o.env() : prev.getEnv(), firstNonBlank(o.readyUrl(), prev.getReadyUrl()),
            o.readyPort() != null ? o.readyPort() : prev.getReadyPort(),
            firstNonBlank(o.readyPattern(), prev.getReadyPattern()),
            o.readyTimeoutSeconds() != null ? o.readyTimeoutSeconds() : prev.getReadyTimeoutSeconds());
    }

    // 按会话缓存服务启动配置（超 128 个会话时整体清一次防内存无限涨）
    private void rememberConfig(String name, SavedStartConfig config) {
        if (SESSION_CONFIGS.size() >= MAX_CACHED_SESSIONS && !SESSION_CONFIGS.containsKey(sessionId)) {
            SESSION_CONFIGS.clear();
        }
        SESSION_CONFIGS.computeIfAbsent(sessionId, ignored -> new ConcurrentHashMap<>()).put(name, config);
    }

    // 查找历史启动配置：先查会话缓存，没命中再反查 ServiceHarness 里当前登记的运行信息做兜底
    private SavedStartConfig lookupSavedConfig(String name) {
        Map<String, SavedStartConfig> map = SESSION_CONFIGS.get(sessionId);
        if (map != null && map.containsKey(name)) {
            return map.get(name);
        }
        // 缓存里没有时（比如服务由外部或其他实例起过），从实时状态里还原一份基础重启配置
        ServiceHarness.ServiceOutcome status = harness.status(sessionId, name);
        ServiceHarness.ServiceInfo info = status.ok() ? status.service() : null;
        if (info == null || info.command() == null || info.command().isBlank()) {
            return null;
        }
        String relWorkdir = resolveRelativeWorkdir(info.workdir());
        String readyUrl = info.url() != null && !info.url().isBlank() ? info.url() : null;
        return new SavedStartConfig(info.command(), relWorkdir, info.port(), info.port() != null, info.portEnv(),
            Map.of(), readyUrl, null, null, null);
    }

    // 把绝对工作目录折回工作区相对路径，根目录本身或越界返回 null
    private String resolveRelativeWorkdir(String rawWorkdir) {
        if (rawWorkdir == null || rawWorkdir.isBlank()) {
            return null;
        }
        try {
            Path resolved = Path.of(rawWorkdir).toAbsolutePath().normalize();
            if (resolved.startsWith(paths.root()) && !resolved.equals(paths.root())) {
                return paths.root().relativize(resolved).toString().replace('\\', '/');
            }
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    private RunCommandTool.Preparation prepareForAction(Map<String, Object> args) {
        String action = rawAction(args);
        return isStartLike(action) ? prepareStart(resolveEffectiveStartMap(args, action)) : null;
    }

    // 在权限预检阶段为 restart 补全历史保存的 command/workdir/port/readyUrl，避免因参数省略漏检风险
    private Map<String, Object> resolveEffectiveStartMap(Map<String, Object> args, String action) {
        String name = "restart".equals(action) && args != null ? ToolSupport.stringArg(args, "name") : null;
        SavedStartConfig saved = name == null || name.isBlank() ? null : lookupSavedConfig(name.strip());
        if (saved == null) {
            return args;
        }
        // 先铺上历史字段再覆盖本次显式传入的参数，确保预检看到的是实际会执行的最终参数
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("command", saved.getCommand());
        merged.put("autoPort", saved.isAutoPort());
        putIfNotNull(merged, "workdir", saved.getWorkdir());
        putIfNotNull(merged, "port", saved.getPort());
        putIfNotNull(merged, "portEnv", saved.getPortEnv());
        putIfNotNull(merged, "readyUrl", saved.getReadyUrl());
        merged.putAll(args);
        return merged;
    }

    private RunCommandTool.Preparation prepareStart(Map<String, Object> args) {
        String command = ToolSupport.stringArg(args, "command");
        if (command == null) {
            return null;
        }
        String workdir = ToolSupport.stringArg(args, "workdir");
        return RunCommandTool.forService(paths, sandboxEnabled, sandboxMode).prepareForService(command, workdir, false);
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static String firstNonBlank(String preferred, String fallback) {
        return preferred != null && !preferred.isBlank() ? preferred : fallback;
    }

    private static boolean isStartLike(String action) {
        return "start".equals(action) || "restart".equals(action);
    }

    private static String rawAction(Map<String, Object> args) {
        String action = ToolSupport.stringArg(args, "action");
        return action == null ? null : action.toLowerCase(Locale.ROOT);
    }
}
