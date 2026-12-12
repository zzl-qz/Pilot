package com.pilot.core.model.diagnostics;

import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

/** 仅在当前调用栈传递用途、缓存分组、按轮推理力度与调试追踪上下文，退出恢复，线程池之间不隐式继承。 */
public final class ModelRequestScope {
    public record State(String purpose, String cacheGroup, boolean toolsDisabled, String sessionId, String runId,
        String reasoningEffort) {
        public State(String purpose, String cacheGroup, boolean toolsDisabled) {
            this(purpose, cacheGroup, toolsDisabled, "", "", "");
        }

        public State(String purpose, String cacheGroup, boolean toolsDisabled, String sessionId, String runId) {
            this(purpose, cacheGroup, toolsDisabled, sessionId, runId, "");
        }
    }

    private static final ThreadLocal<State> CURRENT = new ThreadLocal<>();

    private ModelRequestScope() {
    }

    public static State current() {
        State value = CURRENT.get();
        return value == null ? new State("", "", false, "", "", "") : value;
    }

    public static <T> T within(String purpose, String group, boolean toolsDisabled, Supplier<T> call) {
        return within(purpose, group, toolsDisabled, null, null, null, call);
    }

    public static <T> T within(String purpose, String group, boolean toolsDisabled, String sessionId, String runId,
        Supplier<T> call) {
        return within(purpose, group, toolsDisabled, sessionId, runId, null, call);
    }

    public static <T> T withReasoningEffort(String effort, Supplier<T> call) {
        return within(null, null, false, null, null, effort, call);
    }

    /** 将本轮作用域中的推理力度映射到 OpenAI 支持的档位，未指定或非法时回落到客户端默认值。 */
    public static String resolveOpenAiEffort(String scopedEffort, String fallbackEffort, Set<String> validEfforts) {
        String fallback = fallbackEffort == null ? "" : fallbackEffort.strip().toLowerCase(Locale.ROOT);
        if ("max".equals(fallback)) {
            fallback = "xhigh";
        }
        if (validEfforts == null || !validEfforts.contains(fallback)) {
            fallback = "";
        }
        if (scopedEffort == null || scopedEffort.isBlank()) {
            return fallback;
        }
        String normalized = scopedEffort.strip().toLowerCase(Locale.ROOT);
        if ("off".equals(normalized) || "none".equals(normalized)) {
            return "";
        }
        String mapped = "max".equals(normalized) ? "xhigh" : normalized;
        return validEfforts.contains(mapped) ? mapped : fallback;
    }

    public static <T> T within(String purpose, String group, boolean toolsDisabled, String sessionId, String runId,
        String reasoningEffort, Supplier<T> call) {
        State previous = CURRENT.get();
        State base = current();
        String effectiveEffort =
            reasoningEffort == null || reasoningEffort.isBlank() ? base.reasoningEffort() : reasoningEffort.strip();
        CURRENT.set(new State(purpose == null || purpose.isBlank() ? base.purpose() : purpose,
            group == null || group.isBlank() ? base.cacheGroup() : group, toolsDisabled || base.toolsDisabled(),
            sessionId == null || sessionId.isBlank() ? base.sessionId() : sessionId,
            runId == null || runId.isBlank() ? base.runId() : runId, effectiveEffort));
        try {
            return call.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
