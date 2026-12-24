package com.pilot.server.mcp;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.EndpointSecurity;

/**
 * MCP 连接器跨平台预检与错误诊断转译工具。
 * 探活前校验远程 URL 合法性/SSRF 及三平台 stdio 可执行命令；运行时异常统一转为可读中文提示并经
 * {@link McpSecretRedactor#scrubDiagnosticText(String)} 脱敏截断。
 */
final class McpConnectivityDiagnostics {

    private static final String DEFAULT_WINDOWS_PATHEXT = ".COM;.EXE;.BAT;.CMD"; // Windows 默认可执行扩展名列表
    private static final Pattern HTTP_STATUS = Pattern
        .compile("(?i)(?:HTTP\\s*|状态码\\s*|status\\s*(?:code\\s*)?[=:]?\\s*)(401|403|404|405|429|500|502|503|504)\\b"); // 远程错误 HTTP 状态码提取
    private static final Pattern JAVA_EXCEPTION_PREFIX =
        Pattern.compile("\\b(?:java|javax|jdk|sun|org|com|io|tools)\\.[A-Za-z0-9_.$]+(?:Exception|Error)\\s*:\\s*"); // Java 异常类名前缀
    private static final Pattern STACK_FRAME = Pattern.compile("(?m)\\r?\\n\\s*at\\s+[A-Za-z0-9_.$]+\\(.*\\)$"); // Java 堆栈行匹配

    private McpConnectivityDiagnostics() {
    }

    /** 探活前快速预检；返回 {@code null} 表示通过预检，可继续实际启动或建连。 */
    static String preflight(McpServerConfig config, Path workspace) {
        return preflight(config, workspace, HostOs.name(), RuntimeEnvironment.bundledBinPath(), System.getenv());
    }

    /** 可注入平台名与环境变量的预检重载，便于三平台离线单测。 */
    static String preflight(McpServerConfig config, Path workspace, String osName, String bundledBinPath,
        Map<String, String> systemEnv) {
        Checks.isNotNull(config, "config 不能为空");
        if (!config.usable()) {
            return humanizeError(config.unsupported() == null ? "缺少 command" : config.unsupported(), null, config);
        }
        if (config.isRemote()) return preflightRemote(config);
        return preflightStdio(config, workspace, HostOs.isWindows(osName), bundledBinPath,
            systemEnv == null ? Map.of() : systemEnv);
    }

    /** 连远程服务器前先查地址格式，并排除云主机内部的元数据地址。 */
    private static String preflightRemote(McpServerConfig config) {
        String urlError = McpServerConfig.validateRemoteUrl(config.url());
        if (urlError != null) return McpSecretRedactor.scrubDiagnosticText(urlError, config.url());
        if (EndpointSecurity.isCloudMetadataUrl(config.url())) {
            return "无法连接远程 MCP 服务器：地址指向云元数据服务，已出于安全原因拦截";
        }
        return null;
    }

    /** 将运行时或探活异常翻译为脱敏中文诊断，无有效内容时返回兜底提示。 */
    static String humanizeError(String rawMessage, Throwable cause, McpServerConfig config) {
        boolean remote = config != null && config.isRemote();
        String rawUrl = remote ? config.url() : null;
        String combined = collectDiagnosticText(rawMessage, cause);
        String lower = combined.toLowerCase(Locale.ROOT);

        // 保留明确的配置或协议校验提示（例如 http/https、已禁用、缺少 command）
        if (lower.contains("http/https") || combined.contains("不允许内嵌账号密码") || combined.contains("缺少远程 MCP")
            || combined.contains("已禁用") || combined.contains("配置文件无法解析")) {
            return McpSecretRedactor.scrubDiagnosticText(stripJavaNoise(rawMessage == null ? combined : rawMessage),
                rawUrl);
        }

        String remoteHint = remote ? classifyRemoteNetworkError(cause, combined, lower, rawUrl) : null;
        if (remoteHint != null) return remoteHint;

        if (hasCause(cause, HttpTimeoutException.class) || hasCause(cause, SocketTimeoutException.class)
            || hasCause(cause, TimeoutException.class) || lower.contains("timed out") || lower.contains("timeout")
            || combined.contains("超时")) {
            return remote ? "连接远程 MCP 服务器超时：请检查网络连通性、代理设置或远端服务响应状态"
                : "无法启动或连接本地 MCP 服务器（超时）：首次运行 npx/uvx 拉取依赖可能较慢，可稍后重试或检查运行日志";
        }

        if (remote && (hasCause(cause, ConnectException.class) || lower.contains("connection refused")
            || lower.contains("connection reset") || lower.contains("connect failed") || combined.endsWith("：null")
            || combined.endsWith(": null"))) {
            return "无法连接远程 MCP 服务器：目标主机拒绝连接、服务未启动或被防火墙拦截";
        }

        String localHint = remote ? null : classifyLocalProcessError(combined, lower);
        if (localHint != null) return localHint;

        String cleaned = stripJavaNoise(rawMessage == null ? combined : rawMessage);
        if (cleaned.isBlank() || cleaned.endsWith("：null") || cleaned.endsWith(": null")) {
            return remote ? "无法连接远程 MCP 服务器：请检查服务地址、认证头与网络状态" : "无法启动 MCP 服务器：请检查命令配置与运行日志";
        }
        return McpSecretRedactor.scrubDiagnosticText(cleaned, rawUrl);
    }

    /** 分清远端已经回了错误，还是请求在证书校验或域名解析时就失败了。 */
    private static String classifyRemoteNetworkError(Throwable cause, String combined, String lower, String rawUrl) {
        // 有 HTTP 状态码时按服务端给出的原因提示，别笼统说网络不通。
        String httpHint = classifyRemoteHttpStatus(combined, lower.contains("oauth"));
        if (httpHint != null) return McpSecretRedactor.scrubDiagnosticText(httpHint, rawUrl);
        if (hasCause(cause, SSLException.class) || lower.contains("sslhandshake") || lower.contains("pkix path")
            || lower.contains("certificate") || lower.contains("x509") || lower.contains("tls handshake")
            || lower.contains("handshake_failure") || lower.contains("javax.net.ssl")) {
            return "远程 MCP HTTPS 证书校验失败（TLS 握手异常）：请检查目标站点证书链、系统时间或本机代理证书配置";
        }
        // 不同系统对同一种域名解析失败有不同的报错文字。
        if (hasCause(cause, UnknownHostException.class) || hasCause(cause, UnresolvedAddressException.class)
            || lower.contains("unknownhost") || lower.contains("unresolvedaddress")
            || lower.contains("nodename nor servname") || lower.contains("name or service not known")
            || lower.contains("temporary failure in name resolution") || lower.contains("no such host")) {
            return "无法解析远程 MCP 主机名：请检查 URL 域名拼写、本机网络连接或代理配置";
        }
        return null;
    }

    /** 本地进程没能启动时，区分缺程序、没权限和商店占位程序。 */
    private static String classifyLocalProcessError(String combined, String lower) {
        // Windows 可能找得到命令，打开却只跳转应用商店，单独提示用户安装。
        if (lower.contains("python was not found") || lower.contains("microsoft store") || lower.contains("error=1920")
            || combined.contains("应用商店")) {
            return "无法启动 MCP 服务器：命中了 Windows 应用商店占位程序（实际运行时未安装），请在系统安装完整的对应运行时并配置到 PATH，或改用绝对路径";
        }
        if (lower.contains("cannot run program") || lower.contains("createprocess error=2")
            || lower.contains("error=2,") || lower.contains("no such file or directory")
            || combined.contains("系统找不到指定的文件")) {
            return "无法启动 MCP 服务器：找不到可执行命令，请确认命令已安装并加入 PATH，或改用绝对路径";
        }
        if (lower.contains("error=13") || lower.contains("permission denied") || combined.contains("拒绝访问")) {
            return "无法启动 MCP 服务器：目标可执行文件缺少运行权限，请检查文件权限（macOS/Linux 可执行 chmod +x）";
        }
        return null;
    }

    /** 列表视图对可空 failure 字段做脱敏转译，保持 null 语义不变。 */
    static String humanizeOptionalFailure(String failure, McpServerConfig config) {
        if (failure == null) {
            return null;
        }
        return humanizeError(failure, null, config);
    }

    /** 按将来启动子进程时用的路径检查命令，这一步不实际启动服务。 */
    private static String preflightStdio(McpServerConfig config, Path workspace, boolean windows, String bundledBinPath,
        Map<String, String> systemEnv) {
        String command = config.command() == null ? "" : config.command().strip();
        if (command.isEmpty()) {
            return "无法启动 MCP 服务器（" + config.name() + "）：缺少 command 配置";
        }
        // 配了具体路径就只检查那个位置，不能被 PATH 里的同名程序掩盖。
        if (command.contains("/") || command.contains("\\")) {
            return preflightExplicitCommandPath(config, command, workspace, windows, systemEnv);
        }

        // 只有命令名时才展开搜索目录和可能的文件后缀。
        List<Path> searchDirs = searchDirectories(bundledBinPath, config.env(), systemEnv, windows);
        String[] candidateNames = candidateNames(command, config.env(), systemEnv, windows);
        boolean found = ExecutablePath.candidates(searchDirs.stream(), candidateNames)
            .anyMatch(candidate -> isLaunchableFile(candidate, windows));
        if (found) {
            return null;
        }
        return McpSecretRedactor.scrubDiagnosticText("无法启动 MCP 服务器（" + config.name() + "）：在当前 PATH 中未找到命令 \"" + command
            + "\"；" + missingCommandHint(command, windows));
    }

    /** 区分路径写错、文件不存在、填成目录和缺执行权限。 */
    private static String preflightExplicitCommandPath(McpServerConfig config, String command, Path workspace,
        boolean windows, Map<String, String> systemEnv) {
        Path target;
        try {
            target = Path.of(command);
        } catch (InvalidPathException e) {
            return "无法启动 MCP 服务器（" + config.name() + "）：命令路径格式无效，请检查配置的 command";
        }
        // 相对路径以当前工作区为准，不能从 Pilot 进程的启动目录算起。
        if (!target.isAbsolute() && workspace != null) {
            target = workspace.resolve(target).normalize();
        }
        // Windows 下没写后缀也可能找得到，先试完允许的扩展名。
        target = resolveWindowsTargetIfMissing(target, config.env(), systemEnv, windows);
        if (!Files.exists(target)) {
            return McpSecretRedactor
                .scrubDiagnosticText("无法启动 MCP 服务器（" + config.name() + "）：找不到可执行文件 " + command + "，请确认路径存在且命令已安装");
        }
        if (Files.isDirectory(target)) {
            return McpSecretRedactor
                .scrubDiagnosticText("无法启动 MCP 服务器（" + config.name() + "）：command 指向目录而非可执行文件（" + command + "）");
        }
        if (!windows && !Files.isExecutable(target)) {
            return "无法启动 MCP 服务器（" + config.name() + "）：可执行文件缺少运行权限，请执行 chmod +x 后重试";
        }
        return null;
    }

    private static Path resolveWindowsTargetIfMissing(Path target, Map<String, String> configEnv,
        Map<String, String> systemEnv, boolean windows) {
        if (!windows || Files.exists(target)) return target;
        Path resolved = resolveWindowsPathWithPathext(target, configEnv, systemEnv);
        return resolved == null ? target : resolved;
    }

    /** 只在用户指定的目录里补试 Windows 可执行文件后缀。 */
    private static Path resolveWindowsPathWithPathext(Path target, Map<String, String> configEnv,
        Map<String, String> systemEnv) {
        Path parent = target.getParent();
        Path fileName = target.getFileName();
        if (parent == null || fileName == null) {
            return null;
        }
        for (String name : candidateNames(fileName.toString(), configEnv, systemEnv, true)) {
            Path candidate = parent.resolve(name);
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** 按自带工具、服务器配置、系统环境的顺序查找，同一目录只查一次。 */
    private static List<Path> searchDirectories(String bundledBinPath, Map<String, String> configEnv,
        Map<String, String> systemEnv, boolean windows) {
        Set<Path> unique = new LinkedHashSet<>();
        addPathEntries(unique, bundledBinPath, windows);
        if (configEnv != null && !configEnv.isEmpty()) {
            addPathEntries(unique, ExecutablePath.inherited(configEnv), windows);
        }
        addPathEntries(unique, ExecutablePath.inherited(systemEnv), windows);
        return List.copyOf(unique);
    }

    /** 按目标平台拆开 PATH，忽略多余引号和无效片段。 */
    private static void addPathEntries(Set<Path> target, String pathList, boolean windows) {
        if (pathList == null || pathList.isBlank()) {
            return;
        }
        String separator = windows ? ";" : ":";
        for (String raw : pathList.split(Pattern.quote(separator))) {
            String entry = raw.trim();
            if (entry.length() >= 2 && entry.startsWith("\"") && entry.endsWith("\"")) {
                entry = entry.substring(1, entry.length() - 1);
            }
            if (entry.isBlank()) {
                continue;
            }
            try {
                target.add(Path.of(entry));
            } catch (InvalidPathException ignored) {
                // 忽略用户 PATH 中的非法片段
            }
        }
    }

    /** Windows 下用户只写了命令名时，把可能实际启动的文件名列出来。 */
    private static String[] candidateNames(String command, Map<String, String> configEnv, Map<String, String> systemEnv,
        boolean windows) {
        if (!windows) {
            return new String[] {command};
        }
        // 优先用服务器自己的 PATHEXT，没配再看系统环境。
        String pathext = lookupIgnoreCase(configEnv, "PATHEXT");
        if (pathext == null || pathext.isBlank()) {
            pathext = lookupIgnoreCase(systemEnv, "PATHEXT");
        }
        if (pathext == null || pathext.isBlank()) {
            pathext = DEFAULT_WINDOWS_PATHEXT;
        }
        List<String> extensions = new ArrayList<>();
        for (String raw : pathext.split(";")) {
            String ext = raw.trim();
            if (ext.isEmpty()) {
                continue;
            }
            if (!ext.startsWith(".")) {
                ext = "." + ext;
            }
            extensions.add(ext.toLowerCase(Locale.ROOT));
        }
        // 已有可执行后缀的命令不能再拼一遍扩展名。
        String lower = command.toLowerCase(Locale.ROOT);
        for (String ext : extensions) {
            if (lower.endsWith(ext)) {
                return new String[] {command};
            }
        }
        // 按扩展名的配置顺序尝试，最后保留原名。
        List<String> names = new ArrayList<>(extensions.size() + 1);
        for (String ext : extensions) {
            names.add(command + ext);
        }
        names.add(command);
        return names.toArray(String[]::new);
    }

    /** Windows 环境变量名的大小写可能和查询时不一样。 */
    private static String lookupIgnoreCase(Map<String, String> env, String key) {
        if (env == null || env.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** 这里只判断有没有可能启动，真正运行时仍可能发现是商店占位程序。 */
    private static boolean isLaunchableFile(Path candidate, boolean windows) {
        try {
            if (windows) {
                // Windows 应用商店可执行别名（IO_REPARSE_TAG_APPEXECLINK）在 NIO 中 isRegularFile 可能为 false，
                // 预检放行存在且非目录的候选；空占位失败后再由 humanizeError 给出明确指引。
                return Files.exists(candidate) && !Files.isDirectory(candidate)
                    && (Files.isExecutable(candidate) || hasWindowsExecutableExtension(candidate));
            }
            return Files.isRegularFile(candidate) && Files.isExecutable(candidate);
        } catch (SecurityException | InvalidPathException ignored) {
            return false;
        }
    }

    private static boolean hasWindowsExecutableExtension(Path path) {
        String name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".exe") || name.endsWith(".cmd") || name.endsWith(".bat") || name.endsWith(".com");
    }

    /** 根据缺少的命令告诉用户该装哪个工具，先去掉 Windows 文件后缀再匹配。 */
    private static String missingCommandHint(String command, boolean windows) {
        String base = command.toLowerCase(Locale.ROOT);
        if (base.endsWith(".exe") || base.endsWith(".cmd") || base.endsWith(".bat")) {
            base = base.substring(0, base.length() - 4);
        }
        return switch (base) {
            case "npx", "node", "npm" -> "请安装 Node.js 并将其目录加入系统 PATH（或在配置中填写绝对路径）";
            case "uvx", "uv" -> "请先安装 uv 工具链并确保 uvx 在系统 PATH 中（或在配置中填写绝对路径）";
            case "python", "python3" -> windows ? "请安装 Python 并勾选添加到 PATH（若已安装请确认未命中空的 Windows 应用商店占位程序）"
                : "请安装 Python 3 并确认命令位于 PATH 中（或在配置中填写绝对路径）";
            case "docker" -> "请确认 Docker 已安装并已将其命令加入系统 PATH";
            default -> "请确认该命令已在当前系统安装并加入 PATH，或将 command 改为可执行文件的绝对路径";
        };
    }

    /** 同一个 HTTP 状态码，取令牌失败和访问工具失败需要检查的地址不同。 */
    private static String classifyRemoteHttpStatus(String text, boolean oauth) {
        Matcher matcher = HTTP_STATUS.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        String code = matcher.group(1);
        // 取令牌这一步还没访问 MCP 服务，先引导用户检查授权配置。
        if (oauth) {
            return switch (code) {
                case "401", "403" -> "远程 MCP OAuth 认证失败（HTTP " + code + "）：请检查 oauth.clientId、clientSecret 与 scope 配置";
                case "404", "405" -> "远程 MCP OAuth 令牌端点不可用（HTTP " + code + "）：请核对 oauth.tokenUrl 配置是否正确";
                default -> "远程 MCP OAuth 获取令牌失败（HTTP " + code + "）：请检查 OAuth 服务端状态或稍后重试";
            };
        }
        return switch (code) {
            case "401" -> "远程 MCP 鉴权失败（HTTP 401）：请检查 headers 中的 Authorization / API Key 或 OAuth 凭据是否正确且未过期";
            case "403" -> "远程 MCP 拒绝访问（HTTP 403）：当前凭据权限不足或被服务端拦截，请检查认证信息与访问策略";
            case "404" -> "远程 MCP 端点不存在（HTTP 404）：请核对配置的 URL 路径是否正确";
            case "405" -> "远程 MCP 端点不支持当前请求方式（HTTP 405）：请确认服务端支持 Streamable HTTP 协议（而非已废弃的旧版 SSE）";
            case "429" -> "远程 MCP 请求过于频繁（HTTP 429）：服务端已触发限流，请稍后重试";
            default -> "远程 MCP 服务暂时不可用（HTTP " + code + "）：远端服务或网关异常，请稍后重试";
        };
    }

    /** 外层异常可能只写了连接失败，往内找具体原因，相同信息只显示一次。 */
    private static String collectDiagnosticText(String rawMessage, Throwable cause) {
        StringBuilder sb = new StringBuilder();
        if (rawMessage != null && !rawMessage.isBlank()) {
            sb.append(rawMessage.strip());
        }
        Throwable cursor = cause;
        for (int depth = 0; cursor != null && depth < 12; depth++, cursor = cursor.getCause()) {
            String message = cursor.getMessage();
            if (message == null || message.isBlank() || sb.indexOf(message) >= 0) continue;
            if (!sb.isEmpty()) sb.append("；");
            sb.append(message.strip());
        }
        return sb.toString();
    }

    /** 最多往里查十二层，避免异常互相引用时一直查下去。 */
    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 12; depth++, cursor = cursor.getCause()) {
            if (type.isInstance(cursor)) {
                return true;
            }
        }
        return false;
    }

    /** 提示里保留具体错误，去掉堆栈行和开头的异常类名。 */
    private static String stripJavaNoise(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String withoutFrames = STACK_FRAME.matcher(text).replaceAll("");
        String withoutClasses = JAVA_EXCEPTION_PREFIX.matcher(withoutFrames).replaceAll("");
        return withoutClasses.strip();
    }
}
