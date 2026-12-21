package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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

/**
 * 受管本地服务生命周期工具（{@code manage_service}）。
 *
 * <p>用于在工作区内安全探测、启动、重启、就绪探活、查看状态/日志并回收本地开发或测试服务：
 * 支持 {@code detect} / {@code start} / {@code restart} / {@code status} / {@code logs} / {@code stop} /
 * {@code stop_all} / {@code list}；自动处理端口防冲突（{@code autoPort=true}）、有界就绪探活（仅限本机回环防 SSRF）、
 * 早退快返与整棵进程树清理。
 */
@ToolMeta(name = ToolNames.MANAGE_SERVICE)
public final class ManageServiceTool extends BoundTool<ManageServiceTool.Args> {
    private static final Set<String> READ_ONLY_ACTIONS = Set.of("status", "logs", "list", "detect");
    private static final Set<String> ALL_ACTIONS =
        Set.of("start", "restart", "status", "logs", "stop", "stop_all", "list", "detect");
    private static final int MAX_LOG_SCAN_CHUNKS = 32;
    private static final int MAX_CACHED_SESSIONS = 128;

    private record SavedStartConfig(String command, String workdir, Integer port, boolean autoPort, String portEnv,
        Map<String, String> env, String readyUrl, Integer readyPort, String readyPattern, Integer readyTimeoutSeconds) {
        SavedStartConfig {
            env = env == null ? Map.of() : Map.copyOf(env);
        }
    }

    private static final Map<String, Map<String, SavedStartConfig>> SESSION_CONFIGS = new ConcurrentHashMap<>();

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
        @Param(required = false, desc = "logs 可选关键词过滤（不区分大小写，仅保留匹配行）") String grep){
        public Args(String action, String name, String command, String workdir, Integer port, Boolean autoPort,
            String portEnv, Map<String, String> env, String readyUrl, Integer readyPort, String readyPattern,
            Integer readyTimeoutSeconds, Long offset, Integer limit) {
            this(action, name, command, workdir, port, autoPort, portEnv, env, readyUrl, readyPort, readyPattern,
                readyTimeoutSeconds, offset, limit, null, null);
        }
    }

    private final ServiceHarness harness;
    private final PathValidator paths;
    private final String sessionId;
    private volatile Supplier<String> runIdSupplier = () -> "";
    private volatile BooleanSupplier sandboxEnabled;
    private volatile Supplier<SandboxMode> sandboxMode;

    public ManageServiceTool(ServiceHarness harness, PathValidator paths, String sessionId) {
        super(Args.class);
        this.harness = Objects.requireNonNull(harness, "harness must not be null");
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId must not be null");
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
        String action = rawAction(args);
        if (!isStartLike(action)) {
            return false;
        }
        Map<String, Object> effective = resolveEffectiveStartMap(args, action);
        RunCommandTool.Preparation prep = prepareStart(effective);
        return prep != null && prep.error() == null && prep.prepared().confirmReason() != null;
    }

    @Override
    public boolean hardBlocked(Map<String, Object> args) {
        String action = rawAction(args);
        if (!isStartLike(action)) {
            return false;
        }
        Map<String, Object> effective = resolveEffectiveStartMap(args, action);
        RunCommandTool.Preparation prep = prepareStart(effective);
        if (prep != null && prep.error() != null && !prep.error().contains("Windows 上执行命令需要 PowerShell")) {
            return true;
        }
        String readyUrl = ToolSupport.stringArg(effective, "readyUrl");
        if (readyUrl != null) {
            String portEnv = ToolSupport.stringArg(effective, "portEnv");
            boolean hasPort =
                effective != null && (effective.get("port") != null || Boolean.TRUE.equals(effective.get("autoPort")));
            if (ServiceReadinessProbe.validateStaticReadyUrl(readyUrl, portEnv, hasPort) != null) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        String action = rawAction(args);
        if (!isStartLike(action)) {
            return null;
        }
        Map<String, Object> effective = resolveEffectiveStartMap(args, action);
        RunCommandTool.Preparation prep = prepareStart(effective);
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
            case "stop_all" -> handleStopAll();
            case "list" -> handleList();
            default -> "ERROR: 不支持的动作：" + action;
        };
    }

    private String handleDetect(Args args) {
        Path scanRoot = paths.root();
        String basePrefix = "";
        if (args.workdir() != null && !args.workdir().isBlank()) {
            try {
                scanRoot = paths.resolve(args.workdir());
            } catch (WorkspaceViolationException | IllegalArgumentException e) {
                return "ERROR: " + e.getMessage();
            }
            if (!Files.isDirectory(scanRoot)) {
                return "ERROR: 探测目录不存在或不是目录：" + args.workdir();
            }
            String rel = paths.display(scanRoot);
            basePrefix = ".".equals(rel) ? "" : rel;
        }
        List<ProjectServiceDetector.DetectedService> services = ProjectServiceDetector.detect(scanRoot);
        if (services.isEmpty()) {
            return "未在工作区自动探测到可启动服务。可在 .pilot/settings.json 或 .pilot/settings.local.json 中配置 services 自定义启动项。";
        }
        StringBuilder out = new StringBuilder("检测到 ").append(services.size()).append(" 个可启动服务：\n");
        List<String> orderedNames =
            services.stream().filter(svc -> svc.source() != null && svc.source().contains("启动顺序: #"))
                .map(ProjectServiceDetector.DetectedService::name).toList();
        if (orderedNames.size() >= 2) {
            out.append("推荐启动顺序: ").append(String.join(" -> ", orderedNames)).append('\n');
        }
        for (int i = 0; i < services.size(); i++) {
            ProjectServiceDetector.DetectedService svc = services.get(i);
            String workdir = rebaseWorkdir(basePrefix, svc.workdir());
            out.append(i + 1).append(". ").append(svc.name()).append(" [").append(svc.kind()).append("]\n");
            out.append("   目录: ").append(workdir).append('\n');
            out.append("   命令: ").append(svc.command()).append('\n');
            if (svc.defaultPort() > 0) {
                out.append("   默认端口: ").append(svc.defaultPort()).append(" (portEnv=").append(svc.portEnv())
                    .append(")\n");
            } else {
                out.append("   端口环境变量: ").append(svc.portEnv()).append('\n');
            }
            if (svc.readyUrl() != null && !svc.readyUrl().isBlank()) {
                out.append("   就绪地址: ").append(svc.readyUrl()).append('\n');
            }
            if (svc.readyPattern() != null && !svc.readyPattern().isBlank()) {
                out.append("   就绪日志: ").append(svc.readyPattern()).append('\n');
            }
            out.append("   来源: ").append(svc.source()).append('\n');
            out.append("   启动建议: ").append(buildStartSuggestion(svc, workdir)).append('\n');
        }
        return out.toString().stripTrailing();
    }

    private static String rebaseWorkdir(String basePrefix, String detectedWorkdir) {
        if (basePrefix == null || basePrefix.isBlank()) {
            return detectedWorkdir == null || detectedWorkdir.isBlank() ? "." : detectedWorkdir;
        }
        if (detectedWorkdir == null || detectedWorkdir.isBlank() || ".".equals(detectedWorkdir)) {
            return basePrefix;
        }
        return basePrefix + "/" + detectedWorkdir;
    }

    private static String buildStartSuggestion(ProjectServiceDetector.DetectedService svc, String workdir) {
        StringBuilder sb = new StringBuilder("manage_service(action=\"start\", name=\"")
            .append(escapeQuoted(svc.name())).append("\", command=\"").append(escapeQuoted(svc.command())).append('"');
        if (!".".equals(workdir)) {
            sb.append(", workdir=\"").append(escapeQuoted(workdir)).append('"');
        }
        if (svc.defaultPort() > 0) {
            sb.append(", port=").append(svc.defaultPort());
        }
        sb.append(", autoPort=true");
        if (svc.portEnv() != null && !svc.portEnv().isBlank()) {
            sb.append(", portEnv=\"").append(escapeQuoted(svc.portEnv())).append('"');
        }
        if (svc.readyUrl() != null && !svc.readyUrl().isBlank()) {
            sb.append(", readyUrl=\"").append(escapeQuoted(svc.readyUrl())).append('"');
        }
        if (svc.readyPattern() != null && !svc.readyPattern().isBlank()) {
            sb.append(", readyPattern=\"").append(escapeQuoted(svc.readyPattern())).append('"');
        }
        sb.append(')');
        return sb.toString();
    }

    private static String escapeQuoted(String text) {
        return text == null ? "" : text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String handleStart(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: start 缺少参数 name";
        }
        if (args.command() == null || args.command().isBlank()) {
            return "ERROR: start 缺少参数 command";
        }
        SavedStartConfig config = new SavedStartConfig(args.command(), args.workdir(), args.port(),
            Boolean.TRUE.equals(args.autoPort()), args.portEnv(), args.env(), args.readyUrl(), args.readyPort(),
            args.readyPattern(), args.readyTimeoutSeconds());
        return startWithConfig(args.name().strip(), config);
    }

    private String handleRestart(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: restart 缺少参数 name";
        }
        String name = args.name().strip();
        SavedStartConfig previous = lookupSavedConfig(name);
        if (previous == null) {
            return "ERROR: 当前会话没有服务 \"" + name + "\" 的历史启动配置，无法 restart；请先用 action=\"start\" 启动";
        }
        SavedStartConfig merged = mergeRestartConfig(previous, args);
        return startWithConfig(name, merged);
    }

    private String startWithConfig(String name, SavedStartConfig config) {
        String currentRunId = runIdSupplier == null ? "" : runIdSupplier.get();
        var request = new ServiceHarness.StartRequest(sessionId, currentRunId, name, config.command(), paths,
            config.workdir(), config.port(), config.autoPort(), config.portEnv(), config.env(), config.readyUrl(),
            config.readyPort(), config.readyPattern(), config.readyTimeoutSeconds(), sandboxEnabled, sandboxMode);
        ServiceHarness.ServiceOutcome outcome = harness.start(request);
        if (outcome.ok() || outcome.service() != null) {
            rememberConfig(name, config);
        }
        return renderOutcome(outcome);
    }

    private SavedStartConfig mergeRestartConfig(SavedStartConfig previous, Args overrides) {
        String command =
            overrides.command() != null && !overrides.command().isBlank() ? overrides.command() : previous.command();
        String workdir =
            overrides.workdir() != null && !overrides.workdir().isBlank() ? overrides.workdir() : previous.workdir();
        Integer port = overrides.port() != null ? overrides.port() : previous.port();
        boolean autoPort = overrides.autoPort() != null ? overrides.autoPort() : previous.autoPort();
        String portEnv =
            overrides.portEnv() != null && !overrides.portEnv().isBlank() ? overrides.portEnv() : previous.portEnv();
        Map<String, String> env = overrides.env() != null ? overrides.env() : previous.env();
        String readyUrl = overrides.readyUrl() != null && !overrides.readyUrl().isBlank() ? overrides.readyUrl()
            : previous.readyUrl();
        Integer readyPort = overrides.readyPort() != null ? overrides.readyPort() : previous.readyPort();
        String readyPattern = overrides.readyPattern() != null && !overrides.readyPattern().isBlank()
            ? overrides.readyPattern() : previous.readyPattern();
        Integer readyTimeout =
            overrides.readyTimeoutSeconds() != null ? overrides.readyTimeoutSeconds() : previous.readyTimeoutSeconds();
        return new SavedStartConfig(command, workdir, port, autoPort, portEnv, env, readyUrl, readyPort, readyPattern,
            readyTimeout);
    }

    private void rememberConfig(String name, SavedStartConfig config) {
        if (SESSION_CONFIGS.size() >= MAX_CACHED_SESSIONS && !SESSION_CONFIGS.containsKey(sessionId)) {
            SESSION_CONFIGS.clear();
        }
        SESSION_CONFIGS.computeIfAbsent(sessionId, ignored -> new ConcurrentHashMap<>()).put(name, config);
    }

    private SavedStartConfig lookupSavedConfig(String name) {
        Map<String, SavedStartConfig> map = SESSION_CONFIGS.get(sessionId);
        if (map != null && map.containsKey(name)) {
            return map.get(name);
        }
        // 回退：若服务是经由 ServiceHarness 直接启动，尝试从运行信息重建基本重启配置
        ServiceHarness.ServiceOutcome status = harness.status(sessionId, name);
        if (status.ok() && status.service() != null && status.service().command() != null
            && !status.service().command().isBlank()) {
            ServiceHarness.ServiceInfo info = status.service();
            String relWorkdir = null;
            if (info.workdir() != null && !info.workdir().isBlank()) {
                try {
                    Path resolved = Path.of(info.workdir()).toAbsolutePath().normalize();
                    if (resolved.startsWith(paths.root()) && !resolved.equals(paths.root())) {
                        relWorkdir = paths.root().relativize(resolved).toString().replace('\\', '/');
                    }
                } catch (RuntimeException ignored) {
                    relWorkdir = null;
                }
            }
            return new SavedStartConfig(info.command(), relWorkdir, info.port(), info.port() != null, info.portEnv(),
                Map.of(), info.url() != null && !info.url().isBlank() ? info.url() : null, null, null, null);
        }
        return null;
    }

    private String handleStatus(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: status 缺少参数 name";
        }
        return renderOutcome(harness.status(sessionId, args.name()));
    }

    private String handleLogs(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: logs 缺少参数 name";
        }
        boolean tailMode = args.tail() != null ? args.tail() : args.offset() == null;
        int limit = args.limit() == null ? ServiceHarness.DEFAULT_LOG_LIMIT : args.limit();
        String grep = args.grep() == null || args.grep().isBlank() ? null : args.grep().strip();
        if (!tailMode && grep == null) {
            long offset = args.offset() == null ? 0L : args.offset();
            ServiceHarness.ServiceLogs logs = harness.logs(sessionId, args.name(), offset, limit);
            if (!logs.ok()) {
                return "ERROR: " + logs.error();
            }
            return formatLogsOutput(logs, "offset", null);
        }
        return readTailOrFilteredLogs(args.name(), tailMode, args.offset() == null ? 0L : args.offset(), limit, grep);
    }

    private String readTailOrFilteredLogs(String name, boolean tailMode, long startOffset, int limit, String grep) {
        int boundedLimit = Math.max(1, Math.min(limit, ServiceHarness.MAX_LOG_LIMIT));
        int windowCap = grep != null ? Math.max(boundedLimit * 8, 65_536) : boundedLimit;
        long cursor = tailMode ? 0L : Math.max(0L, startOffset);
        String taskId = "";
        boolean eof = true;
        long bufferStartOffset = cursor;
        long endOffset = cursor;
        StringBuilder buffer = new StringBuilder();
        boolean sawAny = false;

        for (int chunkIdx = 0; chunkIdx < MAX_LOG_SCAN_CHUNKS; chunkIdx++) {
            ServiceHarness.ServiceLogs chunk = harness.logs(sessionId, name, cursor, ServiceHarness.MAX_LOG_LIMIT);
            if (!chunk.ok()) {
                return "ERROR: " + chunk.error();
            }
            if (!sawAny) {
                taskId = chunk.taskId();
                bufferStartOffset = chunk.offset();
                sawAny = true;
            }
            if (!chunk.text().isEmpty()) {
                buffer.append(chunk.text());
                if (tailMode && buffer.length() > windowCap) {
                    int drop = buffer.length() - windowCap;
                    buffer.delete(0, drop);
                    bufferStartOffset += drop;
                }
            }
            endOffset = chunk.nextOffset();
            eof = chunk.eof();
            if (chunk.eof() || chunk.nextOffset() <= cursor) {
                break;
            }
            cursor = chunk.nextOffset();
            if (!tailMode && grep == null && buffer.length() >= boundedLimit) {
                eof = false;
                break;
            }
        }

        String raw = buffer.toString();
        boolean truncated = bufferStartOffset > (tailMode ? 0L : Math.max(0L, startOffset));
        long reportedOffset = bufferStartOffset;
        String finalText;

        if (grep != null) {
            String lowerNeedle = grep.toLowerCase(Locale.ROOT);
            String[] lines = raw.split("\n", -1);
            List<String> matched = new ArrayList<>();
            for (String line : lines) {
                if (line.toLowerCase(Locale.ROOT).contains(lowerNeedle)) {
                    matched.add(line);
                }
            }
            if (matched.isEmpty()) {
                finalText = "（在最近 " + raw.length() + " 字符日志中未匹配到 \"" + grep + "\"）";
            } else {
                String joined = String.join("\n", matched);
                if (joined.length() > boundedLimit) {
                    truncated = true;
                    finalText = tailMode ? sliceTail(joined, boundedLimit) : joined.substring(0, boundedLimit);
                } else {
                    finalText = joined;
                }
            }
        } else if (tailMode && raw.length() > boundedLimit) {
            int cut = raw.length() - boundedLimit;
            finalText = raw.substring(cut);
            reportedOffset = bufferStartOffset + cut;
            truncated = true;
        } else if (!tailMode && raw.length() > boundedLimit) {
            finalText = raw.substring(0, boundedLimit);
            truncated = true;
        } else {
            finalText = raw;
        }

        ServiceHarness.ServiceLogs assembled = new ServiceHarness.ServiceLogs(true, name, taskId, reportedOffset,
            endOffset, finalText, eof, truncated, "");
        return formatLogsOutput(assembled, tailMode ? "tail" : "offset", grep);
    }

    private static String sliceTail(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        int start = text.length() - limit;
        int nl = text.indexOf('\n', start);
        if (nl >= 0 && nl + 1 < text.length() && (text.length() - (nl + 1)) >= limit / 2) {
            return text.substring(nl + 1);
        }
        return text.substring(start);
    }

    private static String formatLogsOutput(ServiceHarness.ServiceLogs logs, String mode, String grep) {
        String sandboxHint = CommandToolSupport.nestedSandboxHint(logs.text(), null);
        String prefix = sandboxHint.isEmpty() ? "" : sandboxHint + "\n";
        StringBuilder out = new StringBuilder(prefix);
        out.append("服务名: ").append(logs.name()).append('\n');
        out.append("任务ID: ").append(logs.taskId()).append('\n');
        out.append("模式: ").append(mode);
        if (grep != null) {
            out.append(" (grep=").append(grep).append(')');
        }
        out.append('\n');
        out.append("offset: ").append(logs.offset()).append('\n');
        out.append("nextOffset: ").append(logs.nextOffset()).append('\n');
        out.append("eof: ").append(logs.eof()).append('\n');
        out.append("truncated: ").append(logs.truncated()).append('\n');
        out.append("输出:\n").append(logs.text());
        return out.toString();
    }

    private String handleStop(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: stop 缺少参数 name";
        }
        return renderOutcome(harness.stop(sessionId, args.name()));
    }

    private String handleStopAll() {
        List<ServiceHarness.ServiceInfo> stopped = harness.stopAll(sessionId);
        if (stopped.isEmpty()) {
            return "当前会话没有需要停止的受管服务。";
        }
        StringBuilder out = new StringBuilder("已停止当前会话的 ").append(stopped.size()).append(" 个受管服务：\n");
        for (ServiceHarness.ServiceInfo info : stopped) {
            out.append("- ").append(info.name()).append(" (").append(info.taskId()).append(", ").append(info.status())
                .append(")\n");
        }
        return out.toString().stripTrailing();
    }

    private String handleList() {
        List<ServiceHarness.ServiceInfo> list = harness.list(sessionId);
        if (list.isEmpty()) {
            return "当前会话没有受管服务。";
        }
        long active = list.stream()
            .filter(info -> info.status() == ServiceHarness.ServiceStatus.READY
                || info.status() == ServiceHarness.ServiceStatus.RUNNING
                || info.status() == ServiceHarness.ServiceStatus.STARTING)
            .count();
        StringBuilder out =
            new StringBuilder("共 ").append(list.size()).append(" 个受管服务，其中运行中 ").append(active).append(" 个\n");
        out.append("服务名\t状态\tPID\t端口\tURL\t任务ID\n");
        for (ServiceHarness.ServiceInfo info : list) {
            out.append(info.name()).append('\t').append(info.status()).append('\t')
                .append(info.pid() == null ? "" : info.pid()).append('\t')
                .append(info.port() == null ? "" : info.port()).append('\t')
                .append(info.url() == null ? "" : info.url()).append('\t').append(info.taskId()).append('\n');
        }
        return out.toString().stripTrailing();
    }

    private static String renderOutcome(ServiceHarness.ServiceOutcome outcome) {
        StringBuilder out = new StringBuilder();
        if (!outcome.ok()) {
            out.append("ERROR: ").append(outcome.message());
        } else if (!outcome.message().isBlank()) {
            out.append(outcome.message());
        }
        ServiceHarness.ServiceInfo info = outcome.service();
        if (info != null) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append("服务名: ").append(info.name()).append('\n');
            out.append("状态: ").append(info.status()).append('\n');
            out.append("任务ID: ").append(info.taskId()).append('\n');
            if (info.pid() != null) {
                out.append("PID: ").append(info.pid()).append('\n');
            }
            if (info.port() != null) {
                out.append("端口: ").append(info.port());
                if (info.portEnv() != null && !info.portEnv().isBlank()) {
                    out.append(" (").append(info.portEnv()).append('=').append(info.port()).append(')');
                }
                out.append('\n');
            }
            if (info.url() != null && !info.url().isBlank()) {
                out.append("URL: ").append(info.url()).append('\n');
            }
            out.append("工作目录: ").append(info.workdir()).append('\n');
            out.append("命令: ").append(info.command()).append('\n');
            if (info.readyCheck() != null && !info.readyCheck().isBlank()) {
                out.append("就绪检查: ").append(info.readyCheck()).append('\n');
            }
            if (info.exitCode() != null) {
                out.append("退出码: ").append(info.exitCode()).append('\n');
            }
            if (info.detail() != null && !info.detail().isBlank() && !info.detail().equals(outcome.message())) {
                out.append("详情: ").append(info.detail()).append('\n');
            }
            out.append("日志: manage_service(action=\"logs\", name=\"").append(info.name()).append("\", tail=true)");
        }
        if (outcome.logTail() != null && !outcome.logTail().isBlank()) {
            out.append("\n输出尾部:\n").append(outcome.logTail());
        }
        return out.toString();
    }

    private Map<String, Object> resolveEffectiveStartMap(Map<String, Object> args, String action) {
        if (!"restart".equals(action) || args == null) {
            return args;
        }
        String name = ToolSupport.stringArg(args, "name");
        if (name == null || name.isBlank()) {
            return args;
        }
        SavedStartConfig saved = lookupSavedConfig(name.strip());
        if (saved == null) {
            return args;
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("command", saved.command());
        if (saved.workdir() != null) {
            merged.put("workdir", saved.workdir());
        }
        if (saved.port() != null) {
            merged.put("port", saved.port());
        }
        merged.put("autoPort", saved.autoPort());
        if (saved.portEnv() != null) {
            merged.put("portEnv", saved.portEnv());
        }
        if (saved.readyUrl() != null) {
            merged.put("readyUrl", saved.readyUrl());
        }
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

    private static boolean isStartLike(String action) {
        return "start".equals(action) || "restart".equals(action);
    }

    private static String rawAction(Map<String, Object> args) {
        String action = ToolSupport.stringArg(args, "action");
        return action == null ? null : action.toLowerCase(Locale.ROOT);
    }
}
