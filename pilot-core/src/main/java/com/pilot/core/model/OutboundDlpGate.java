package com.pilot.core.model;

import com.pilot.kit.provider.WireMiddleware;
import com.pilot.kit.provider.model.WireMessage;
import com.pilot.kit.provider.model.WireRequest;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 外部 LLM 出站 DLP（Data Loss Prevention）门禁：在请求体发往非回环远端端点前执行明文凭据扫描与脱敏/阻断，
 * 同时守住 KV-Cache 冻结前缀稳定性（不篡改顶层系统指令、工具定义与首条冻结系统消息）
 */
@Slf4j
public final class OutboundDlpGate {

    public static final String ENV_MODE = "PILOT_OUTBOUND_DLP_MODE"; // 环境变量控制键
    public static final String PROP_MODE = "pilot.outbound.dlp.mode"; // 系统属性控制键

    public enum Mode {
        REDACT, BLOCK, OFF
    }

    /**
     * 出站 DLP 门禁评估结果
     */
    @Getter
    @EqualsAndHashCode
    public static class GateResult {
        private final Object payload; // 处理后的请求体（未命中时原样返回入参引用）
        private final boolean triggered; // 是否命中疑似明文凭据
        private final Mode mode; // 本次评估生效的模式
        private final int hitCount; // 命中的凭据总次数
        private final Set<String> categories; // 命中的凭据类别集合

        // 封装单次出站 DLP 评估结果
        public GateResult(Object payload, boolean triggered, Mode mode, int hitCount, Set<String> categories) {
            this.payload = payload;
            this.triggered = triggered;
            this.mode = mode;
            this.hitCount = hitCount;
            this.categories = categories;
        }

        public Object payload() {
            return payload;
        }

        public boolean triggered() {
            return triggered;
        }

        public Mode mode() {
            return mode;
        }

        public int hitCount() {
            return hitCount;
        }

        public Set<String> categories() {
            return categories;
        }
    }

    private static volatile Mode modeOverride; // 测试或受控运行时覆写模式

    private OutboundDlpGate() {
    }

    /**
     * 供测试或受控运行时覆写模式；传 null 恢复按系统属性与环境变量解析
     */
    public static void setModeOverride(Mode mode) {
        modeOverride = mode;
    }

    /**
     * 解析当前生效的出站 DLP 模式，默认 REDACT；非法配置 fail-closed 回落 REDACT
     */
    public static Mode resolveMode() {
        Mode override = modeOverride;
        if (override != null) {
            return override;
        }
        String raw = System.getProperty(PROP_MODE);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(ENV_MODE);
        }
        return parseMode(raw);
    }

    // 解析出站 DLP 模式字符串，缺省或无效值按 fail-closed 原则回落 REDACT 防误关闭保护
    public static Mode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return Mode.REDACT;
        }

        // 仅明确写 off/disabled/none 才放行，未知拼写全部保守回落脱敏模式
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "redact" -> Mode.REDACT;
            case "block" -> Mode.BLOCK;
            case "off", "disabled", "none" -> Mode.OFF;
            default -> {
                log.warn("无效的 {} 配置值「{}」，按 fail-closed 回落为 redact 模式", ENV_MODE, normalized);
                yield Mode.REDACT;
            }
        };
    }

    /**
     * 判断端点是否指向本机回环地址（localhost、127.0.0.0/8、::1）；零 DNS 查询
     */
    public static boolean isLoopbackEndpoint(URI endpoint) {
        if (endpoint == null) {
            return false;
        }
        String host = endpoint.getHost();
        if (host == null || host.isBlank()) {
            return false;
        }

        // 去掉 IPv6 方括号，纯词法比对 localhost、IPv6 回环与 127.0.0.0/8（绝不发起 DNS 解析防卡顿）
        String normalized = host.strip().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]") && normalized.length() > 2) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        if ("localhost".equals(normalized) || normalized.endsWith(".localhost")) {
            return true;
        }
        if ("::1".equals(normalized) || "0:0:0:0:0:0:0:1".equals(normalized) || "::ffff:127.0.0.1".equals(normalized)
                || "0:0:0:0:0:ffff:127.0.0.1".equals(normalized)) {
            return true;
        }
        return isIpv4Loopback(normalized);
    }

    /**
     * 对即将发往外部模型的 JSON 请求体对象执行出站 DLP 检查（不修改调用方入参）
     */
    public static Object guard(URI endpoint, Object payload) {
        return evaluate(endpoint, payload, resolveMode()).payload();
    }

    /**
     * 使用显式模式评估并脱敏/阻断请求体（不修改调用方入参）
     */
    public static GateResult evaluate(URI endpoint, Object payload, Mode mode) {
        Mode effectiveMode = mode == null ? Mode.REDACT : mode;
        if (effectiveMode == Mode.OFF || payload == null || isLoopbackEndpoint(endpoint)) {
            return new GateResult(payload, false, effectiveMode, 0, Set.of());
        }
        OutboundDlpSanitizer.ScanContext ctx = new OutboundDlpSanitizer.ScanContext();
        Object sanitized = OutboundDlpSanitizer.sanitizeTopLevel(payload, ctx);
        if (ctx.getHits() == 0) {
            return new GateResult(payload, false, effectiveMode, 0, Set.of());
        }
        Set<String> categories = reportOrBlockHit(endpoint, effectiveMode, ctx);
        return new GateResult(sanitized, true, effectiveMode, ctx.getHits(), categories);
    }

    /**
     * 为 WireModelClient（如 Gemini 原生协议）提供统一的出站 DLP 中间件
     */
    public static WireMiddleware wireMiddleware(URI endpoint) {
        return (request, sink, next) -> next.proceed(guardWireRequest(endpoint, request, resolveMode()), sink);
    }

    // 对 WireRequest（如 Gemini 原生协议）执行与 JSON 路径口径一致的出站 DLP 扫描与阻断
    static WireRequest guardWireRequest(URI endpoint, WireRequest request, Mode mode) {
        Mode effectiveMode = mode == null ? Mode.REDACT : mode;
        if (effectiveMode == Mode.OFF || request == null || isLoopbackEndpoint(endpoint)) {
            return request;
        }
        OutboundDlpSanitizer.ScanContext ctx = new OutboundDlpSanitizer.ScanContext();
        List<WireMessage> sanitized = OutboundDlpSanitizer.sanitizeWireMessages(request.getMessages(), ctx);
        if (ctx.getHits() == 0) {
            return request;
        }
        reportOrBlockHit(endpoint, effectiveMode, ctx);
        return new WireRequest(request.getModel(), sanitized, request.getTools(), request.getTimeout(),
                request.getIdleTimeout(), request.getAttributes());
    }

    // 命中疑似明文凭据后记录审计告警；BLOCK 模式下直接抛永久异常阻断请求外发
    private static Set<String> reportOrBlockHit(URI endpoint, Mode effectiveMode,
            OutboundDlpSanitizer.ScanContext ctx) {
        Set<String> categories = Set.copyOf(ctx.getCategories());
        String safeEndpoint = sanitizeEndpoint(endpoint);
        if (effectiveMode == Mode.BLOCK) {
            log.warn("出站 DLP 门禁已阻断发往 {} 的模型请求（mode=block, hits={}, categories={}）", safeEndpoint, ctx.getHits(),
                    categories);
            throw new ModelClientException(ModelFailureKind.PERMANENT,
                    "出站 DLP 门禁已阻断发往外部模型的请求（endpoint=" + safeEndpoint + "，检测到 " + ctx.getHits() + " 处疑似明文凭据，类别="
                            + String.join(",", categories) + "）。请移除凭据，或调整 " + ENV_MODE + "=redact/off。");
        }
        log.warn("出站 DLP 门禁已对发往 {} 的模型请求执行脱敏（mode=redact, hits={}, categories={}）", safeEndpoint, ctx.getHits(),
                categories);
        return categories;
    }

    // 判断 IPv4 地址是否落在 127.0.0.0/8 回环网段（纯数字段校验，无正则回溯）
    private static boolean isIpv4Loopback(String host) {
        if (!host.startsWith("127.")) return false;
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (!isIpv4Octet(part)) return false;
        }
        return true;
    }

    // 校验单个 IPv4 八位段（0~255）
    private static boolean isIpv4Octet(String part) {
        if (part.isEmpty() || part.length() > 3) return false;
        int value = 0;
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c < '0' || c > '9') return false;
            value = value * 10 + (c - '0');
        }
        return value <= 255;
    }

    // 剥离 URL 里的查询串和 userinfo，避免把网关 key 打进 DLP 告警日志
    private static String sanitizeEndpoint(URI endpoint) {
        if (endpoint == null) {
            return "unknown";
        }
        try {
            return new URI(endpoint.getScheme(), null, endpoint.getHost(), endpoint.getPort(), endpoint.getPath(), null,
                    null).toString();
        } catch (Exception ignored) {
            String host = endpoint.getHost();
            return host == null || host.isBlank() ? "remote" : host;
        }
    }
}
