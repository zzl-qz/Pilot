package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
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
        RunCommandTool.Preparation prep = prepareForAction(args);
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
        boolean hasPort =
            effective != null && (effective.get("port") != null || Boolean.TRUE.equals(effective.get("autoPort")));
        return readyUrl != null && ServiceReadinessProbe.validateStaticReadyUrl(readyUrl,
            ToolSupport.stringArg(effective, "portEnv"), hasPort) != null;
    }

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

    private RunCommandTool.Preparation prepareForAction(Map<String, Object> args) {
        String action = rawAction(args);
        return isStartLike(action) ? prepareStart(resolveEffectiveStartMap(args, action)) : null;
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
            out.append(i + 1).append(". ").append(svc.name()).append(" [").append(svc.kind()).append("]\n   目录: ")
                .append(workdir).append("\n   命令: ").append(svc.command()).append('\n');
            out.append(svc.defaultPort() > 0 ? "   默认端口: " + svc.defaultPort() + " (portEnv=" + svc.portEnv() + ")\n"
                : "   端口环境变量: " + svc.portEnv() + "\n");
            appendIfNonBlank(out, "   就绪地址: ", svc.readyUrl());
            appendIfNonBlank(out, "   就绪日志: ", svc.readyPattern());
            out.append("   来源: ").append(svc.source()).append("\n   启动建议: ").append(buildStartSuggestion(svc, workdir))
                .append('\n');
        }
        return out.toString().stripTrailing();
    }

    private static void appendIfNonBlank(StringBuilder out, String label, String value) {
        if (value != null && !value.isBlank()) {
            out.append(label).append(value).append('\n');
        }
    }

    private static String rebaseWorkdir(String basePrefix, String detectedWorkdir) {
        if (basePrefix == null || basePrefix.isBlank()) {
            return detectedWorkdir == null || detectedWorkdir.isBlank() ? "." : detectedWorkdir;
        }
        return detectedWorkdir == null || detectedWorkdir.isBlank() || ".".equals(detectedWorkdir) ? basePrefix
            : basePrefix + "/" + detectedWorkdir;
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
        appendQuotedArg(sb, "portEnv", svc.portEnv());
        appendQuotedArg(sb, "readyUrl", svc.readyUrl());
        appendQuotedArg(sb, "readyPattern", svc.readyPattern());
        return sb.append(')').toString();
    }

    private static void appendQuotedArg(StringBuilder sb, String key, String value) {
        if (value != null && !value.isBlank()) {
            sb.append(", ").append(key).append("=\"").append(escapeQuoted(value)).append('"');
        }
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
        return startWithConfig(args.name().strip(),
            new SavedStartConfig(args.command(), args.workdir(), args.port(), Boolean.TRUE.equals(args.autoPort()),
                args.portEnv(), args.env(), args.readyUrl(), args.readyPort(), args.readyPattern(),
                args.readyTimeoutSeconds()));
    }

    private String handleRestart(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: restart 缺少参数 name";
        }
        String name = args.name().strip();
        SavedStartConfig previous = lookupSavedConfig(name);
        return previous == null ? "ERROR: 当前会话没有服务 \"" + name + "\" 的历史启动配置，无法 restart；请先用 action=\"start\" 启动"
            : startWithConfig(name, mergeRestartConfig(previous, args));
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

    private static String firstNonBlank(String preferred, String fallback) {
        return preferred != null && !preferred.isBlank() ? preferred : fallback;
    }

    private SavedStartConfig mergeRestartConfig(SavedStartConfig prev, Args o) {
        return new SavedStartConfig(firstNonBlank(o.command(), prev.command()),
            firstNonBlank(o.workdir(), prev.workdir()), o.port() != null ? o.port() : prev.port(),
            o.autoPort() != null ? o.autoPort() : prev.autoPort(), firstNonBlank(o.portEnv(), prev.portEnv()),
            o.env() != null ? o.env() : prev.env(), firstNonBlank(o.readyUrl(), prev.readyUrl()),
            o.readyPort() != null ? o.readyPort() : prev.readyPort(),
            firstNonBlank(o.readyPattern(), prev.readyPattern()),
            o.readyTimeoutSeconds() != null ? o.readyTimeoutSeconds() : prev.readyTimeoutSeconds());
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

    private String handleStatus(Args args) {
        return args.name() == null || args.name().isBlank() ? "ERROR: status 缺少参数 name"
            : renderOutcome(harness.status(sessionId, args.name()));
    }

    private String handleLogs(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: logs 缺少参数 name";
        }
        boolean tailMode = args.tail() != null ? args.tail() : args.offset() == null;
        int limit = args.limit() == null ? ServiceHarness.DEFAULT_LOG_LIMIT : args.limit();
        String grep = args.grep() == null || args.grep().isBlank() ? null : args.grep().strip();
        if (!tailMode && grep == null) {
            ServiceHarness.ServiceLogs logs =
                harness.logs(sessionId, args.name(), args.offset() == null ? 0L : args.offset(), limit);
            return logs.ok() ? formatLogsOutput(logs, "offset", null) : "ERROR: " + logs.error();
        }
        return readTailOrFilteredLogs(args.name(), tailMode, args.offset() == null ? 0L : args.offset(), limit, grep);
    }

    private record ScannedLogs(String taskId, long startOffset, long endOffset, String raw, boolean eof, String error) {
    }

    private String readTailOrFilteredLogs(String name, boolean tailMode, long startOffset, int limit, String grep) {
        int boundedLimit = Math.max(1, Math.min(limit, ServiceHarness.MAX_LOG_LIMIT));
        int windowCap = grep != null ? Math.max(boundedLimit * 8, 65_536) : boundedLimit;
        long initialCursor = tailMode ? 0L : Math.max(0L, startOffset);
        ScannedLogs scanned = scanLogWindow(name, tailMode, initialCursor, windowCap, boundedLimit, grep == null);
        if (scanned.error() != null) {
            return "ERROR: " + scanned.error();
        }
        return formatLogsOutput(buildAssembledLogs(name, scanned, tailMode, initialCursor, boundedLimit, grep),
            tailMode ? "tail" : "offset", grep);
    }

    private ScannedLogs scanLogWindow(String name, boolean tailMode, long initialCursor, int windowCap,
        int boundedLimit, boolean stopAtLimit) {
        long cursor = initialCursor;
        long bufferStart = cursor;
        long endOffset = cursor;
        String taskId = "";
        boolean eof = true;
        boolean sawAny = false;
        StringBuilder buffer = new StringBuilder();
        for (int i = 0; i < MAX_LOG_SCAN_CHUNKS; i++) {
            ServiceHarness.ServiceLogs chunk = harness.logs(sessionId, name, cursor, ServiceHarness.MAX_LOG_LIMIT);
            if (!chunk.ok()) {
                return new ScannedLogs("", 0L, 0L, "", true, chunk.error());
            }
            if (!sawAny) {
                taskId = chunk.taskId();
                bufferStart = chunk.offset();
                sawAny = true;
            }
            if (!chunk.text().isEmpty()) {
                buffer.append(chunk.text());
                if (tailMode && buffer.length() > windowCap) {
                    int drop = buffer.length() - windowCap;
                    buffer.delete(0, drop);
                    bufferStart += drop;
                }
            }
            endOffset = chunk.nextOffset();
            eof = chunk.eof();
            if (eof || endOffset <= cursor) {
                break;
            }
            cursor = endOffset;
            if (!tailMode && stopAtLimit && buffer.length() >= boundedLimit) {
                eof = false;
                break;
            }
        }
        return new ScannedLogs(taskId, bufferStart, endOffset, buffer.toString(), eof, null);
    }

    private static ServiceHarness.ServiceLogs buildAssembledLogs(String name, ScannedLogs scanned, boolean tailMode,
        long initialCursor, int boundedLimit, String grep) {
        String raw = scanned.raw();
        boolean truncated = scanned.startOffset() > initialCursor;
        long reportedOffset = scanned.startOffset();
        String finalText = raw;
        if (grep != null) {
            String filtered = filterLogLines(raw, grep);
            if (filtered == null) {
                finalText = "（在最近 " + raw.length() + " 字符日志中未匹配到 \"" + grep + "\"）";
            } else if (filtered.length() > boundedLimit) {
                truncated = true;
                finalText = tailMode ? sliceTail(filtered, boundedLimit) : filtered.substring(0, boundedLimit);
            } else {
                finalText = filtered;
            }
        } else if (raw.length() > boundedLimit) {
            truncated = true;
            int cut = tailMode ? raw.length() - boundedLimit : 0;
            finalText = tailMode ? raw.substring(cut) : raw.substring(0, boundedLimit);
            reportedOffset += cut;
        }
        return new ServiceHarness.ServiceLogs(true, name, scanned.taskId(), reportedOffset, scanned.endOffset(),
            finalText, scanned.eof(), truncated, "");
    }

    private static String filterLogLines(String raw, String grep) {
        String needle = grep.toLowerCase(Locale.ROOT);
        List<String> matched =
            Arrays.stream(raw.split("\n", -1)).filter(line -> line.toLowerCase(Locale.ROOT).contains(needle)).toList();
        return matched.isEmpty() ? null : String.join("\n", matched);
    }

    private static String sliceTail(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        int start = text.length() - limit;
        int nl = text.indexOf('\n', start);
        return nl >= 0 && nl + 1 < text.length() && (text.length() - (nl + 1)) >= limit / 2 ? text.substring(nl + 1)
            : text.substring(start);
    }

    private static String formatLogsOutput(ServiceHarness.ServiceLogs logs, String mode, String grep) {
        String hint = CommandToolSupport.nestedSandboxHint(logs.text(), null);
        StringBuilder out = new StringBuilder(hint.isEmpty() ? "" : hint + "\n");
        out.append("服务名: ").append(logs.name()).append("\n任务ID: ").append(logs.taskId()).append("\n模式: ").append(mode);
        if (grep != null) {
            out.append(" (grep=").append(grep).append(')');
        }
        return out.append("\noffset: ").append(logs.offset()).append("\nnextOffset: ").append(logs.nextOffset())
            .append("\neof: ").append(logs.eof()).append("\ntruncated: ").append(logs.truncated()).append("\n输出:\n")
            .append(logs.text()).toString();
    }

    private String handleStop(Args args) {
        return args.name() == null || args.name().isBlank() ? "ERROR: stop 缺少参数 name"
            : renderOutcome(harness.stop(sessionId, args.name()));
    }

    private String handleStopAll() {
        List<ServiceHarness.ServiceInfo> stopped = harness.stopAll(sessionId);
        if (stopped.isEmpty()) {
            return "当前会话没有需要停止的受管服务。";
        }
        StringBuilder out = new StringBuilder("已停止当前会话的 ").append(stopped.size()).append(" 个受管服务：\n");
        stopped.forEach(i -> out.append("- ").append(i.name()).append(" (").append(i.taskId()).append(", ")
            .append(i.status()).append(")\n"));
        return out.toString().stripTrailing();
    }

    private String handleList() {
        List<ServiceHarness.ServiceInfo> list = harness.list(sessionId);
        if (list.isEmpty()) {
            return "当前会话没有受管服务。";
        }
        long active = list.stream()
            .filter(i -> i.status() == ServiceHarness.ServiceStatus.READY
                || i.status() == ServiceHarness.ServiceStatus.RUNNING
                || i.status() == ServiceHarness.ServiceStatus.STARTING)
            .count();
        StringBuilder out = new StringBuilder("共 ").append(list.size()).append(" 个受管服务，其中运行中 ").append(active)
            .append(" 个\n服务名\t状态\tPID\t端口\tURL\t任务ID\n");
        for (ServiceHarness.ServiceInfo i : list) {
            out.append(i.name()).append('\t').append(i.status()).append('\t').append(i.pid() == null ? "" : i.pid())
                .append('\t').append(i.port() == null ? "" : i.port()).append('\t')
                .append(i.url() == null ? "" : i.url()).append('\t').append(i.taskId()).append('\n');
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
            out.append("服务名: ").append(info.name()).append("\n状态: ").append(info.status()).append("\n任务ID: ")
                .append(info.taskId()).append('\n');
            if (info.pid() != null) {
                out.append("PID: ").append(info.pid()).append('\n');
            }
            if (info.port() != null) {
                String envSuffix = info.portEnv() != null && !info.portEnv().isBlank()
                    ? " (" + info.portEnv() + "=" + info.port() + ")" : "";
                out.append("端口: ").append(info.port()).append(envSuffix).append('\n');
            }
            appendIfNonBlank(out, "URL: ", info.url());
            out.append("工作目录: ").append(info.workdir()).append("\n命令: ").append(info.command()).append('\n');
            appendIfNonBlank(out, "就绪检查: ", info.readyCheck());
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
        String name = "restart".equals(action) && args != null ? ToolSupport.stringArg(args, "name") : null;
        SavedStartConfig saved = name == null || name.isBlank() ? null : lookupSavedConfig(name.strip());
        if (saved == null) {
            return args;
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("command", saved.command());
        merged.put("autoPort", saved.autoPort());
        putIfNotNull(merged, "workdir", saved.workdir());
        putIfNotNull(merged, "port", saved.port());
        putIfNotNull(merged, "portEnv", saved.portEnv());
        putIfNotNull(merged, "readyUrl", saved.readyUrl());
        merged.putAll(args);
        return merged;
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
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
