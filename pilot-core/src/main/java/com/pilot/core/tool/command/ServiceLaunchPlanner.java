package com.pilot.core.tool.command;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.OsSandbox;
import com.pilot.kit.wire.Jsons;

/**
 * 受管服务启动计划器：负责启动请求校验、结合工作区探测结果解析首选回环端口（空闲优先，冲突降级）、
 * 改写 Python/Node CLI 端口参数，以及在就绪探测期从日志动态识别实际监听端口并重定目标。
 */
final class ServiceLaunchPlanner {
    private static final Logger LOG = LoggerFactory.getLogger(ServiceLaunchPlanner.class);
    private static final long MAX_MANIFEST_BYTES = 64L * 1024L;
    private static final int MAX_READY_PATTERN_CHARS = 256;
    private static final int ACTUAL_PORT_LOG_TAIL_CHARS = 8_192;
    private static final Set<String> CLI_PORT_FRAMEWORKS = Set.of("vite", "next", "nuxt", "nuxi", "astro");
    private static final Set<String> NODE_PACKAGE_MANAGERS =
        Set.of("npm", "npm.cmd", "pnpm", "pnpm.cmd", "yarn", "yarn.cmd", "bun");
    private static final Set<String> MAVEN_COMMANDS = Set.of("mvn", "mvn.cmd", "mvnw", "mvnw.cmd");
    private static final Set<String> GRADLE_COMMANDS = Set.of("gradle", "gradle.bat", "gradlew", "gradlew.bat");
    private static final Pattern HOST_PORT_TOKEN = Pattern.compile("^([^:\\s]+:)?(\\d{2,5})$");
    private static final Pattern EMBEDDED_SERVER_PORT = Pattern.compile("(--server\\.port=)(\\d{2,5})\\b");
    private static final List<Pattern> ACTUAL_PORT_PATTERNS = List.of(Pattern.compile(
        "(?i)listening\\s+on\\s+(?:https?://)?(?:0\\.0\\.0\\.0|127\\.0\\.0\\.1|localhost|\\[::\\]|\\[::1\\]):(\\d{1,5})\\b"),
        Pattern.compile("(?i)Local:\\s+https?://(?:127\\.0\\.0\\.1|localhost|\\[::1\\]):(\\d{1,5})\\b"),
        Pattern.compile("(?i)Tomcat\\s+started\\s+on\\s+port(?:\\(s\\)|s)?:?\\s*(\\d{1,5})\\b"),
        Pattern.compile("(?i)Netty\\s+started\\s+on\\s+port(?:\\(s\\)|s)?:?\\s*(\\d{1,5})\\b"),
        Pattern.compile("(?i)started\\s+on\\s+port(?:\\(s\\)|s)?:?\\s*(\\d{1,5})\\b"));

    record ValidatedStart(String sessionId, String runId, String name, RunCommandTool launcher,
        RunCommandTool.Prepared prepared, String portEnv, String rawReadyUrl, Pattern readyPattern,
        String rawReadyPattern, int readyTimeoutSeconds, ServiceHarness.StartRequest request, String error) {
        static ValidatedStart error(String message) {
            return new ValidatedStart(null, null, null, null, null, null, null, null, null, 0, null, message);
        }
    }

    record LaunchPlan(Integer resolvedPort, String injectedPortEnv, ServiceReadinessProbe.ProbeSpec spec,
        List<String> effectiveCommand, Map<String, String> injectedEnv, String error) {
        static LaunchPlan error(String message) {
            return new LaunchPlan(null, null, null, List.of(), Map.of(), message);
        }
    }

    record AdoptedPort(int port, String url, String readyCheck, ServiceReadinessProbe.ProbeResult result) {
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
        Pattern readyPattern;
        try {
            readyPattern = compileReadyPattern(request.readyPattern());
        } catch (IllegalArgumentException e) {
            return ValidatedStart.error(e.getMessage());
        }
        String rawReadyUrl =
            request.readyUrl() == null || request.readyUrl().isBlank() ? null : request.readyUrl().strip();
        int timeout = request.readyTimeoutSeconds() == null ? ServiceHarness.DEFAULT_READY_TIMEOUT_SECONDS
            : Math.clamp(request.readyTimeoutSeconds(), 1, ServiceHarness.MAX_READY_TIMEOUT_SECONDS);
        return new ValidatedStart(sessionId, ServiceReadinessProbe.normalizeRunId(request.runId()), name, launcher,
            prep.prepared(), portEnv, rawReadyUrl, readyPattern, request.readyPattern(), timeout, request, null);
    }

    static LaunchPlan prepare(ValidatedStart v) {
        ProjectServiceDetector.DetectedService inferred =
            inferServiceForWorkdir(v.prepared().workdir(), v.request().command(), v.portEnv());
        Integer preferredPort = v.request().port() != null ? v.request().port()
            : (v.request().autoPort() && inferred != null && inferred.defaultPort() > 0 ? inferred.defaultPort()
                : null);
        Integer resolvedPort;
        try {
            resolvedPort = ServiceReadinessProbe.resolveServicePort(preferredPort, v.request().autoPort());
        } catch (IOException | IllegalStateException e) {
            return LaunchPlan.error(e.getMessage());
        }
        ServiceReadinessProbe.ValidatedReadyUrl validatedReadyUrl;
        try {
            validatedReadyUrl =
                ServiceReadinessProbe.resolveRuntimeReadyUrl(v.rawReadyUrl(), v.portEnv(), resolvedPort);
        } catch (IllegalArgumentException e) {
            return LaunchPlan.error(e.getMessage());
        }
        Integer effectiveReadyPort = v.request().readyPort();
        if (effectiveReadyPort == null && validatedReadyUrl == null && v.readyPattern() == null
            && resolvedPort != null) {
            effectiveReadyPort = resolvedPort;
        }
        var spec = new ServiceReadinessProbe.ProbeSpec(validatedReadyUrl, effectiveReadyPort, v.readyPattern(),
            v.rawReadyPattern());

        Map<String, String> injectedEnv = new LinkedHashMap<>(v.request().env());
        String injectedPortEnv = resolvedPort == null ? null : v.portEnv();
        if (resolvedPort != null) {
            String portStr = String.valueOf(resolvedPort);
            injectedEnv.put(v.portEnv(), portStr);
            if (v.request().portEnv() == null && inferred != null && inferred.portEnv() != null
                && !inferred.portEnv().equalsIgnoreCase(v.portEnv())
                && ServiceReadinessProbe.resolvePortEnv(inferred.portEnv()) != null) {
                injectedEnv.putIfAbsent(inferred.portEnv(), portStr);
            }
            if (v.request().portEnv() == null
                && isSpringBootOrJavaJar(v.prepared().command(), v.prepared().workdir(), inferred)) {
                injectedEnv.putIfAbsent("SERVER_PORT", portStr);
            }
        }
        List<String> effectiveCommand = resolvedPort != null
            ? applyAllocatedPort(v.prepared().command(), v.prepared().workdir(), resolvedPort) : v.prepared().command();
        return new LaunchPlan(resolvedPort, injectedPortEnv, spec, effectiveCommand, Map.copyOf(injectedEnv), null);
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
        if (portEnv != null && !portEnv.isBlank()) {
            List<ProjectServiceDetector.DetectedService> byEnv =
                local.stream().filter(svc -> portEnv.equalsIgnoreCase(svc.portEnv())).toList();
            if (byEnv.size() == 1) {
                return byEnv.getFirst();
            }
        }
        return local.size() == 1 ? local.getFirst() : null;
    }

    static List<String> applyAllocatedPort(List<String> command, Path workdir, int resolvedPort) {
        if (command == null || command.isEmpty() || resolvedPort < 1 || resolvedPort > 65535) {
            return command;
        }
        int prefixLen = isCmdShellWrapper(command) ? 2 : 0;
        if (command.size() <= prefixLen) {
            return command;
        }
        List<String> inner = new ArrayList<>(command.subList(prefixLen, command.size()));
        List<String> rewritten = rewriteInnerCommandPort(inner, workdir, resolvedPort);
        if (rewritten == inner) {
            return command;
        }
        if (prefixLen == 0) {
            return List.copyOf(rewritten);
        }
        List<String> out = new ArrayList<>(prefixLen + rewritten.size());
        out.addAll(command.subList(0, prefixLen));
        out.addAll(rewritten);
        return List.copyOf(out);
    }

    private static List<String> rewriteInnerCommandPort(List<String> tokens, Path workdir, int port) {
        String head = CommandPolicy.leaf(tokens.getFirst()).toLowerCase(Locale.ROOT);
        if (containsToken(tokens, "uvicorn") || (containsToken(tokens, "flask") && containsToken(tokens, "run"))) {
            return replaceOrAppendPortFlag(tokens, port, false);
        }
        int runserverIdx = indexOfToken(tokens, "runserver");
        if (runserverIdx > 0 && containsToken(tokens, "manage.py")) {
            return rewriteDjangoRunserverPort(tokens, runserverIdx, port);
        }
        if (CLI_PORT_FRAMEWORKS.contains(head) || ServiceRecipeSupport.isDirectViteScriptInvocation(tokens)) {
            List<String> updated = replaceOrAppendPortFlag(tokens, port, false);
            return ServiceRecipeSupport.isViteCommand(head, tokens)
                ? ServiceRecipeSupport.ensureViteLoopbackHost(updated, "", false) : updated;
        }
        if (NODE_PACKAGE_MANAGERS.contains(head)) {
            int scriptIndex = packageScriptIndex(tokens);
            String scriptName = scriptIndex >= 0 ? tokens.get(scriptIndex) : null;
            String scriptBody = findCliPortNodeScriptBody(workdir, scriptName);
            if (scriptBody != null) {
                boolean isPnpm = "pnpm".equals(head) || "pnpm.cmd".equals(head);
                List<String> normalized =
                    isPnpm ? ServiceRecipeSupport.stripPnpmDoubleDash(tokens, scriptIndex) : tokens;
                boolean needsDoubleDash = "npm".equals(head) || "npm.cmd".equals(head);
                List<String> updated = replaceOrAppendPortFlag(normalized, port, needsDoubleDash);
                return ServiceRecipeSupport.invokesVite(scriptBody)
                    ? ServiceRecipeSupport.ensureViteLoopbackHost(updated, scriptBody, needsDoubleDash) : updated;
            }
        }
        if (isSpringBootOrJavaJar(tokens, workdir, null)) {
            return rewriteSpringBootPort(tokens, port);
        }
        return tokens;
    }

    static boolean isSpringBootOrJavaJar(List<String> tokens, Path workdir,
        ProjectServiceDetector.DetectedService inferred) {
        if (inferred != null
            && ("java-spring-boot".equals(inferred.kind()) || "SERVER_PORT".equalsIgnoreCase(inferred.portEnv()))) {
            return true;
        }
        if (tokens == null || tokens.isEmpty()) {
            return false;
        }
        int start = isCmdShellWrapper(tokens) ? 2 : 0;
        if (start >= tokens.size()) {
            return false;
        }
        String head = CommandPolicy.leaf(tokens.get(start)).toLowerCase(Locale.ROOT);
        if (("java".equals(head) || "java.exe".equals(head)) && containsToken(tokens, "-jar")) {
            return true;
        }
        if (MAVEN_COMMANDS.contains(head)) {
            for (int i = start + 1; i < tokens.size(); i++) {
                if (tokens.get(i).toLowerCase(Locale.ROOT).contains("spring-boot:run")) {
                    return true;
                }
            }
        }
        if (GRADLE_COMMANDS.contains(head)) {
            for (int i = start + 1; i < tokens.size(); i++) {
                String tok = tokens.get(i);
                if ("bootRun".equals(tok) || tok.endsWith(":bootRun")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> rewriteSpringBootPort(List<String> tokens, int port) {
        String portStr = String.valueOf(port);
        List<String> out = new ArrayList<>(tokens);
        boolean changed = false;
        for (int i = 1; i < out.size(); i++) {
            String tok = out.get(i);
            if ("--server.port".equals(tok) && i + 1 < out.size() && out.get(i + 1).matches("\\d{2,5}")) {
                out.set(i + 1, portStr);
                changed = true;
                i++;
            } else if (tok.startsWith("--server.port=")
                && tok.substring("--server.port=".length()).matches("\\d{2,5}")) {
                out.set(i, "--server.port=" + portStr);
                changed = true;
            } else if (tok.startsWith("-Dserver.port=")
                && tok.substring("-Dserver.port=".length()).matches("\\d{2,5}")) {
                out.set(i, "-Dserver.port=" + portStr);
                changed = true;
            } else if (tok.startsWith("-Dspring-boot.run.arguments=") || tok.startsWith("--args=")) {
                Matcher matcher = EMBEDDED_SERVER_PORT.matcher(tok);
                if (matcher.find()) {
                    out.set(i, matcher.replaceAll("$1" + portStr));
                    changed = true;
                }
            }
        }
        return changed ? out : tokens;
    }

    private static List<String> replaceOrAppendPortFlag(List<String> tokens, int port, boolean insertDoubleDash) {
        String portStr = String.valueOf(port);
        List<String> out = new ArrayList<>(tokens);
        boolean replaced = false;
        for (int i = 1; i < out.size(); i++) {
            String tok = out.get(i);
            if ("--port".equals(tok) || "-p".equals(tok)) {
                if (i + 1 < out.size() && out.get(i + 1).matches("\\d{2,5}")) {
                    out.set(i + 1, portStr);
                    replaced = true;
                }
            } else if (tok.startsWith("--port=") && tok.substring("--port=".length()).matches("\\d{2,5}")) {
                out.set(i, "--port=" + portStr);
                replaced = true;
            }
        }
        if (replaced) {
            return out;
        }
        if (insertDoubleDash && !out.contains("--")) {
            out.add("--");
        }
        out.add("--port");
        out.add(portStr);
        return out;
    }

    private static List<String> rewriteDjangoRunserverPort(List<String> tokens, int runserverIdx, int port) {
        List<String> out = new ArrayList<>(tokens);
        for (int i = runserverIdx + 1; i < out.size(); i++) {
            String tok = out.get(i);
            if (tok.startsWith("-")) {
                continue;
            }
            Matcher m = HOST_PORT_TOKEN.matcher(tok);
            if (m.matches()) {
                String hostPrefix = m.group(1) == null ? "" : m.group(1);
                out.set(i, hostPrefix + port);
                return out;
            }
        }
        out.add("127.0.0.1:" + port);
        return out;
    }

    private static int packageScriptIndex(List<String> tokens) {
        if (tokens.size() >= 3 && "run".equalsIgnoreCase(tokens.get(1))) {
            return 2;
        }
        if (tokens.size() >= 2 && !tokens.get(1).startsWith("-") && !"exec".equalsIgnoreCase(tokens.get(1))
            && !"install".equalsIgnoreCase(tokens.get(1)) && !"test".equalsIgnoreCase(tokens.get(1))) {
            return 1;
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private static String findCliPortNodeScriptBody(Path workdir, String scriptName) {
        if (workdir == null || scriptName == null || scriptName.isBlank()) {
            return null;
        }
        Path pkg = workdir.resolve("package.json");
        if (!Files.isRegularFile(pkg)) {
            return null;
        }
        try {
            if (Files.size(pkg) > MAX_MANIFEST_BYTES) {
                return null;
            }
            Map<String, Object> manifest =
                Jsons.mapper().readValue(Files.readString(pkg, StandardCharsets.UTF_8), Map.class);
            if (manifest == null || !(manifest.get("scripts") instanceof Map<?, ?> scripts)) {
                return null;
            }
            Object raw = scripts.get(scriptName);
            String body = raw == null ? "" : String.valueOf(raw).strip();
            String lower = body.toLowerCase(Locale.ROOT);
            for (String fw : CLI_PORT_FRAMEWORKS) {
                if (Pattern.compile("(?i)(?:^|[\\s&;/\\\\])" + Pattern.quote(fw) + "(?:$|[\\s\"'])").matcher(lower)
                    .find()) {
                    return body;
                }
            }
            return null;
        } catch (IOException | RuntimeException e) {
            LOG.debug("读取 package.json 判断 CLI 端口框架失败 ({}): {}", pkg, e.getMessage());
            return null;
        }
    }

    private static boolean isCmdShellWrapper(List<String> command) {
        if (command.size() < 3) {
            return false;
        }
        String head = CommandPolicy.leaf(command.getFirst()).toLowerCase(Locale.ROOT);
        return ("cmd".equals(head) || "cmd.exe".equals(head)) && "/c".equalsIgnoreCase(command.get(1));
    }

    private static boolean containsToken(List<String> tokens, String needle) {
        return indexOfToken(tokens, needle) >= 0;
    }

    private static int indexOfToken(List<String> tokens, String needle) {
        for (int i = 0; i < tokens.size(); i++) {
            String leaf = CommandPolicy.leaf(tokens.get(i)).toLowerCase(Locale.ROOT);
            if (needle.equals(leaf)) {
                return i;
            }
        }
        return -1;
    }

    private static String normalizeCommand(String command) {
        return command == null ? "" : command.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    /** 执行一次就绪探测；主探测未就绪且日志模式已满足时，自动从日志识别实际监听端口并动态重定目标。 */
    static AdoptedPort evaluateWithActualPort(ServiceReadinessProbe probe, CommandTaskManager taskManager,
        String sessionId, String taskId, ServiceReadinessProbe.ProbeSpec spec,
        ServiceReadinessProbe.PatternTracker patternTracker, long remainingMs) {
        ServiceReadinessProbe.ProbeResult primary =
            probe.evaluateOnce(taskManager, sessionId, taskId, spec, patternTracker, remainingMs);
        if (primary.state() != ServiceReadinessProbe.ProbeState.NOT_READY || !patternTracker.isMatched()) {
            return new AdoptedPort(0, "", "", primary);
        }
        AdoptedPort adopted = probeActualBoundPort(probe, taskManager, sessionId, taskId, spec, remainingMs);
        if (adopted != null && (adopted.result().state() != ServiceReadinessProbe.ProbeState.NOT_READY
            || !adopted.result().reason().isBlank())) {
            return adopted;
        }
        return new AdoptedPort(0, "", "", primary);
    }

    /** 在主探活未就绪时，从服务日志识别实际监听端口并动态探测（避免服务忽略 PORT 环境变量时白等超时）。 */
    static AdoptedPort probeActualBoundPort(ServiceReadinessProbe probe, CommandTaskManager taskManager,
        String sessionId, String taskId, ServiceReadinessProbe.ProbeSpec spec, long remainingMs) {
        if (spec.readyUrl() == null && spec.readyPort() == null) {
            return null;
        }
        String tailText = readLogTail(taskManager, sessionId, taskId, ACTUAL_PORT_LOG_TAIL_CHARS, 0);
        if (tailText.isBlank()) {
            return null;
        }
        List<Integer> candidates = extractBoundPorts(tailText);
        if (candidates.isEmpty()) {
            return null;
        }
        Integer currentPort = spec.readyUrl() != null ? Integer.valueOf(spec.readyUrl().port()) : spec.readyPort();
        ServiceReadinessProbe.ProbeResult lastAlternate = null;
        for (int actualPort : candidates) {
            if (currentPort != null && actualPort == currentPort) {
                continue;
            }
            AdoptedPort adopted = probeCandidatePort(probe, spec, actualPort, remainingMs);
            if (adopted != null) {
                if (adopted.result().state() != ServiceReadinessProbe.ProbeState.NOT_READY) {
                    return adopted;
                }
                lastAlternate = adopted.result();
            }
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
            LOG.debug("读取受管服务日志尾部 {} 失败：{}", taskId, e.getMessage());
            return "";
        }
    }

    private static AdoptedPort probeCandidatePort(ServiceReadinessProbe probe, ServiceReadinessProbe.ProbeSpec spec,
        int actualPort, long remainingMs) {
        if (spec.readyUrl() != null) {
            ServiceReadinessProbe.ValidatedReadyUrl rewritten = rewriteReadyUrlPort(spec.readyUrl(), actualPort);
            if (rewritten == null) {
                return null;
            }
            ServiceReadinessProbe.ProbeResult res = probe.probeHttpLoopback(rewritten, Math.max(100L, remainingMs));
            if (res.state() == ServiceReadinessProbe.ProbeState.READY) {
                var updatedSpec = new ServiceReadinessProbe.ProbeSpec(rewritten,
                    spec.readyPort() != null ? Integer.valueOf(actualPort) : null, spec.readyPattern(),
                    spec.rawPattern());
                return new AdoptedPort(actualPort, rewritten.uri().toString(), updatedSpec.describe(), res);
            }
            return new AdoptedPort(actualPort, rewritten.uri().toString(), spec.describe(), res);
        }
        if (ServiceReadinessProbe.probeTcpLoopback(actualPort, Math.max(50L, remainingMs))) {
            var updatedSpec =
                new ServiceReadinessProbe.ProbeSpec(null, actualPort, spec.readyPattern(), spec.rawPattern());
            return new AdoptedPort(actualPort, ServiceReadinessProbe.computeServiceUrl(null, actualPort),
                updatedSpec.describe(), ServiceReadinessProbe.ProbeResult.READY);
        }
        return null;
    }

    static List<Integer> extractBoundPorts(String logText) {
        if (logText == null || logText.isBlank()) {
            return List.of();
        }
        Set<Integer> protectedPorts = OsSandbox.protectedLocalPorts();
        Set<Integer> ports = new LinkedHashSet<>();
        for (Pattern pattern : ACTUAL_PORT_PATTERNS) {
            Matcher m = pattern.matcher(logText);
            while (m.find()) {
                try {
                    int port = Integer.parseInt(m.group(1));
                    if (port >= 1 && port <= 65535 && !protectedPorts.contains(port)) {
                        ports.add(port);
                    }
                } catch (NumberFormatException e) {
                    LOG.debug("忽略无法解析的日志端口片段：{}", m.group(1));
                }
            }
        }
        return List.copyOf(ports);
    }

    static ServiceReadinessProbe.ValidatedReadyUrl rewriteReadyUrlPort(ServiceReadinessProbe.ValidatedReadyUrl target,
        int port) {
        if (target == null || port < 1 || port > 65535) {
            return null;
        }
        URI uri = target.uri();
        String host = "::1".equals(target.host()) ? "[::1]" : target.host();
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        String rewritten = target.scheme() + "://" + host + ":" + port + path + query;
        try {
            return ServiceReadinessProbe.validateLoopbackReadyUrl(rewritten);
        } catch (IllegalArgumentException e) {
            LOG.debug("重写就绪探测端口失败 ({}): {}", rewritten, e.getMessage());
            return null;
        }
    }

    static String tailLastLines(String text, int maxLines) {
        if (text == null || text.isBlank() || maxLines <= 0) {
            return "";
        }
        String trimmed = text.strip();
        String[] lines = trimmed.split("\\R");
        if (lines.length <= maxLines) {
            return trimmed;
        }
        return String.join("\n", Arrays.copyOfRange(lines, lines.length - maxLines, lines.length));
    }

    private static String validatePortsEnvAndReadyUrl(ServiceHarness.StartRequest request, String portEnv) {
        String envError = validateExtraEnv(request.env());
        if (envError != null) {
            return envError;
        }
        if (request.port() != null) {
            String portError = validatePortNumber("port", request.port());
            if (portError != null) {
                return portError;
            }
        }
        if (request.readyPort() != null) {
            String readyPortError = validatePortNumber("readyPort", request.readyPort());
            if (readyPortError != null) {
                return readyPortError;
            }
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
        if (OsSandbox.protectedLocalPorts().contains(port)) {
            return field + " 禁止使用 Pilot 受保护控制端口（" + port + "）";
        }
        return null;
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
        if (text == null) {
            return "命令校验失败";
        }
        return text.startsWith("ERROR:") ? text.substring("ERROR:".length()).strip() : text;
    }
}
