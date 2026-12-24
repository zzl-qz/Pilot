package com.pilot.kit.provider;

import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireResponse;

/**
 * 统一 Provider 调用链中间件接口（按需串联预算、重试、脱敏、度量等横切能力）
 */
@FunctionalInterface
public interface WireMiddleware {

    @FunctionalInterface
    interface Next {
        WireResponse proceed(WireRequest request, WireDeltaSink sink);
    }

    @FunctionalInterface
    interface BackoffSleeper {
        void sleep(long delayMillis);
    }

    WireResponse intercept(WireRequest request, WireDeltaSink sink, Next next);

    /**
     * 默认重试中间件：对 429 / 408 / 5xx 错误按有限次数退避重试
     */
    static WireMiddleware retry(int maxAttempts, BackoffSleeper sleeper) {
        int attempts = Math.max(1, maxAttempts);
        return (request, sink, next) -> executeWithRetry(request, sink, next, attempts, sleeper);
    }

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

    private static void handleRetryFailure(WireAdapter.WireHttpException e, int attempt, int attempts,
                                           BackoffSleeper sleeper) {
        if (!e.isRetryable() || attempt >= attempts) throw e;
        if (sleeper == null) return;
        long delay = e.getRetryAfterMs() >= 0 ? e.getRetryAfterMs() : 200L * attempt;
        if (delay > 0) sleeper.sleep(delay);
    }
}
