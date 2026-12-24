package com.pilot.kit.provider;

import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireResponse;

/**
 * 模型调用链中间件接口：允许在真正发请求前后插队做重试、记日志、控预算等通用逻辑
 */
@FunctionalInterface
public interface WireMiddleware {

    /** 代表调用链的下一跳（可能是下一个中间件，也可能是最终发 HTTP 的端点） */
    @FunctionalInterface
    interface Next {
        WireResponse proceed(WireRequest request, WireDeltaSink sink);
    }

    /** 重试退避时的睡眠回调，单独抽出来方便单元测试替换成假睡眠 */
    @FunctionalInterface
    interface BackoffSleeper {
        void sleep(long delayMillis);
    }

    WireResponse intercept(WireRequest request, WireDeltaSink sink, Next next);

    /**
     * 内置重试中间件：遇到 429 / 408 / 5xx 临时错误时，按最多 maxAttempts 次退避重发
     */
    static WireMiddleware retry(int maxAttempts, BackoffSleeper sleeper) {
        int attempts = Math.max(1, maxAttempts);
        return (request, sink, next) -> executeWithRetry(request, sink, next, attempts, sleeper);
    }

    /**
     * 循环最多尝试 attempts 次，碰到可重试 HTTP 异常就按退避策略等一会再重来
     */
    private static WireResponse executeWithRetry(WireRequest request, WireDeltaSink sink, Next next,
                                                 int attempts, BackoffSleeper sleeper) {
        WireAdapter.WireHttpException lastError = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                return next.proceed(request, sink);
            } catch (WireAdapter.WireHttpException e) {
                lastError = e;
                handleRetryFailure(e, attempt, attempts, sleeper);
            }
        }
        throw lastError;
    }

    /**
     * 不可重试或次数已耗尽时直接抛出原异常；否则优先按上游 Retry-After 等待，没有就按 200ms * 次数线性退避
     */
    private static void handleRetryFailure(WireAdapter.WireHttpException e, int attempt, int attempts,
                                           BackoffSleeper sleeper) {
        if (!e.isRetryable() || attempt >= attempts) throw e;
        if (sleeper == null) return;
        long delay = e.getRetryAfterMs() >= 0 ? e.getRetryAfterMs() : 200L * attempt;
        if (delay > 0) sleeper.sleep(delay);
    }
}
