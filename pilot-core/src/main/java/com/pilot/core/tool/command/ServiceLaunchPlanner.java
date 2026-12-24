package com.pilot.core.tool.command;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import com.pilot.core.exec.OsSandbox;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 受管服务启动计划器：负责启动请求校验、结合工作区探测结果解析首选回环端口（空闲优先，冲突降级），
 * 以及在就绪探测期从日志动态识别实际监听端口并重定目标
 */
@Slf4j
final class ServiceLaunchPlanner {

    private static final int MAX_READY_PATTERN_CHARS = 256; // readyPattern 正则长度上限
    private static final int ACTUAL_PORT_LOG_TAIL_CHARS = 8_192; // 识别实际监听端口时读取的日志尾部字符上限
    private static final List<Pattern> ACTUAL_PORT_PATTERNS = List.of(Pattern.compile(
        "(?i)listening\\s+on\\s+(?:https?://)?(?:0\\.0\\.0\\.0|127\\.0\\.0\\.1|localhost|\\[::\\]|\\[::1\\]):(\\d{1,5})\\b"),
        Pattern.compile("(?i)Local:\\s+https?://(?:127\\.0\\.0\\.1|localhost|\\[::1\\]):(\\d{1,5})\\b"),
        Pattern.compile("(?i)Tomcat\\s+started\\s+on\\s+port(?:\\(s\\)|s)?:?\\s*(\\d{1,5})\\b"),
        Pattern.compile("(?i)Netty\\s+started\\s+on\\s+port(?:\\(s\\)|s)?:?\\s*(\\d{1,5})\\b"),
        Pattern.compile("(?i)started\\s+on\\s+port(?:\\(s\\)|s)?:?\\s*(\\d{1,5})\\b")); // 常见服务启动日志端口提取模式

    @Getter
    static class ValidatedStart {
        private final String sessionId; // 规范化后的会话标识
        private final String runId; // 规范化后的运行标识
        private final String name; // 规范化后的服务名
        private final RunCommandTool launcher; // 服务启动命令执行器
        private final RunCommandTool.Prepared prepared; // 通过安全校验的命令准备结果
        private final String portEnv; // 端口环境变量名
        private final String rawReadyUrl; // 原始就绪探活 URL（可空）
        private final Pattern readyPattern; // 编译后的日志就绪正则（可空）
        private final String rawReadyPattern; // 原始日志就绪正则文本（可空）
        private final int readyTimeoutSeconds; // 就绪探活超时秒数
        private final ServiceHarness.StartRequest request; // 原始启动请求
        private final String error; // 校验失败原因（通过时为 null）

        ValidatedStart(String sessionId, String runId, String name, RunCommandTool launcher,
            RunCommandTool.Prepared prepared, String portEnv, String rawReadyUrl, Pattern readyPattern,
            String rawReadyPattern, int readyTimeoutSeconds, ServiceHarness.StartRequest request, String error) {
            this.sessionId = sessionId;
            this.runId = runId;
            this.name = name;
            this.launcher = launcher;
            this.prepared = prepared;
            this.portEnv = portEnv;
            this.rawReadyUrl = rawReadyUrl;
            this.readyPattern = readyPattern;
            this.rawReadyPattern = rawReadyPattern;
            this.readyTimeoutSeconds = readyTimeoutSeconds;
            this.request = request;
            this.error = error;
        }

        static ValidatedStart error(String message) {
            return new ValidatedStart(null, null, null, null, null, null, null, null, null, 0, null, message);
        }
    }

    @Getter
    static class LaunchPlan {
        private final Integer resolvedPort; // 实际分配的回环端口（可空）
        private final String injectedPortEnv; // 实际注入的端口环境变量名（可空）
        private final ServiceReadinessProbe.ProbeSpec spec; // 最终生效的就绪探活规格
        private final List<String> effectiveCommand; // 端口参数改写后的执行命令
        private final Map<String, String> injectedEnv; // 附加注入的环境变量映射
        private final String error; // 规划失败原因（成功时为 null）

        LaunchPlan(Integer resolvedPort, String injectedPortEnv, ServiceReadinessProbe.ProbeSpec spec,
            List<String> effectiveCommand, Map<String, String> injectedEnv, String error) {
            this.resolvedPort = resolvedPort;
            this.injectedPortEnv = injectedPortEnv;
            this.spec = spec;
            this.effectiveCommand = effectiveCommand;
            this.injectedEnv = injectedEnv;
            this.error = error;
        }

        static LaunchPlan error(String message) {
            return new LaunchPlan(null, null, null, List.of(), Map.of(), message);
        }
    }

    @Getter
    static class AdoptedPort {
        private final int port; // 从日志识别并采纳的实际监听端口（未采纳为 0）
        private final String url; // 采纳后的服务访问地址
        private final String readyCheck; // 采纳后的就绪检查描述
        private final ServiceReadinessProbe.ProbeResult result; // 对应探活结果

        AdoptedPort(int port, String url, String readyCheck, ServiceReadinessProbe.ProbeResult result) {
            this.port = port;
            this.url = url;
            this.readyCheck = readyCheck;
            this.result = result;
        }
    }

    private ServiceLaunchPlanner() {
    }

    // 校验启动请求的会话、服务名、命令安全性、端口环境变量、探活地址与正则，任一项不合法就早退报错
    static ValidatedStart validateStartRequest(ServiceHarness.StartRequest request) {
        if (request == null) {
            return ValidatedStart.error("缺少启动参数");
        }
        // 先核对会话 ID、服务名格式和路径校验器
        String sessionId = ServiceReadinessProbe.normalizeSession(request.sessionId());
        if (sessionId == null) {
            return ValidatedStart.error("非法会话标识符");
        }
        String name = ServiceReadinessProbe.normalizeServiceName(request.name());
        if (name == null) {
            return ValidatedStart.error("服务名无效：需为 1-64 位字母、数字、点、下划线或连字符，且以字母或数字开头");
        }
        if (request.paths() == null) {
            return ValidatedStart.error("缺少工作区路径校验器");
        }
        // 复用 run_command 的受管服务模式预检启动命令，确保走同一套安全边界
        RunCommandTool launcher =
            RunCommandTool.forService(request.paths(), request.sandboxEnabled(), request.sandboxMode());
        RunCommandTool.Preparation prep = launcher.prepareForService(request.command(), request.workdir(), true);
        if (prep.error() != null) {
            return ValidatedStart.error(stripErrorPrefix(prep.error()));
        }
        // 再校验端口环境变量名、附加 env、端口范围、readyUrl 静态安全性和 readyPattern 正则
        String portEnv = ServiceReadinessProbe.resolvePortEnv(request.portEnv());
        if (portEnv == null) {
            return ValidatedStart.error("portEnv 无效或不允许覆盖受保护环境变量：" + request.portEnv());
        }
        String configError = validatePortsEnvAndReadyUrl(request, portEnv);
        if (configError != null) {
            return ValidatedStart.error(configError);
        }
        try {
            Pattern readyPattern = compileReadyPattern(request.readyPattern());
            String rawReadyUrl =
                request.readyUrl() == null || request.readyUrl().isBlank() ? null : request.readyUrl().strip();
            int timeout = request.readyTimeoutSeconds() == null ? ServiceHarness.DEFAULT_READY_TIMEOUT_SECONDS
                : Math.clamp(request.readyTimeoutSeconds(), 1, ServiceHarness.MAX_READY_TIMEOUT_SECONDS);
            return new ValidatedStart(sessionId, ServiceReadinessProbe.normalizeRunId(request.runId()), name, launcher,
                prep.prepared(), portEnv, rawReadyUrl, readyPattern, request.readyPattern(), timeout, request, null);
        } catch (IllegalArgumentException e) {
            return ValidatedStart.error(e.getMessage());
        }
    }

    // 生成最终启动计划：确定空闲端口 -> 组装探活条件 -> 注入端口环境变量并改写命令行端口参数
    static LaunchPlan prepare(ValidatedStart v) {
        // 1. 结合工作区项目探测结果确定首选端口并完成回环防冲突解析
        ProjectServiceDetector.DetectedService inferred =
            inferServiceForWorkdir(v.getPrepared().workdir(), v.getRequest().command(), v.getPortEnv());
        Integer preferredPort = v.getRequest().port() != null ? v.getRequest().port()
            : (v.getRequest().autoPort() && inferred != null && inferred.defaultPort() > 0 ? inferred.defaultPort()
                : null);
        Integer resolvedPort;
        ServiceReadinessProbe.ValidatedReadyUrl validatedReadyUrl;
        try {
            resolvedPort = ServiceReadinessProbe.resolveServicePort(preferredPort, v.getRequest().autoPort());
            validatedReadyUrl =
                ServiceReadinessProbe.resolveRuntimeReadyUrl(v.getRawReadyUrl(), v.getPortEnv(), resolvedPort);
        } catch (IOException | IllegalStateException | IllegalArgumentException e) {
            return LaunchPlan.error(e.getMessage());
        }

        // 2. 组装探活规格、环境变量注入与 CLI 端口参数改写
        Integer effectiveReadyPort = v.getRequest().readyPort();
        if (effectiveReadyPort == null && validatedReadyUrl == null && v.getReadyPattern() == null
            && resolvedPort != null) {
            effectiveReadyPort = resolvedPort;
        }
        var spec = new ServiceReadinessProbe.ProbeSpec(validatedReadyUrl, effectiveReadyPort, v.getReadyPattern(),
            v.getRawReadyPattern());
        Map<String, String> injectedEnv = new LinkedHashMap<>(v.getRequest().env());
        String injectedPortEnv = resolvedPort == null ? null : v.getPortEnv();
        injectResolvedPortEnv(injectedEnv, v, inferred, resolvedPort);
        List<String> effectiveCommand = resolvedPort != null
            ? applyAllocatedPort(v.getPrepared().command(), v.getPrepared().workdir(), resolvedPort)
            : v.getPrepared().command();
        return new LaunchPlan(resolvedPort, injectedPortEnv, spec, effectiveCommand, Map.copyOf(injectedEnv), null);
    }

    // 注入最终分配的端口环境变量；未显式指定 portEnv 时顺手补上探测到的框架变量和 Spring Boot SERVER_PORT
    private static void injectResolvedPortEnv(Map<String, String> injectedEnv, ValidatedStart v,
        ProjectServiceDetector.DetectedService inferred, Integer resolvedPort) {
        if (resolvedPort == null) return;
        String portStr = String.valueOf(resolvedPort);
        injectedEnv.put(v.getPortEnv(), portStr);
        if (v.getRequest().portEnv() == null && inferred != null && inferred.portEnv() != null
            && !inferred.portEnv().equalsIgnoreCase(v.getPortEnv())
            && ServiceReadinessProbe.resolvePortEnv(inferred.portEnv()) != null) {
            injectedEnv.putIfAbsent(inferred.portEnv(), portStr);
        }
        if (v.getRequest().portEnv() == null
            && isSpringBootOrJavaJar(v.getPrepared().command(), v.getPrepared().workdir(), inferred)) {
            injectedEnv.putIfAbsent("SERVER_PORT", portStr);
        }
    }

    // 结合工作目录静态探测结果匹配对应服务定义（按命令完全一致 -> portEnv 唯一匹配 -> 目录下仅单服务）
    static ProjectServiceDetector.DetectedService inferServiceForWorkdir(Path workdir, String rawCommand,
        String portEnv) {
        if (workdir == null || !Files.isDirectory(workdir)) {
            return null;
        }
        List<ProjectServiceDetector.DetectedService> local = ProjectServiceDetector.detect(workdir).stream()
            .filter(svc -> ".".equals(svc.workdir()) && svc.defaultPort() > 0).toList();
        if (local.isEmpty()) {
            return null;
        }
        // 优先找和启动命令完全一致的探测项，找不到再按 portEnv 匹配，最后如果目录里只有一个服务直接用它
        String normalizedCmd = normalizeCommand(rawCommand);
        for (ProjectServiceDetector.DetectedService svc : local) {
            if (!normalizedCmd.isEmpty() && normalizedCmd.equals(normalizeCommand(svc.command()))) {
                return svc;
            }
        }
        ProjectServiceDetector.DetectedService byEnv = findUniqueByPortEnv(local, portEnv);
        if (byEnv != null) return byEnv;
        return local.size() == 1 ? local.getFirst() : null;
    }

    private static ProjectServiceDetector.DetectedService findUniqueByPortEnv(
        List<ProjectServiceDetector.DetectedService> local, String portEnv) {
        if (portEnv == null || portEnv.isBlank()) return null;
        List<ProjectServiceDetector.DetectedService> byEnv =
            local.stream().filter(svc -> portEnv.equalsIgnoreCase(svc.portEnv())).toList();
        return byEnv.size() == 1 ? byEnv.getFirst() : null;
    }

    static List<String> applyAllocatedPort(List<String> command, Path workdir, int resolvedPort) {
        return ServiceCommandPortRewriter.applyAllocatedPort(command, workdir, resolvedPort);
    }

    static boolean isSpringBootOrJavaJar(List<String> tokens, Path workdir,
        ProjectServiceDetector.DetectedService inferred) {
        return ServiceCommandPortRewriter.isSpringBootOrJavaJar(tokens, workdir, inferred);
    }

    /**
     * 执行一次就绪探测；主探测未就绪且日志模式已满足时，自动从日志识别实际监听端口并动态重定目标
     */
    static AdoptedPort evaluateWithActualPort(ServiceReadinessProbe probe, CommandTaskManager taskManager,
        String sessionId, String taskId, ServiceReadinessProbe.ProbeSpec spec,
        ServiceReadinessProbe.PatternTracker patternTracker, long remainingMs) {
        ServiceReadinessProbe.ProbeResult primary =
            probe.evaluateOnce(taskManager, sessionId, taskId, spec, patternTracker, remainingMs);
        if (primary.getState() != ServiceReadinessProbe.ProbeState.NOT_READY || !patternTracker.isMatched()) {
            return new AdoptedPort(0, "", "", primary);
        }
        AdoptedPort adopted = probeActualBoundPort(probe, taskManager, sessionId, taskId, spec, remainingMs);
        return adopted != null && (adopted.getResult().getState() != ServiceReadinessProbe.ProbeState.NOT_READY
            || !adopted.getResult().getReason().isBlank()) ? adopted : new AdoptedPort(0, "", "", primary);
    }

    /** 在主探活未就绪时，从服务日志抠出真实监听端口并试探（防止服务无视 PORT 环境变量导致白等超时） */
    static AdoptedPort probeActualBoundPort(ServiceReadinessProbe probe, CommandTaskManager taskManager,
        String sessionId, String taskId, ServiceReadinessProbe.ProbeSpec spec, long remainingMs) {
        if (spec.getReadyUrl() == null && spec.getReadyPort() == null) {
            return null;
        }
        // 从最新日志尾部提取所有可能的监听端口，逐一跳过已经测过的原端口去试探
        List<Integer> candidates =
            extractBoundPorts(readLogTail(taskManager, sessionId, taskId, ACTUAL_PORT_LOG_TAIL_CHARS, 0));
        if (candidates.isEmpty()) {
            return null;
        }
        Integer currentPort =
            spec.getReadyUrl() != null ? Integer.valueOf(spec.getReadyUrl().getPort()) : spec.getReadyPort();
        ServiceReadinessProbe.ProbeResult lastAlternate = null;
        for (int actualPort : candidates) {
            if (currentPort != null && actualPort == currentPort) {
                continue;
            }
            AdoptedPort adopted = probeCandidatePort(probe, spec, actualPort, remainingMs);
            if (adopted == null) {
                continue;
            }
            if (adopted.getResult().getState() != ServiceReadinessProbe.ProbeState.NOT_READY) {
                return adopted;
            }
            lastAlternate = adopted.getResult();
        }
        return lastAlternate == null ? null : new AdoptedPort(0, "", "", lastAlternate);
    }

    // 容错读取任务末尾日志，按需只保留最后 maxLines 行，读不到返回空串
    static String readLogTail(CommandTaskManager taskManager, String sessionId, String taskId, int charLimit,
        int maxLines) {
        try {
            CommandTaskManager.LogChunk tail = taskManager.tail(sessionId, taskId, charLimit, null);
            String text = tail == null || tail.text() == null ? "" : tail.text().strip();
            return maxLines > 0 ? tailLastLines(text, maxLines) : text;
        } catch (RuntimeException e) {
            log.debug("读取受管服务日志尾部 {} 失败：{}", taskId, e.getMessage());
            return "";
        }
    }

    static List<Integer> extractBoundPorts(String logText) {
        if (logText == null || logText.isBlank()) {
            return List.of();
        }
        Set<Integer> protectedPorts = OsSandbox.protectedLocalPorts();
        Set<Integer> ports = new LinkedHashSet<>();
        for (Pattern pattern : ACTUAL_PORT_PATTERNS) {
            collectPortsForPattern(pattern, logText, protectedPorts, ports);
        }
        return List.copyOf(ports);
    }

    private static void collectPortsForPattern(Pattern pattern, String logText, Set<Integer> protectedPorts,
        Set<Integer> ports) {
        Matcher m = pattern.matcher(logText);
        while (m.find()) {
            int port = parseValidPort(m.group(1));
            if (port > 0 && !protectedPorts.contains(port)) ports.add(port);
        }
    }

    private static int parseValidPort(String raw) {
        try {
            int port = Integer.parseInt(raw);
            return port >= 1 && port <= 65535 ? port : 0;
        } catch (NumberFormatException e) {
            log.debug("忽略无法解析的日志端口片段：{}", raw);
            return 0;
        }
    }

    // 把 readyUrl 的端口替换成从日志里发现的新端口，并复走回环安全校验防越界
    static ServiceReadinessProbe.ValidatedReadyUrl rewriteReadyUrlPort(ServiceReadinessProbe.ValidatedReadyUrl target,
        int port) {
        if (target == null || port < 1 || port > 65535) {
            return null;
        }
        // 只换端口，保留协议、路径和查询参数。IPv6 地址拼回网址时要加方括号。
        URI uri = target.getUri();
        String host = "::1".equals(target.getHost()) ? "[::1]" : target.getHost();
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        String rewritten = target.getScheme() + "://" + host + ":" + port + path + query;
        try {
            return ServiceReadinessProbe.validateLoopbackReadyUrl(rewritten);
        } catch (IllegalArgumentException e) {
            log.debug("重写就绪探测端口失败 ({}): {}", rewritten, e.getMessage());
            return null;
        }
    }

    // 截出文本末尾最多 maxLines 行，用于失败诊断摘录
    static String tailLastLines(String text, int maxLines) {
        if (text == null || text.isBlank() || maxLines <= 0) {
            return "";
        }
        String trimmed = text.strip();
        String[] lines = trimmed.split("\\R");
        return lines.length <= maxLines ? trimmed
            : String.join("\n", Arrays.copyOfRange(lines, lines.length - maxLines, lines.length));
    }

    // 针对单个从日志抠出的候选端口试探：配了 readyUrl 就改端口测 HTTP，否则直接测 TCP 连通
    private static AdoptedPort probeCandidatePort(ServiceReadinessProbe probe, ServiceReadinessProbe.ProbeSpec spec,
        int actualPort, long remainingMs) {
        if (spec.getReadyUrl() != null) { // HTTP 路径：重写端口后发回环探活，通了就同步更新对外展示的 readyCheck
            ServiceReadinessProbe.ValidatedReadyUrl rewritten = rewriteReadyUrlPort(spec.getReadyUrl(), actualPort);
            if (rewritten == null) {
                return null;
            }
            ServiceReadinessProbe.ProbeResult res = probe.probeHttpLoopback(rewritten, Math.max(100L, remainingMs));
            String check = res.getState() == ServiceReadinessProbe.ProbeState.READY
                ? new ServiceReadinessProbe.ProbeSpec(rewritten,
                    spec.getReadyPort() != null ? Integer.valueOf(actualPort) : null, spec.getReadyPattern(),
                    spec.getRawPattern()).describe()
                : spec.describe();
            return new AdoptedPort(actualPort, rewritten.getUri().toString(), check, res);
        }
        // 纯 TCP 路径：能连上就采纳这个实际监听端口
        if (!ServiceReadinessProbe.probeTcpLoopback(actualPort, Math.max(50L, remainingMs))) {
            return null;
        }
        var updatedSpec =
            new ServiceReadinessProbe.ProbeSpec(null, actualPort, spec.getReadyPattern(), spec.getRawPattern());
        return new AdoptedPort(actualPort, ServiceReadinessProbe.computeServiceUrl(null, actualPort),
            updatedSpec.describe(), ServiceReadinessProbe.ProbeResult.READY);
    }

    private static String normalizeCommand(String command) {
        return command == null ? "" : command.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    // 串联校验附加环境变量、主端口/探活端口范围与 readyUrl 静态安全性
    private static String validatePortsEnvAndReadyUrl(ServiceHarness.StartRequest request, String portEnv) {
        // 环境变量、端口和就绪检查地址都要在启动前核实，免得进程启动后才发现连不上。
        String envError = validateExtraEnv(request.env());
        if (envError != null) {
            return envError;
        }
        String portError = request.port() == null ? null : validatePortNumber("port", request.port());
        if (portError != null) {
            return portError;
        }
        String readyPortError =
            request.readyPort() == null ? null : validatePortNumber("readyPort", request.readyPort());
        if (readyPortError != null) {
            return readyPortError;
        }
        return ServiceReadinessProbe.validateStaticReadyUrl(request.readyUrl(), portEnv,
            request.port() != null || request.autoPort());
    }

    // 限制长度并预编译日志就绪正则，防止超长或语法错误正则把探活线程炸掉
    private static Pattern compileReadyPattern(String rawPattern) {
        if (rawPattern == null || rawPattern.isBlank()) {
            return null;
        }
        if (rawPattern.length() > MAX_READY_PATTERN_CHARS) {
            throw new IllegalArgumentException("readyPattern 长度超过上限（" + MAX_READY_PATTERN_CHARS + " 字符）");
        }
        try {
            return Pattern.compile(rawPattern, Pattern.MULTILINE);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("readyPattern 正则表达式无效：" + e.getDescription());
        }
    }

    // 校验端口在 1~65535 内且不撞 Pilot 自身受保护的控制端口
    private static String validatePortNumber(String field, int port) {
        if (port < 1 || port > 65535) {
            return field + " 必须在 1-65535 之间";
        }
        return OsSandbox.protectedLocalPorts().contains(port) ? field + " 禁止使用 Pilot 受保护控制端口（" + port + "）" : null;
    }

    // 逐条校验附加环境变量：拦截非法键名、危险/受保护变量以及 null 值
    private static String validateExtraEnv(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return null;
        }
        // 变量名写对了也要看它会不会改变可执行文件或动态库的查找位置。
        for (Map.Entry<String, String> entry : env.entrySet()) {
            String key = entry.getKey();
            if (key == null || !ServiceReadinessProbe.ENV_NAME_PATTERN.matcher(key).matches()) {
                return "环境变量名无效：" + key;
            }
            String unsafe = CommandPolicy.unsafeEnv(key);
            if (unsafe != null) {
                return unsafe;
            }
            if (CommandPolicy.isBlockedPrefixEnv(key)) {
                return "禁止覆盖受保护环境变量：" + key;
            }
            if (entry.getValue() == null) {
                return "环境变量值不能为 null：" + key;
            }
        }
        return null;
    }

    private static String stripErrorPrefix(String text) {
        return text == null ? "命令校验失败" : text.startsWith("ERROR:") ? text.substring("ERROR:".length()).strip() : text;
    }
}
