package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.kit.wire.Jsons;

import lombok.extern.slf4j.Slf4j;

/**
 * 受管服务命令行端口与回环宿主参数改写工具：负责按框架规范改写 Python/Node/Vite/Spring Boot 启动命令中的端口与监听宿主参数
 */
@Slf4j
final class ServiceCommandPortRewriter {

    private static final long MAX_MANIFEST_BYTES = 64L * 1024L; // 读取 package.json 的最大字节上限
    private static final Set<String> CLI_PORT_FRAMEWORKS = Set.of("vite", "next", "nuxt", "nuxi", "astro"); // 支持 --port 覆写的前端框架
    private static final Set<String> NODE_PACKAGE_MANAGERS =
        Set.of("npm", "npm.cmd", "pnpm", "pnpm.cmd", "yarn", "yarn.cmd", "bun"); // 支持脚本转发的 Node 包管理器命令
    private static final Set<String> MAVEN_COMMANDS = Set.of("mvn", "mvn.cmd", "mvnw", "mvnw.cmd"); // Maven 命令名集合
    private static final Set<String> GRADLE_COMMANDS = Set.of("gradle", "gradle.bat", "gradlew", "gradlew.bat"); // Gradle 命令名集合
    private static final Pattern HOST_PORT_TOKEN = Pattern.compile("^([^:\\s]+:)?(\\d{2,5})$"); // Django runserver 宿主端口参数匹配模式
    private static final Pattern EMBEDDED_SERVER_PORT = Pattern.compile("(--server\\.port=)(\\d{2,5})\\b"); // 内嵌 --server.port 参数匹配模式
    private static final Pattern SCRIPT_HOST_FLAG = Pattern.compile("(?i)(?:^|\\s)(?:--host(?:=|\\s|$)|-H(?:\\s|$))"); // 脚本内 --host/-H 标记匹配模式
    private static final Pattern SCRIPT_VITE_TOKEN = Pattern.compile("(?i)(?:^|[\\s&;/\\\\])vite(?:$|[\\s\"'])"); // 脚本调用 Vite 词法匹配模式

    private ServiceCommandPortRewriter() {
    }

    // 把自动分配到的回环端口写进启动命令行（如果外层包了 cmd /c，只改内层命令再拼回前缀）
    static List<String> applyAllocatedPort(List<String> command, Path workdir, int resolvedPort) {
        if (command == null || command.isEmpty() || resolvedPort < 1 || resolvedPort > 65535) {
            return command;
        }
        // Windows 包装的 cmd /c ... 需要保留前两个词元，把真正命令拆出来改端口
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

    // 判断启动命令是不是 Spring Boot 或可执行 java -jar（决定是否顺手注入 SERVER_PORT 并改 --server.port）
    static boolean isSpringBootOrJavaJar(List<String> tokens, Path workdir,
        ProjectServiceDetector.DetectedService inferred) {
        if (inferred != null
            && ("java-spring-boot".equals(inferred.kind()) || "SERVER_PORT".equalsIgnoreCase(inferred.portEnv()))) {
            return true;
        }
        if (tokens == null || tokens.isEmpty()) {
            return false;
        }
        // 剥掉可选 cmd /c 前缀，再识别 java -jar、mvn spring-boot:run 或 gradle bootRun
        int start = isCmdShellWrapper(tokens) ? 2 : 0;
        if (start >= tokens.size()) {
            return false;
        }
        String head = CommandPolicy.leaf(tokens.get(start)).toLowerCase(Locale.ROOT);
        if (("java".equals(head) || "java.exe".equals(head)) && containsToken(tokens, "-jar")) {
            return true;
        }
        if (MAVEN_COMMANDS.contains(head)) {
            return tokens.subList(start + 1, tokens.size()).stream()
                .anyMatch(t -> t.toLowerCase(Locale.ROOT).contains("spring-boot:run"));
        }
        if (GRADLE_COMMANDS.contains(head)) {
            return tokens.subList(start + 1, tokens.size()).stream()
                .anyMatch(t -> "bootRun".equals(t) || t.endsWith(":bootRun"));
        }
        return false;
    }

    /**
     * 剥离 pnpm 脚本后的裸 `--` 分隔符，避免 pnpm v10 原样透传给 vite/next 导致后续参数失效
     */
    static List<String> stripPnpmDoubleDash(List<String> tokens, int scriptIndex) {
        int separatorIndex = scriptIndex >= 0 ? scriptIndex + 1 : -1;
        if (separatorIndex <= 0 || separatorIndex >= tokens.size() - 1 || !"--".equals(tokens.get(separatorIndex))) {
            return tokens;
        }
        List<String> result = new ArrayList<>(tokens.size() - 1);
        result.addAll(tokens.subList(0, separatorIndex));
        result.addAll(tokens.subList(separatorIndex + 1, tokens.size()));
        return result;
    }

    /**
     * Vite 未显式指定 --host 时补齐 --host 127.0.0.1，避免 Windows/Node 仅绑定 ::1 导致 127.0.0.1 探活失败
     */
    static List<String> ensureViteLoopbackHost(List<String> tokens, String scriptBody, boolean insertDoubleDash) {
        if (hasHostFlag(tokens) || hasHostFlagInScript(scriptBody)) {
            return tokens;
        }
        List<String> result = new ArrayList<>(tokens);
        if (insertDoubleDash && !result.contains("--")) {
            result.add("--");
        }
        result.add("--host");
        result.add("127.0.0.1");
        return result;
    }

    static boolean isDirectViteScriptInvocation(List<String> tokens) {
        if (tokens.size() < 2) {
            return false;
        }
        String head = CommandPolicy.leaf(tokens.getFirst()).toLowerCase(Locale.ROOT);
        if (!"node".equals(head) && !"node.exe".equals(head)) {
            return false;
        }
        String entry = tokens.get(1).replace('\\', '/').toLowerCase(Locale.ROOT);
        return entry.endsWith("/vite/bin/vite.js") || entry.endsWith("/vite.js");
    }

    static boolean isViteCommand(String head, List<String> tokens) {
        return "vite".equals(head) || "vite.cmd".equals(head) || isDirectViteScriptInvocation(tokens);
    }

    static boolean invokesVite(String scriptBody) {
        return scriptBody != null && SCRIPT_VITE_TOKEN.matcher(scriptBody).find();
    }

    // 按框架类型把新端口改写进命令行（支持 Python Web、Vite/Next 等前端 CLI、Node 包管理器以及 Spring Boot）
    private static List<String> rewriteInnerCommandPort(List<String> tokens, Path workdir, int port) {
        String head = CommandPolicy.leaf(tokens.getFirst()).toLowerCase(Locale.ROOT);

        // 1. Python Web 框架（uvicorn / flask / django runserver）
        if (containsToken(tokens, "uvicorn") || (containsToken(tokens, "flask") && containsToken(tokens, "run"))) {
            return replaceOrAppendPortFlag(tokens, port, false);
        }
        int runserverIdx = indexOfToken(tokens, "runserver");
        if (runserverIdx > 0 && containsToken(tokens, "manage.py")) {
            return rewriteDjangoRunserverPort(tokens, runserverIdx, port);
        }

        // 2. 直接执行的前端 CLI 框架或 Node 包管理器转发脚本
        if (CLI_PORT_FRAMEWORKS.contains(head) || isDirectViteScriptInvocation(tokens)) {
            List<String> updated = replaceOrAppendPortFlag(tokens, port, false);
            return isViteCommand(head, tokens) ? ensureViteLoopbackHost(updated, "", false) : updated;
        }
        if (NODE_PACKAGE_MANAGERS.contains(head)) {
            return rewriteNodePackageManagerPort(head, tokens, workdir, port);
        }

        // 3. Spring Boot / 可执行 JAR 显式端口参数覆写
        if (isSpringBootOrJavaJar(tokens, workdir, null)) {
            return rewriteSpringBootPort(tokens, port);
        }
        return tokens;
    }

    // 针对 npm/pnpm/yarn/bun 转发的前端框架脚本：按包管理器习惯处理 -- 分隔符并追加 --port / --host
    private static List<String> rewriteNodePackageManagerPort(String head, List<String> tokens, Path workdir,
        int port) {
        int scriptIndex = packageScriptIndex(tokens);
        String scriptName = scriptIndex >= 0 ? tokens.get(scriptIndex) : null;
        String scriptBody = findCliPortNodeScriptBody(workdir, scriptName);
        if (scriptBody == null) return tokens;
        boolean isPnpm = "pnpm".equals(head) || "pnpm.cmd".equals(head);
        List<String> normalized = isPnpm ? stripPnpmDoubleDash(tokens, scriptIndex) : tokens;
        boolean needsDoubleDash = "npm".equals(head) || "npm.cmd".equals(head);
        List<String> updated = replaceOrAppendPortFlag(normalized, port, needsDoubleDash);
        return invokesVite(scriptBody) ? ensureViteLoopbackHost(updated, scriptBody, needsDoubleDash) : updated;
    }

    // 仅覆写命令里已经显式写死的 Spring Boot 端口参数（未写死时靠注入 SERVER_PORT 环境变量生效）
    private static List<String> rewriteSpringBootPort(List<String> tokens, int port) {
        String portStr = String.valueOf(port);
        List<String> out = new ArrayList<>(tokens);
        boolean changed = false;

        // 逐个参数查找 --server.port、-Dserver.port= 和内嵌 spring-boot.run.arguments 里的端口
        for (int i = 1; i < out.size(); i++) {
            String tok = out.get(i);
            if ("--server.port".equals(tok) && i + 1 < out.size() && out.get(i + 1).matches("\\d{2,5}")) {
                out.set(++i, portStr);
                changed = true;
                continue;
            }
            String rewritten = rewriteSingleSpringBootToken(tok, portStr);
            if (rewritten != null) {
                out.set(i, rewritten);
                changed = true;
            }
        }
        return changed ? out : tokens;
    }

    private static String rewriteSingleSpringBootToken(String tok, String portStr) {
        if (hasNumericFlagValue(tok, "--server.port=")) return "--server.port=" + portStr;
        if (hasNumericFlagValue(tok, "-Dserver.port=")) return "-Dserver.port=" + portStr;
        if (!tok.startsWith("-Dspring-boot.run.arguments=") && !tok.startsWith("--args=")) return null;
        Matcher m = EMBEDDED_SERVER_PORT.matcher(tok);
        return m.find() ? m.replaceAll("$1" + portStr) : null;
    }

    private static boolean hasNumericFlagValue(String tok, String prefix) {
        return tok.startsWith(prefix) && tok.substring(prefix.length()).matches("\\d{2,5}");
    }

    // 命令行里已经有 --port/-p/--port= 就原地替换，没有就在末尾追加（npm run 需要先补 -- 透传）
    private static List<String> replaceOrAppendPortFlag(List<String> tokens, int port, boolean insertDoubleDash) {
        String portStr = String.valueOf(port);
        List<String> out = new ArrayList<>(tokens);
        boolean replaced = false;

        // 先尝试原地替换已有端口开关
        for (int i = 1; i < out.size(); i++) {
            String tok = out.get(i);
            if (("--port".equals(tok) || "-p".equals(tok)) && i + 1 < out.size() && out.get(i + 1).matches("\\d{2,5}")) {
                out.set(i + 1, portStr);
                replaced = true;
            } else if (tok.startsWith("--port=") && tok.substring("--port=".length()).matches("\\d{2,5}")) {
                out.set(i, "--port=" + portStr);
                replaced = true;
            }
        }
        if (replaced) {
            return out;
        }
        // 原命令没写端口开关时，按需先加 "--" 再追加 "--port <port>"
        if (insertDoubleDash && !out.contains("--")) {
            out.add("--");
        }
        out.add("--port");
        out.add(portStr);
        return out;
    }

    // 改写 Django manage.py runserver 后面的 [host:]port 位置参数，没写则补 127.0.0.1:<port>
    private static List<String> rewriteDjangoRunserverPort(List<String> tokens, int runserverIdx, int port) {
        List<String> out = new ArrayList<>(tokens);
        for (int i = runserverIdx + 1; i < out.size(); i++) {
            String tok = out.get(i);
            Matcher m = tok.startsWith("-") ? null : HOST_PORT_TOKEN.matcher(tok);
            if (m != null && m.matches()) {
                out.set(i, (m.group(1) == null ? "" : m.group(1)) + port);
                return out;
            }
        }
        out.add("127.0.0.1:" + port);
        return out;
    }

    // 定位 npm/pnpm/yarn/bun 命令里的脚本名下标（如 "npm run dev" 返回 2，"pnpm dev" 返回 1）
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

    // 读 package.json 里的 scripts.<scriptName>，确认它调用的是支持 --port 的前端 CLI 框架才返回脚本正文
    @SuppressWarnings("unchecked")
    private static String findCliPortNodeScriptBody(Path workdir, String scriptName) {
        if (workdir == null || scriptName == null || scriptName.isBlank()) {
            return null;
        }
        Path pkg = workdir.resolve("package.json");
        if (!Files.isRegularFile(pkg)) {
            return null;
        }
        // 限制文件体积在 64KB 以内解析 JSON，只有命中 vite/next/nuxt/astro 才允许追加 --port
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
            return matchesCliPortFramework(body) ? body : null;
        } catch (IOException | RuntimeException e) {
            log.debug("读取 package.json 判断 CLI 端口框架失败 ({}): {}", pkg, e.getMessage());
            return null;
        }
    }

    private static boolean matchesCliPortFramework(String body) {
        String lower = body.toLowerCase(Locale.ROOT);
        for (String fw : CLI_PORT_FRAMEWORKS) {
            if (Pattern.compile("(?i)(?:^|[\\s&;/\\\\])" + Pattern.quote(fw) + "(?:$|[\\s\"'])").matcher(lower)
                .find()) return true;
        }
        return false;
    }

    private static boolean isCmdShellWrapper(List<String> command) {
        if (command.size() < 3 || !"/c".equalsIgnoreCase(command.get(1))) {
            return false;
        }
        String head = CommandPolicy.leaf(command.getFirst()).toLowerCase(Locale.ROOT);
        return "cmd".equals(head) || "cmd.exe".equals(head);
    }

    private static boolean containsToken(List<String> tokens, String needle) {
        return indexOfToken(tokens, needle) >= 0;
    }

    private static int indexOfToken(List<String> tokens, String needle) {
        for (int i = 0; i < tokens.size(); i++) {
            if (needle.equals(CommandPolicy.leaf(tokens.get(i)).toLowerCase(Locale.ROOT))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean hasHostFlag(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if ("--host".equals(token) || "-H".equals(token) || token.startsWith("--host=")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasHostFlagInScript(String scriptBody) {
        return scriptBody != null && !scriptBody.isBlank() && SCRIPT_HOST_FLAG.matcher(scriptBody).find();
    }
}
