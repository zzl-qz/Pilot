package com.pilot.core.model;

/**
 * 模型调用失败分类：决定上层是否重试、如何恢复，避免重试策略靠错误消息文本猜测
 */
public enum ModelFailureKind {

    INTERRUPTED(false), // 用户取消或线程被打断，立刻结束不再重发
    NETWORK(true), // 连接失败或中途断开（超时、连接重置、DNS、断网），预算内重连
    INCOMPLETE(true), // 响应缺少协议结束标记，不提交半截回复或工具调用，预算内恢复
    TRANSIENT(true), // 服务端暂时性故障（408/429/5xx），预算内指数退避重试
    MALFORMED_TOOL_CALL(true), // 模型返回的工具调用参数非合法 JSON，由上层有界纠偏重试
    CONTEXT_OVERFLOW(false), // 服务端明确拒绝输入超窗，需先收缩历史再发
    INVALID_IMAGE(false), // 附带图片损坏、截断或纯文本模型不支持，剥离问题图片后自愈重试
    PERMANENT(false); // 鉴权、权限、额度耗尽、模型不支持、请求或响应结构非法，立刻失败

    private final boolean retryable; // 是否允许按常规重试预算直接重试

    ModelFailureKind(boolean retryable) {
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }
}
