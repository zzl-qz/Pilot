package com.pilot.core.model;

/**
 * 模型调用失败的分类，决定上层要不要继续重试。
 *
 * <p>客户端负责在抛出异常时给出分类，重试策略只按分类决策，不再靠消息文本猜：
 * 连不上或连接中途断开可在预算内重连，鉴权、权限、模型不支持这类错误重试多少次都一样。
 */
public enum ModelFailureKind {
    /** 用户取消或线程被打断：不是模型的问题，立刻结束，不再发请求。 */
    INTERRUPTED(false),
    /** 连不上或连接中途断开（超时、连接重置、DNS、断网）：在重试预算内恢复。 */
    NETWORK(true),
    /** 响应缺少协议结束信息；不提交半截回复或执行工具，由上层在重试预算内恢复。 */
    INCOMPLETE(true),
    /** 连上了但服务端暂时性故障（408/429/5xx）：在重试预算内指数退避。 */
    TRANSIENT(true),
    /**
     * 模型返回的工具调用参数不是合法 JSON：属于偶发采样畸变，由上层走有界的纠偏重发
     * （{@code handleMalformedToolCall}）。
     *
     * <p>这里标成不可重试，是因为重试预算分支只认 {@link #retryable()}：标成可重试会被当成普通
     * 网络故障去退避、切备用端点甚至熔断，反而永远走不到纠偏分支。
     */
    MALFORMED_TOOL_CALL(false),
    /**
     * 服务端明确拒绝「输入太长」。普通重试不会变好，要先收缩历史再发，而且最多试两次。
     */
    CONTEXT_OVERFLOW(false),
    /** 请求里附带的图片损坏、截断或格式不匹配；剥离问题图片后可在当前轮次自愈重试。 */
    INVALID_IMAGE(false),
    /** 鉴权、权限、余额或额度耗尽、模型不支持、请求非法、响应结构非法：重试不会变好，立刻失败。 */
    PERMANENT(false);

    private final boolean retryable;

    ModelFailureKind(boolean retryable) {
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }
}
