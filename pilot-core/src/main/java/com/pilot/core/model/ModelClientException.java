package com.pilot.core.model;

import com.pilot.kit.wire.ApiStatus;

/**
 * 模型调用失败异常（网络、HTTP 状态、响应结构或工具参数解析）：
 * 附带结构化失败分类供上层重试决策，分类为空时退回文本判定以兼容简化实现
 */
@ApiStatus(value = 502, fallback = "上游模型服务请求失败")
public class ModelClientException extends RuntimeException {

    private final ModelFailureKind kind; // 结构化失败分类（null 表示未显式分类）
    private final int statusCode; // HTTP 状态码（非 HTTP 错误时为 0）
    private final long retryAfterMs; // 服务端 Retry-After 退避毫秒数（未提供时为 -1）

    public ModelClientException(String message) {
        this(null, message, null);
    }

    public ModelClientException(String message, Throwable cause) {
        this(null, message, cause);
    }

    public ModelClientException(ModelFailureKind kind, String message) {
        this(kind, message, null);
    }

    public ModelClientException(ModelFailureKind kind, String message, Throwable cause) {
        this(kind, 0, -1L, message, cause);
    }

    // 没拿到有效的 HTTP 状态码就记作 0，保留服务建议的等待时间供重试时使用
    private ModelClientException(ModelFailureKind kind, int statusCode, long retryAfterMs, String message,
            Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.statusCode = Math.max(0, statusCode);
        this.retryAfterMs = retryAfterMs;
    }

    /**
     * 构造带 HTTP 状态码与服务端 Retry-After 毫秒提示的结构化模型异常
     */
    public static ModelClientException httpError(ModelFailureKind kind, int statusCode, long retryAfterMs,
            String message) {
        return new ModelClientException(kind, statusCode, retryAfterMs, message, null);
    }

    public ModelFailureKind kind() {
        return kind;
    }

    public int statusCode() {
        return statusCode;
    }

    public long retryAfterMs() {
        return retryAfterMs;
    }
}
