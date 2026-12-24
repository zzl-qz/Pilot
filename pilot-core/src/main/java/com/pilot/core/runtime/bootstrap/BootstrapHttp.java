package com.pilot.core.runtime.bootstrap;

import java.io.IOException;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 启动引导专用 HTTP 客户端构造工具
 * <p>
 * 复用系统既有代理环境变量与系统信任证书，不降低 TLS 校验，也不把代理凭据写入命令行或异常消息；
 * 供 JEP 458 源码直启编译，须保持零外部依赖，仅使用 JDK 内置 API。
 */
final class BootstrapHttp {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(20); // TCP 连接超时
    private static final int DEFAULT_HTTP_PROXY_PORT = 80; // 未显式指定端口时的默认 HTTP 代理端口

    private BootstrapHttp() {
    }

    /**
     * 按环境变量中的 HTTPS_PROXY / HTTP_PROXY / NO_PROXY 构造 HTTP 客户端
     */
    static HttpClient client(Map<String, String> env) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL);

        String rawProxy = variable(env, "HTTPS_PROXY");
        if (rawProxy.isBlank()) {
            rawProxy = variable(env, "HTTP_PROXY");
        }
        if (rawProxy.isBlank()) {
            return builder.build();
        }

        // 仅允许 HTTP CONNECT 代理，解析失败时不回显可能含凭据的原始地址
        URI proxy = parseProxyUri(rawProxy);
        int port = proxy.getPort() < 0 ? DEFAULT_HTTP_PROXY_PORT : proxy.getPort();
        InetSocketAddress address = new InetSocketAddress(proxy.getHost(), port);
        String noProxy = variable(env, "NO_PROXY");

        builder.proxy(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                return bypass(uri.getHost(), noProxy)
                        ? List.of(Proxy.NO_PROXY)
                        : List.of(new Proxy(Proxy.Type.HTTP, address));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress target, IOException failure) {
                // 不记录可能包含代理认证信息的地址
            }
        });

        // 代理地址携带用户名密码时，通过 Authenticator 按目标主机和端口精准提供凭据
        configureAuthenticator(builder, proxy, port);
        return builder.build();
    }

    /**
     * 判断目标主机是否命中 NO_PROXY 排除规则（支持 *、精确主机名与 .domain 后缀）
     */
    static boolean bypass(String host, String exclusions) {
        if (host == null || exclusions == null || exclusions.isBlank()) {
            return false;
        }

        // 逐条比对逗号分隔规则：支持通配 *、精确域名以及带或不带前导点的子域后缀
        String lowerHost = host.toLowerCase(Locale.ROOT);
        for (String item : exclusions.split(",")) {
            String rule = item.trim();
            if (rule.isEmpty()) {
                continue;
            }
            if ("*".equals(rule) || host.equalsIgnoreCase(rule)) {
                return true;
            }
            String domain = rule.startsWith(".") ? rule.substring(1) : rule;
            if (!domain.isBlank() && host.equalsIgnoreCase(domain)) {
                return true;
            }
            if (!domain.isBlank() && lowerHost.endsWith("." + domain.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    // 校验代理地址只放行 http 协议；报错故意不回显原值，防止把代理账号密码打到日志里
    private static URI parseProxyUri(String value) {
        try {
            URI proxy = URI.create(value);
            if (!"http".equals(proxy.getScheme()) || proxy.getHost() == null) {
                throw new IllegalArgumentException();
            }
            return proxy;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("下载代理配置无效，请使用 HTTP CONNECT 代理地址");
        }
    }

    // 代理 URL 带 user:pass 时注册认证器，仅在目标主机和端口完全吻合时才吐出凭据防泄露
    private static void configureAuthenticator(HttpClient.Builder builder, URI proxy, int port) {
        if (proxy.getRawUserInfo() == null) {
            return;
        }

        // 先对 URL 编码后的账号密码解码，再绑定给只匹配当前代理 host:port 的 Authenticator
        String[] credentials = proxy.getRawUserInfo().split(":", 2);
        String user = URLDecoder.decode(credentials[0], StandardCharsets.UTF_8);
        char[] password = credentials.length == 2
                ? URLDecoder.decode(credentials[1], StandardCharsets.UTF_8).toCharArray()
                : new char[0];
        String host = proxy.getHost();
        builder.authenticator(new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return getRequestorType() == RequestorType.PROXY
                        && host.equalsIgnoreCase(getRequestingHost())
                        && port == getRequestingPort()
                        ? new PasswordAuthentication(user, password)
                        : null;
            }
        });
    }

    // 不区分大小写读取代理环境变量（兼容 Linux/macOS 小写 https_proxy 与 Windows 大小写混写）
    private static String variable(Map<String, String> env, String key) {
        return env.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(key))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse("");
    }
}
