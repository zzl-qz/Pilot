package com.pilot.core.mcp;

import com.pilot.core.http.BoundedHttp;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * 远程 MCP 的 OAuth 2.1 Bearer 令牌提供者：支持 {@code client_credentials} 换取令牌并按过期时间提前刷新
 * <p>
 * 不跟随重定向，异常与日志中永不输出 {@code client_secret} 或 {@code access_token} 明文。
 */
class McpOAuthTokenProvider {

    private static final Duration TOKEN_TIMEOUT = Duration.ofSeconds(15); // 令牌接口请求超时
    private static final long REFRESH_SKEW_SECONDS = 60L; // 过期前提前刷新的缓冲秒数

    private final McpServerConfig.OAuthConfig config; // OAuth 客户端凭据配置
    private final HttpClient http; // 复用的受限 HTTP 客户端
    private final ObjectMapper mapper; // 令牌 JSON 解析器
    private final Clock clock; // 时钟（支持测试注入）

    private volatile String cachedToken; // 当前缓存的 Bearer 令牌
    private volatile Instant expiresAt = Instant.EPOCH; // 令牌过期时间

    McpOAuthTokenProvider(McpServerConfig.OAuthConfig config, HttpClient http, ObjectMapper mapper) {
        this(config, http, mapper, Clock.systemUTC());
    }

    McpOAuthTokenProvider(McpServerConfig.OAuthConfig config, HttpClient http, ObjectMapper mapper, Clock clock) {
        this.config = Checks.isNotNull(config, "OAuth 配置不能为空");
        this.http = Checks.isNotNull(http, "HTTP 客户端不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.clock = Checks.isNotNull(clock, "时钟不能为空");
    }

    /**
     * 获取当前可用的 Bearer 令牌；离过期不到 60 秒时自动走 client_credentials 重新换取
     */
    synchronized String bearerToken() {
        // 缓存还在安全期内直接复用，避免每次 RPC 都打令牌接口
        Instant now = clock.instant();
        if (cachedToken != null && !cachedToken.isBlank()
                && now.isBefore(expiresAt.minusSeconds(REFRESH_SKEW_SECONDS))) {
            return cachedToken;
        }

        // 校验 tokenUrl 合法性并拼装标准 x-www-form-urlencoded 表单（绝不打日志泄露 secret）
        String invalid = McpServerConfig.validateRemoteUrl(config.tokenUrl());
        Checks.isTrue(invalid == null, () -> new McpException("MCP OAuth tokenUrl 无效：" + invalid));
        StringBuilder form = new StringBuilder("grant_type=client_credentials");
        form.append("&client_id=").append(encode(config.clientId()));
        if (!config.clientSecret().isEmpty()) {
            form.append("&client_secret=").append(encode(config.clientSecret()));
        }
        if (!config.scope().isEmpty()) {
            form.append("&scope=").append(encode(config.scope()));
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(config.tokenUrl()))
                .timeout(TOKEN_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form.toString(), StandardCharsets.UTF_8))
                .build();

        // 受 64 KiB 响应上限保护拉取并缓存 access_token，expires_in 下限兜底 60 秒防死循环刷新
        try (BoundedHttp.Exchange exchange = BoundedHttp.open(http, req, TOKEN_TIMEOUT, 64 * 1024)) {
            int code = exchange.statusCode();
            byte[] body = exchange.body().readAllBytes();
            Checks.isTrue(code >= 200 && code < 300, () -> new McpException("MCP OAuth 令牌请求失败（HTTP " + code + "）"));
            JsonNode json = mapper.readTree(body);
            String token = json.path("access_token").asString("").strip();
            Checks.isTrue(!token.isEmpty(), () -> new McpException("MCP OAuth 响应缺少 access_token"));
            long expiresIn = Math.max(60L, json.path("expires_in").asLong(3600L));
            cachedToken = token;
            expiresAt = now.plusSeconds(expiresIn);
            return token;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException("MCP OAuth 令牌请求被中断");
        } catch (IOException | RuntimeException e) {
            if (e instanceof McpException me) {
                throw me;
            }
            throw new McpException("MCP OAuth 令牌获取失败：" + e.getMessage());
        }
    }

    /**
     * 遭遇 HTTP 401 时强制刷新令牌；若已被并发请求刷新则直接复用新令牌
     */
    synchronized String refreshBearerToken(String failedToken) {
        if (cachedToken != null && !cachedToken.isBlank() && failedToken != null && !failedToken.equals(cachedToken)
                && clock.instant().isBefore(expiresAt.minusSeconds(REFRESH_SKEW_SECONDS))) {
            return cachedToken;
        }
        cachedToken = null;
        expiresAt = Instant.EPOCH;
        return bearerToken();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}
