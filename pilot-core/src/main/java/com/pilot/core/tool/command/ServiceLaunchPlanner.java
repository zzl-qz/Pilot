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

    static ValidatedStart validateStartRequest(ServiceHarness.StartRequest request) {
        if (request == null) {
            return ValidatedStart.error("缺少启动参数");
        }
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
        RunCommandTool launcher =
            RunCommandTool.forService(request.paths(), request.sandboxEnabled(), request.sandboxMode());
        RunCommandTool.Preparation prep = launcher.prepareForService(request.command(), request.workdir(), true);
        if (prep.error() != null) {
            return ValidatedStart.error(stripErrorPrefix(prep.error()));
        }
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

    /**
     * 在主探活未就绪时，从服务日志识别实际监听端口并动态探测（避免服务忽略 PORT 环境变量时白等超时）
     */
    static AdoptedPort probeActualBoundPort(ServiceReadinessProbe probe, CommandTaskManager taskManager,
        String sessionId, String taskId, ServiceReadinessProbe.ProbeSpec spec, long remainingMs) {
        if (spec.getReadyUrl() == null && spec.getReadyPort() == null) {
            return null;
        }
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

    static ServiceReadinessProbe.ValidatedReadyUrl rewriteReadyUrlPort(ServiceReadinessProbe.ValidatedReadyUrl target,
        int port) {
        if (target == null || port < 1 || port > 65535) {
            return null;
        }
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

    static String tailLastLines(String text, int maxLines) {
        if (text == null || text.isBlank() || maxLines <= 0) {
            return "";
        }
        String trimmed = text.strip();
        String[] lines = trimmed.split("\\R");
        return lines.length <= maxLines ? trimmed
            : String.join("\n", Arrays.copyOfRange(lines, lines.length - maxLines, lines.length));
    }

    private static AdoptedPort probeCandidatePort(ServiceReadinessProbe probe, ServiceReadinessProbe.ProbeSpec spec,
        int actualPort, long remainingMs) {
        if (spec.getReadyUrl() != null) {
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

    private static String validatePortsEnvAndReadyUrl(ServiceHarness.StartRequest request, String portEnv) {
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

    private static String validatePortNumber(String field, int port) {
        if (port < 1 || port > 65535) {
            return field + " 必须在 1-65535 之间";
        }
        return OsSandbox.protectedLocalPorts().contains(port) ? field + " 禁止使用 Pilot 受保护控制端口（" + port + "）" : null;
    }

    private static String validateExtraEnv(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return null;
        }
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
