package com.pilot.core.mcp;

import com.pilot.kit.util.Copies;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 单个 MCP 服务器的配置（支持本地 stdio 与远程 Streamable HTTP 传输）
 * <p>
 * {@code toString()} 仅输出 {@code env}/{@code headers} 的键名，不泄露敏感凭据明文。
 */
public record McpServerConfig(String name, String transport, String command, List<String> args, Map<String, String> env,
        String url, Map<String, String> headers, String unsupported, OAuthConfig oauth) {

    public static final String TRANSPORT_STDIO = "stdio"; // 本地子进程 stdio 传输
    public static final String TRANSPORT_HTTP = "http"; // 远程 Streamable HTTP 传输

    /**
     * 远程 MCP 的 OAuth 2.1 客户端凭据配置（{@code toString()} 自动脱敏）
     */
    public record OAuthConfig(String tokenUrl, String clientId, String clientSecret, String scope) {

        public OAuthConfig {
            tokenUrl = Copies.trimmed(tokenUrl);
            clientId = Copies.trimmed(clientId);
            clientSecret = Copies.text(clientSecret);
            scope = Copies.trimmed(scope);
        }

        public boolean configured() {
            return !tokenUrl.isEmpty() && !clientId.isEmpty();
        }

        @Override
        public String toString() {
            return "OAuthConfig[tokenUrl=" + tokenUrl + ", clientId=" + clientId + ", scope=" + scope + "]";
        }
    }

    public McpServerConfig {
        transport = normalizeTransport(transport);
        args = Copies.list(args);
        env = Copies.map(env);
        url = Copies.trimmed(url);
        headers = Copies.map(headers);
    }

    public McpServerConfig(String name, String transport, String command, List<String> args, Map<String, String> env,
            String url, Map<String, String> headers, String unsupported) {
        this(name, transport, command, args, env, url, headers, unsupported, null);
    }

    /**
     * 向后兼容的 stdio 构造器
     */
    public McpServerConfig(String name, String command, List<String> args, Map<String, String> env,
            String unsupported) {
        this(name, TRANSPORT_STDIO, command, args, env, "", Map.of(), unsupported, null);
    }

    public static McpServerConfig remote(String name, String transport, String url, Map<String, String> headers,
            String unsupported) {
        return remote(name, transport, url, headers, unsupported, null);
    }

    public static McpServerConfig remote(String name, String transport, String url, Map<String, String> headers,
            String unsupported, OAuthConfig oauth) {
        return new McpServerConfig(name, TRANSPORT_HTTP, null, List.of(), Map.of(), url, headers, unsupported, oauth);
    }

    public boolean isRemote() {
        return TRANSPORT_HTTP.equals(transport);
    }

    // 未标记 unsupported 且具备远程 url 或本地 command 时才算可用配置
    public boolean usable() {
        if (unsupported != null) {
            return false;
        }
        return isRemote() ? !url.isBlank() : (command != null && !command.isBlank());
    }

    /**
     * 生成界面与能力清单展示用的命令或远程端点摘要
     */
    public String displayCommand() {
        if (isRemote()) {
            return transport.toUpperCase(Locale.ROOT) + " " + url;
        }
        if (command == null) {
            return "";
        }
        return args.isEmpty() ? command : command + " " + String.join(" ", args);
    }

    /**
     * 校验远程 MCP URL：仅允许 http/https，禁止在地址中内嵌账号密码
     */
    public static String validateRemoteUrl(String rawUrl) {
        // 先判空并尝试按标准 URI 解析
        if (rawUrl == null || rawUrl.isBlank()) {
            return "缺少远程 MCP 服务器 url";
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.strip());
        } catch (IllegalArgumentException e) {
            return "远程 MCP url 不是合法地址：" + rawUrl;
        }

        // 只放行带主机名的 http/https，并禁止 user:pass@ 内嵌凭证（防日志和展示误泄密码）
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return "远程 MCP url 只支持 http/https 协议：" + rawUrl;
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            return "远程 MCP url 缺少主机名：" + rawUrl;
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isBlank()) {
            return "远程 MCP url 不允许内嵌账号密码，请改用 headers 传递认证信息";
        }
        return null;
    }

    // 把各种 http / streamable-http 别名归一化成 http，其余默认归类为本地 stdio
    public static String normalizeTransport(String raw) {
        if (raw == null || raw.isBlank()) {
            return TRANSPORT_STDIO;
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "http", "streamable-http", "streamable_http", "streamablehttp" -> TRANSPORT_HTTP;
            default -> TRANSPORT_STDIO;
        };
    }

    @Override
    public String toString() {
        if (isRemote()) {
            return "McpServerConfig[name=" + name + ", transport=" + transport + ", url=" + url + ", headers="
                    + headers.keySet() + ", unsupported=" + unsupported + "]";
        }
        return "McpServerConfig[name=" + name + ", transport=" + transport + ", command=" + command + ", args=" + args
                + ", env=" + env.keySet() + ", unsupported=" + unsupported + "]";
    }
}
