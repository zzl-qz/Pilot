package com.pilot.server.security;

import java.util.List;
import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * 远程访问安全配置：控制本机/令牌模式、共享访问令牌、允许来源、允许 Host、速率限制与审计开关。
 */
@ConfigurationProperties(prefix = "pilot.security")
public record SecurityProperties(String mode, String token, List<String> allowedOrigins, Integer rateLimitPerMinute,
    Boolean audit, List<String> allowedHosts) {

    public SecurityProperties(String mode, String token, List<String> origins, Integer limit, Boolean audit) {
        this(mode, token, origins, limit, audit, List.of());
    }

    @ConstructorBinding
    public SecurityProperties {
        mode = mode == null || mode.isBlank() ? "local" : mode.strip().toLowerCase(Locale.ROOT);
        token = token == null ? "" : token.strip();
        allowedOrigins = allowedOrigins == null ? List.of()
            : allowedOrigins.stream().filter(origin -> origin != null && !origin.isBlank()).map(String::strip).toList();
        rateLimitPerMinute = rateLimitPerMinute == null || rateLimitPerMinute < 0 ? 0 : rateLimitPerMinute;
        audit = audit == null || audit;
        allowedHosts = allowedHosts == null ? List.of()
            : allowedHosts.stream().filter(host -> host != null && !host.isBlank()).map(String::strip).toList();
    }

    /** 当前是否启用远程访问令牌模式 */
    public boolean tokenMode() {
        return "token".equals(mode);
    }

    /** 当前是否仅允许本机回环访问 */
    public boolean localOnly() {
        return !tokenMode();
    }
}
