package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * <p>用于在工作区内安全探测、启动、就绪探活、查看状态/日志并回收本地开发或测试服务：
 * 支持 {@code detect} / {@code start} / {@code status} / {@code logs} / {@code stop} / {@code stop_all} / {@code list}；
 * 自动处理端口防冲突（{@code autoPort=true}）、有界就绪探活（仅限本机回环防 SSRF）、早退快返与整棵进程树清理。
 */
@ToolMeta(name = ToolNames.MANAGE_SERVICE)
public final class ManageServiceTool extends BoundTool<ManageServiceTool.Args> {
    private static final Set<String> READ_ONLY_ACTIONS = Set.of("status", "logs", "list", "detect");
    private static final Set<String> ALL_ACTIONS =
        Set.of("start", "status", "logs", "stop", "stop_all", "list", "detect");

    public record Args(@Param(required = true, enumValues = {
        "start", "status", "logs", "stop", "stop_all", "list", "detect"},
        desc = "要执行的动作：detect 只读探测可启动服务与建议参数、start 启动并就绪探活、status 查状态、logs 增量读日志、stop 停单个服务、stop_all 停当前会话全部服务、list 列出服务") String action,
        @Param(required = false, desc = "服务名称（1-64 位字母数字._-，start / status / logs / stop 必填）") String name,
        @Param(required = false, desc = "start 必填：启动服务的完整命令（受与 run_command 相同的安全策略与 OS 沙箱约束）") String command,
        @Param(required = false, desc = "可选：工作区内相对目录，默认根目录") String workdir,
        @Param(required = false, min = 1, max = 65535,
            desc = "可选：首选监听端口；配 autoPort=true 时端口空闲优先绑定该端口，仅被占用时才自动改分配空闲回环端口") Integer port,
        @Param(required = false,
            desc = "可选：为 true 时优先使用空闲的 port（或探测到的默认端口），冲突或未指定时自动分配空闲回环端口并注入 portEnv（默认 PORT）") Boolean autoPort,
        @Param(required = false, desc = "可选：端口注入的环境变量名，默认 PORT") String portEnv,
        @Param(required = false, desc = "可选：附加环境变量键值映射（禁止覆盖 PATH/LD_*/DYLD_*/PILOT_* 等危险变量）") Map<String, String> env,
        @Param(required = false,
            desc = "可选：HTTP 就绪探活地址（仅限本机回环 127.0.0.1 / localhost / [::1]，支持 ${PORT} 占位符）") String readyUrl,
        @Param(required = false, min = 1, max = 65535, desc = "可选：TCP 回环就绪探活端口") Integer readyPort,
        @Param(required = false, desc = "可选：日志正则就绪匹配模式") String readyPattern,
        @Param(required = false, min = 1, max = ServiceHarness.MAX_READY_TIMEOUT_SECONDS, clamp = true,
            desc = "可选：就绪探活超时秒数，默认 30，硬上限 120") Integer readyTimeoutSeconds,
        @Param(required = false, min = 0, desc = "logs 动作日志读取起始 offset，默认 0") Long offset,
        @Param(required = false, min = 1, max = ServiceHarness.MAX_LOG_LIMIT, clamp = true,
            desc = "logs 动作最多读取字符数，默认 8000，最大 32000") Integer limit){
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
        return "管理本地开发/测试服务的完整生命周期（detect / start / status / logs / stop / stop_all / list）。"
            + "面对陌生项目优先调用 action=\"detect\"（只读免审批）自动探测前后端/API 可启动服务及推荐启动参数；"
            + "启动服务优先传 autoPort=true（自动分配空闲回环端口并注入 PORT 或 portEnv，readyUrl 支持 ${PORT} 占位符）并配置 readyUrl / readyPort / readyPattern 做有界就绪探活；"
            + "readyUrl 严格仅允许本机回环地址（127.0.0.1 / localhost / [::1]）。进程在就绪前崩溃会立即返回退出码与日志尾部，同名再次 start 自动替换旧实例；"
            + "每会话最多 6 个活跃服务，单 run 同名最多重启 5 次；服务跨运行保留，会话删除或应用退出时自动回收整棵进程树。";
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        String action = rawAction(args);
        if (action == null || !ALL_ACTIONS.contains(action) || READ_ONLY_ACTIONS.contains(action)) {
            return true;
        }
        return "start".equals(action) && hardBlocked(args);
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        if (!"start".equals(rawAction(args))) {
            return false;
        }
        RunCommandTool.Preparation prep = prepareStart(args);
        return prep != null && prep.error() == null && prep.prepared().confirmReason() != null;
    }

    @Override
    public boolean hardBlocked(Map<String, Object> args) {
        if (!"start".equals(rawAction(args))) {
            return false;
        }
        RunCommandTool.Preparation prep = prepareStart(args);
        if (prep != null && prep.error() != null && !prep.error().contains("Windows 上执行命令需要 PowerShell")) {
            return true;
        }
        String readyUrl = ToolSupport.stringArg(args, "readyUrl");
        if (readyUrl != null) {
            String portEnv = ToolSupport.stringArg(args, "portEnv");
            boolean hasPort = args != null && (args.get("port") != null || Boolean.TRUE.equals(args.get("autoPort")));
            if (ServiceReadinessProbe.validateStaticReadyUrl(readyUrl, portEnv, hasPort) != null) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        if (!"start".equals(rawAction(args))) {
            return null;
        }
        RunCommandTool.Preparation prep = prepareStart(args);
        if (prep == null || prep.error() != null || prep.prepared().confirmReason() == null) {
            return null;
        }
        String raw = ToolSupport.stringArg(args, "command");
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
        String currentRunId = runIdSupplier == null ? "" : runIdSupplier.get();
        var request =
            new ServiceHarness.StartRequest(sessionId, currentRunId, args.name(), args.command(), paths, args.workdir(),
                args.port(), Boolean.TRUE.equals(args.autoPort()), args.portEnv(), args.env(), args.readyUrl(),
                args.readyPort(), args.readyPattern(), args.readyTimeoutSeconds(), sandboxEnabled, sandboxMode);
        ServiceHarness.ServiceOutcome outcome = harness.start(request);
        return renderOutcome(outcome);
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
        long offset = args.offset() == null ? 0L : args.offset();
        int limit = args.limit() == null ? ServiceHarness.DEFAULT_LOG_LIMIT : args.limit();
        ServiceHarness.ServiceLogs logs = harness.logs(sessionId, args.name(), offset, limit);
        if (!logs.ok()) {
            return "ERROR: " + logs.error();
        }
        String sandboxHint = CommandToolSupport.nestedSandboxHint(logs.text(), null);
        String prefix = sandboxHint.isEmpty() ? "" : sandboxHint + "\n";
        return prefix + "服务名: " + logs.name() + "\n任务ID: " + logs.taskId() + "\noffset: " + logs.offset()
            + "\nnextOffset: " + logs.nextOffset() + "\neof: " + logs.eof() + "\ntruncated: " + logs.truncated()
            + "\n输出:\n" + logs.text();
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
            out.append("日志: manage_service(action=\"logs\", name=\"").append(info.name()).append("\", offset=0)");
        }
        if (outcome.logTail() != null && !outcome.logTail().isBlank()) {
            out.append("\n输出尾部:\n").append(outcome.logTail());
        }
        return out.toString();
    }

    private RunCommandTool.Preparation prepareStart(Map<String, Object> args) {
        String command = ToolSupport.stringArg(args, "command");
        if (command == null) {
            return null;
        }
        String workdir = ToolSupport.stringArg(args, "workdir");
        return RunCommandTool.forService(paths, sandboxEnabled, sandboxMode).prepareForService(command, workdir, false);
    }

    private static String rawAction(Map<String, Object> args) {
        String action = ToolSupport.stringArg(args, "action");
        return action == null ? null : action.toLowerCase(Locale.ROOT);
    }
}
