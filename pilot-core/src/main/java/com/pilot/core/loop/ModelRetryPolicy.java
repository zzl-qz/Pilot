package com.pilot.core.loop;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelFailureSignals;
import com.pilot.core.model.ModelProfile;

/**
 * 模型请求失败时的重试判定。
 *
 * <p>原则上“能连上但没被受理”才放弃，其余都可以重试，但放慢节奏：
 * <ul>
 *   <li>网络类（连不上、超时、连接中途断开）与服务端暂时性故障（408、429、5xx）：
 *       交给 {@link RetryBudget} 做指数退避、抖动与预算控制，不再固定节奏地无限重试。</li>
 *   <li>明确的鉴权/权限、余额或额度耗尽、模型不支持、请求或响应结构非法：重试不会变好，立刻失败。</li>
 * </ul>
 *
 * <p>判断放在这里而不是 AgentLoop 里，是因为它是纯函数、边界又多（异常链、状态码文本），
 * 单独拿出来可以直接覆盖每种情况。
 */
public final class ModelRetryPolicy {
    /** 退避基准：第一次重试从此起步，之后逐次翻倍直到上限。 */
    public static final long RETRY_DELAY_MS = 1_000L;
    /** 单次退避上限，避免长故障时等待过久。 */
    public static final long MAX_RETRY_DELAY_MS = 30_000L;
    /** 同一端点连续这么多次连接级失败就停止重试或无缝切换备用端点，不必等到退避预算耗尽。 */
    public static final int CONNECTION_BREAKER_FAILURES = 3;
    private static final long MAX_PARSED_RETRY_AFTER_SECONDS = 86_400L;
    private static final Pattern HTTP_STATUS = Pattern.compile("(?i)\\bHTTP(?:/\\d+(?:\\.\\d+)?)?\\s+([1-5]\\d{2})\\b");
    private static final Pattern RETRY_AFTER_SECONDS = Pattern.compile("(?i)\\bretry-after\\s*[:=]\\s*(\\d{1,6})\\b");
    /** 连接级中断：握手失败、流被对端提前关闭、连接被重置或拒绝。 */
    private static final Pattern CONNECTION_LOST = Pattern
        .compile("(?i)handshake|eof|connection reset|connection refused|broken pipe|socket closed|prematurely closed|"
            + "unexpected end of stream|goaway|connect timed out");

    private ModelRetryPolicy() {
    }

    /** 第 {@code attempt} 次重试的基准等待（不含抖动）。 */
    public static long delayMs(int attempt) {
        int exponent = Math.max(0, Math.min(attempt - 1, 20));
        long delay = RETRY_DELAY_MS << Math.min(exponent, 20);
        return Math.min(MAX_RETRY_DELAY_MS, delay);
    }

    /** 这个错误值不值得重试。 */
    public static boolean isTransient(RuntimeException error) {
        return classify(error).retryable();
    }

    /**
     * 是不是连接级中断（握手失败、EOF、连接被重置）。
     *
     * <p>这类失败通常是端点不可达或链路被掐断，重试同样的请求只会熬满退避预算，
     * 所以单独计数，连续 {@link #CONNECTION_BREAKER_FAILURES} 次就熔断。
     */
    public static boolean connectionLost(String message) {
        return message != null && CONNECTION_LOST.matcher(message).find();
    }

    /**
     * 根据 HTTP 状态码或故障类别选择分级退避档位（429 限流 / 5xx 服务端异常 / 网络断连）。
     */
    public static RetryBudget.Tier tierOf(RuntimeException error) {
        int code = statusCodeOf(error);
        if (code == 429) {
            return RetryBudget.Tier.RATE_LIMIT;
        }
        if (code == 408 || code >= 500) {
            return RetryBudget.Tier.SERVER_ERROR;
        }
        ModelFailureKind kind = classify(error);
        if (kind == ModelFailureKind.NETWORK || kind == ModelFailureKind.INCOMPLETE) {
            return RetryBudget.Tier.NETWORK;
        }
        return RetryBudget.Tier.DEFAULT;
    }

    /** 读取异常链中模型端点返回的 Retry-After 毫秒数（支持结构化字段与文本兜底解析）；无提示时返回 {@code -1}。 */
    public static long retryAfterMs(RuntimeException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelClientException client && client.retryAfterMs() >= 0) {
                return client.retryAfterMs();
            }
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message == null || message.isBlank()) {
                continue;
            }
            Matcher matcher = RETRY_AFTER_SECONDS.matcher(message);
            if (matcher.find()) {
                long seconds = Long.parseLong(matcher.group(1));
                if (seconds > 0L) {
                    return Math.min(seconds, MAX_PARSED_RETRY_AFTER_SECONDS) * 1_000L;
                }
            }
        }
        return -1L;
    }

    private static int statusCodeOf(RuntimeException error) {
        if (error == null) {
            return 0;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelClientException client && client.statusCode() > 0) {
                return client.statusCode();
            }
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            Matcher status = HTTP_STATUS.matcher(cause.getMessage() == null ? "" : cause.getMessage());
            if (status.find()) {
                return Integer.parseInt(status.group(1));
            }
        }
        return 0;
    }

    /**
     * 判定失败分类。
     *
     * <p>优先用 {@link ModelClientException#kind()} 的结构化分类；没有分类时退回消息文本判断，
     * 因为历史异常与测试替身只带消息（状态码和原因一般都拼在消息里）。
     * 再兜一层 {@link IOException} 异常链，覆盖连接被重置这类没有状态码的情况。
     */
    public static ModelFailureKind classify(RuntimeException error) {
        return classify(error, null);
    }

    static ModelFailureKind classify(RuntimeException error, ModelProfile profile) {
        if (error == null) {
            return ModelFailureKind.PERMANENT;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelClientException client && client.kind() != null) {
                return ModelFailureSignals.classifyClientFailure(client, profile);
            }
        }
        return classifyUnstructured(error);
    }

    private static ModelFailureKind classifyUnstructured(RuntimeException error) {
        String message = error.getMessage() == null ? "" : error.getMessage();
        // 主动中断（取消、超时杀线程）不该重试，否则用户点了停止还要再等一轮
        if (message.contains("被中断")) {
            return ModelFailureKind.INTERRUPTED;
        }
        // 余额不足、额度耗尽重试多少次都一样
        if (ModelFailureSignals.billingOrQuota(message)) {
            return ModelFailureKind.PERMANENT;
        }
        int status = statusCodeOf(error);
        if (status > 0) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause.getMessage() != null && HTTP_STATUS.matcher(cause.getMessage()).find()) {
                    return ModelFailureSignals.statusKind(status, cause.getMessage());
                }
            }
            return ModelFailureSignals.statusKind(status, message);
        }
        if (message.contains("模型请求失败") || message.contains("流式模型请求失败")) {
            return ModelFailureKind.NETWORK;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof IOException) {
                return ModelFailureKind.NETWORK;
            }
        }
        return ModelFailureKind.PERMANENT;
    }
}
