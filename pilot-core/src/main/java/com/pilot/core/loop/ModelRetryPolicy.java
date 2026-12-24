package com.pilot.core.loop;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelFailureSignals;
import com.pilot.core.model.ModelProfile;

/**
 * 模型请求失败分类与重试判定工具：区分网络与服务端暂时性故障（交由 {@link RetryBudget} 退避）
 * 和鉴权、额度耗尽、协议非法等不可重试错误
 */
public final class ModelRetryPolicy {

    public static final long RETRY_DELAY_MS = 1_000L; // 首次重试基准退避时长
    public static final long MAX_RETRY_DELAY_MS = 30_000L; // 单次基准退避上限
    public static final int CONNECTION_BREAKER_FAILURES = 3; // 连续连接级中断快速熔断阈值

    private static final long MAX_PARSED_RETRY_AFTER_SECONDS = 86_400L; // 文本解析 Retry-After 的最大秒数保护
    private static final Pattern HTTP_STATUS =
        Pattern.compile("(?i)\\bHTTP(?:/\\d+(?:\\.\\d+)?)?\\s+([1-5]\\d{2})\\b"); // 异常消息中的 HTTP 状态码
    private static final Pattern RETRY_AFTER_SECONDS =
        Pattern.compile("(?i)\\bretry-after\\s*[:=]\\s*(\\d{1,6})\\b"); // 文本兜底解析 Retry-After 秒数
    private static final Pattern CONNECTION_LOST = Pattern.compile(
        "(?i)handshake|eof|connection reset|connection refused|broken pipe|socket closed|prematurely closed|"
            + "unexpected end of stream|goaway|connect timed out"); // 连接级中断特征

    private ModelRetryPolicy() {
    }

    /**
     * 计算第 attempt 次重试的基准等待毫秒数（不含抖动）
     */
    public static long delayMs(int attempt) {
        int exponent = Math.max(0, Math.min(attempt - 1, 20));
        long delay = RETRY_DELAY_MS << Math.min(exponent, 20);
        return Math.min(MAX_RETRY_DELAY_MS, delay);
    }

    /**
     * 判断异常是否值得重试
     */
    public static boolean isTransient(RuntimeException error) {
        return classify(error).retryable();
    }

    /**
     * 判断错误消息是否属于连接级中断（握手失败、EOF、连接重置等），用于独立计数并触发快速熔断
     */
    public static boolean connectionLost(String message) {
        return message != null && CONNECTION_LOST.matcher(message).find();
    }

    /**
     * 根据 HTTP 状态码或故障分类选择分级退避档位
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

    /**
     * 读取异常链中的 Retry-After 毫秒数（优先结构化字段，其次文本兜底解析）；无提示返回 -1
     */
    public static long retryAfterMs(RuntimeException error) {
        // 先找上游 HTTP 客户端已经解析好的结构化 retryAfterMs
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelClientException client && client.retryAfterMs() >= 0) {
                return client.retryAfterMs();
            }
        }

        // 拿不到结构化字段时，从异常文案里正则兜底捞 Retry-After 秒数并封顶防恶意超大值
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message == null || message.isBlank()) {
                continue;
            }
            Matcher matcher = RETRY_AFTER_SECONDS.matcher(message);
            if (!matcher.find()) continue;
            long seconds = Long.parseLong(matcher.group(1));
            if (seconds > 0L) return Math.min(seconds, MAX_PARSED_RETRY_AFTER_SECONDS) * 1_000L;
        }
        return -1L;
    }

    /**
     * 判定失败分类：优先读取结构化 {@link ModelClientException#kind()}，缺省时回退到异常消息与 IOException 链分析
     */
    public static ModelFailureKind classify(RuntimeException error) {
        return classify(error, null);
    }

    // 结合模型档位（profile）做故障分类，供同包恢复逻辑细判协议兼容与上下文超窗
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

    // 从异常链提取 HTTP 状态码：优先取 ModelClientException 字段，其次从异常文案正则解析
    private static int statusCodeOf(RuntimeException error) {
        if (error == null) {
            return 0;
        }

        // 优先取客户端异常携带的精确 HTTP 状态码
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelClientException client && client.statusCode() > 0) {
                return client.statusCode();
            }
        }

        // 兜底扫异常消息里的 "HTTP 502" 之类字样
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            Matcher status = HTTP_STATUS.matcher(cause.getMessage() == null ? "" : cause.getMessage());
            if (status.find()) {
                return Integer.parseInt(status.group(1));
            }
        }
        return 0;
    }

    // 对非结构化异常做兜底归类：依次识别主动中断、账单欠费、HTTP 状态码与底层 IO 网络异常
    private static ModelFailureKind classifyUnstructured(RuntimeException error) {
        String message = error.getMessage() == null ? "" : error.getMessage();
        // 主动中断（取消或超时中断）不重试，避免用户停止后继续等待
        if (message.contains("被中断")) {
            return ModelFailureKind.INTERRUPTED;
        }
        if (ModelFailureSignals.billingOrQuota(message)) {
            return ModelFailureKind.PERMANENT;
        }
        int status = statusCodeOf(error);
        if (status > 0) return classifyHttpStatus(error, status, message);
        if (message.contains("模型请求失败") || message.contains("流式模型请求失败")) {
            return ModelFailureKind.NETWORK;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof IOException) return ModelFailureKind.NETWORK;
        }
        return ModelFailureKind.PERMANENT;
    }

    // 用带 HTTP 状态码的那一层具体错误文案去判定状态码归类，拿不到就用外层文案兜底
    private static ModelFailureKind classifyHttpStatus(RuntimeException error, int status, String fallbackMessage) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && HTTP_STATUS.matcher(cause.getMessage()).find()) {
                return ModelFailureSignals.statusKind(status, cause.getMessage());
            }
        }
        return ModelFailureSignals.statusKind(status, fallbackMessage);
    }
}
