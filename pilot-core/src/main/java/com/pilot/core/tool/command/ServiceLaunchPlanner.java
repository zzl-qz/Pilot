package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.kit.wire.Jsons;

/**
 * 受管服务启动计划器：结合工作区探测结果解析首选回环端口（空闲优先，冲突降级），
 * 并改写 Python（uvicorn/flask/django）及 Vite/Next/Nuxt/Astro 的 CLI 端口参数，避免硬编码端口与动态分配端口冲突。
 */
final class ServiceLaunchPlanner {
    private static final Logger LOG = LoggerFactory.getLogger(ServiceLaunchPlanner.class);
    private static final long MAX_MANIFEST_BYTES = 64L * 1024L;
    private static final Set<String> CLI_PORT_FRAMEWORKS = Set.of("vite", "next", "nuxt", "nuxi", "astro");
    private static final Set<String> NODE_PACKAGE_MANAGERS =
        Set.of("npm", "npm.cmd", "pnpm", "pnpm.cmd", "yarn", "yarn.cmd", "bun");
    private static final Pattern HOST_PORT_TOKEN = Pattern.compile("^([^:\\s]+:)?(\\d{2,5})$");

    record LaunchPlan(Integer resolvedPort, String injectedPortEnv, ServiceReadinessProbe.ProbeSpec spec,
        List<String> effectiveCommand, Map<String, String> injectedEnv, String error) {
        static LaunchPlan error(String message) {
            return new LaunchPlan(null, null, null, List.of(), Map.of(), message);
        }
    }

    private ServiceLaunchPlanner() {
    }

    static LaunchPlan prepare(ServiceReadinessProbe.ValidatedStart v) {
        ProjectServiceDetector.DetectedService inferred = v.request().port() == null && v.request().autoPort()
            ? inferServiceForWorkdir(v.prepared().workdir(), v.request().command(), v.portEnv()) : null;
        Integer preferredPort = v.request().port() != null ? v.request().port()
            : (inferred != null && inferred.defaultPort() > 0 ? inferred.defaultPort() : null);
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
            injectedEnv.put(v.portEnv(), String.valueOf(resolvedPort));
            if (v.request().portEnv() == null && inferred != null && inferred.portEnv() != null
                && !inferred.portEnv().equalsIgnoreCase(v.portEnv())
                && ServiceReadinessProbe.resolvePortEnv(inferred.portEnv()) != null) {
                injectedEnv.putIfAbsent(inferred.portEnv(), String.valueOf(resolvedPort));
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
        if (CLI_PORT_FRAMEWORKS.contains(head)) {
            return replaceOrAppendPortFlag(tokens, port, false);
        }
        if (NODE_PACKAGE_MANAGERS.contains(head)) {
            String scriptName = extractPackageScriptName(tokens);
            if (scriptName != null && isCliPortNodeScript(workdir, scriptName)) {
                boolean needsDoubleDash = "npm".equals(head) || "npm.cmd".equals(head);
                return replaceOrAppendPortFlag(tokens, port, needsDoubleDash);
            }
        }
        return tokens;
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

    private static String extractPackageScriptName(List<String> tokens) {
        if (tokens.size() >= 3 && "run".equalsIgnoreCase(tokens.get(1))) {
            return tokens.get(2);
        }
        if (tokens.size() >= 2 && !tokens.get(1).startsWith("-") && !"exec".equalsIgnoreCase(tokens.get(1))
            && !"install".equalsIgnoreCase(tokens.get(1)) && !"test".equalsIgnoreCase(tokens.get(1))) {
            return tokens.get(1);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static boolean isCliPortNodeScript(Path workdir, String scriptName) {
        if (workdir == null || scriptName == null || scriptName.isBlank()) {
            return false;
        }
        Path pkg = workdir.resolve("package.json");
        if (!Files.isRegularFile(pkg)) {
            return false;
        }
        try {
            if (Files.size(pkg) > MAX_MANIFEST_BYTES) {
                return false;
            }
            Map<String, Object> manifest =
                Jsons.mapper().readValue(Files.readString(pkg, StandardCharsets.UTF_8), Map.class);
            if (manifest == null || !(manifest.get("scripts") instanceof Map<?, ?> scripts)) {
                return false;
            }
            Object raw = scripts.get(scriptName);
            String body = raw == null ? "" : String.valueOf(raw).strip().toLowerCase(Locale.ROOT);
            for (String fw : CLI_PORT_FRAMEWORKS) {
                if (Pattern.compile("(?i)(?:^|[\\s&;/\\\\])" + Pattern.quote(fw) + "(?:$|[\\s\"'])").matcher(body)
                    .find()) {
                    return true;
                }
            }
            return false;
        } catch (IOException | RuntimeException e) {
            LOG.debug("读取 package.json 判断 CLI 端口框架失败 ({}): {}", pkg, e.getMessage());
            return false;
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
}
