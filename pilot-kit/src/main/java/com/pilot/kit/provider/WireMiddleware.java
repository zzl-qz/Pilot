package com.pilot.kit.provider;

import java.util.function.LongConsumer;

/**
 * 统一 Provider 调用链中间件接口（P3）：按固定顺序组装 budget -> retry -> cache -> metrics。
 */
@FunctionalInterface
public interface WireMiddleware {
    @FunctionalInterface
    interface Next {
        WireResponse proceed(WireRequest request, WireResponse.DeltaSink sink);
    }

    WireResponse intercept(WireRequest request, WireResponse.DeltaSink sink, Next next);

    /** 默认重试中间件：对 429 / 408 / 5xx 按有限次数退避重试，避免业务层重复写重试循环。 */
    static WireMiddleware retry(int maxAttempts, LongConsumer sleeper) {
        int attempts = Math.max(1, maxAttempts);
        return (request, sink, next) -> {
            WireAdapter.WireHttpException last = null;
            for (int attempt = 1; attempt <= attempts; attempt++) {
                try {
                    return next.proceed(request, sink);
                } catch (WireAdapter.WireHttpException e) {
                    last = e;
                    if (!e.retryable() || attempt >= attempts) {
                        throw e;
                    }
                    long delay = e.retryAfterMs() >= 0 ? e.retryAfterMs() : 200L * attempt;
                    if (sleeper != null && delay > 0) {
                        sleeper.accept(delay);
                    }
                }
            }
            throw last;
        };
    }
}
