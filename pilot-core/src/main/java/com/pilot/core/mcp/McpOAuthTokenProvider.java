package com.pilot.core.mcp;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import com.pilot.core.http.BoundedHttp;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 远程 MCP 的 OAuth 2.1 Bearer 令牌提供者：支持 {@code client_credentials} 换取令牌并按过期时间提前缓存刷新。
 * 不跟随重定向，异常与日志中永不输出 client_secret 或 access_token 明文。
 */
final class McpOAuthTokenProvider {
    private static final Duration TOKEN_TIMEOUT = Duration.ofSeconds(15);
    private static final long REFRESH_SKEW_SECONDS = 60L;

    private final McpServerConfig.OAuthConfig config;
    private final HttpClient http;
    private final ObjectMapper mapper;
    private final Clock clock;

    private volatile String cachedToken;
    private volatile Instant expiresAt = Instant.EPOCH;

    McpOAuthTokenProvider(McpServerConfig.OAuthConfig config, HttpClient http, ObjectMapper mapper) {
        this(config, http, mapper, Clock.systemUTC());
    }

    McpOAuthTokenProvider(McpServerConfig.OAuthConfig config, HttpClient http, ObjectMapper mapper, Clock clock) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.http = Objects.requireNonNull(http, "http must not be null");
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    synchronized String bearerToken() {
        Instant now = clock.instant();
        if (cachedToken != null && !cachedToken.isBlank()
            && now.isBefore(expiresAt.minusSeconds(REFRESH_SKEW_SECONDS))) {
            return cachedToken;
        }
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
        HttpRequest req = HttpRequest.newBuilder(URI.create(config.tokenUrl())).timeout(TOKEN_TIMEOUT)
            .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(form.toString(), StandardCharsets.UTF_8)).build();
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

    /** 当携带 OAuth 令牌遭遇 HTTP 401 时强制刷新令牌；若已被并发请求刷新则直接复用新令牌。 */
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
