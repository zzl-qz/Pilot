package com.pilot.core.model.diagnostics;

import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** 仅在当前调用栈传递用途、缓存分组、按轮推理力度与调试追踪上下文，退出恢复，线程池之间不隐式继承。 */
public final class ModelRequestScope {
    public record State(String purpose, String cacheGroup, boolean toolsDisabled, String sessionId, String runId,
        String reasoningEffort, Predicate<String> nativeToolAllowed) {
        public State(String purpose, String cacheGroup, boolean toolsDisabled, String sessionId, String runId,
            String reasoningEffort) {
            this(purpose, cacheGroup, toolsDisabled, sessionId, runId, reasoningEffort, name -> true);
        }

        public State(String purpose, String cacheGroup, boolean toolsDisabled) {
            this(purpose, cacheGroup, toolsDisabled, "", "", "");
        }

        public State(String purpose, String cacheGroup, boolean toolsDisabled, String sessionId, String runId) {
            this(purpose, cacheGroup, toolsDisabled, sessionId, runId, "");
        }
    }

    private record ExecutionTuning(String phase, double timeoutScale) {
        static final ExecutionTuning DEFAULT = new ExecutionTuning("", 1.0);
    }

    private static final ThreadLocal<State> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<ExecutionTuning> TUNING = new ThreadLocal<>();

    private ModelRequestScope() {
    }

    public static State current() {
        State value = CURRENT.get();
        return value == null ? new State("", "", false, "", "", "") : value;
    }

    /** 当前调用栈的模型路由阶段（如 PLANNING / EXECUTION / REPLAN / VERIFY），未设置时为空字符串。 */
    public static String currentPhase() {
        ExecutionTuning value = TUNING.get();
        return value == null ? "" : value.phase();
    }

    /** 当前调用栈的超时自适应放宽倍率（默认 1.0）。 */
    public static double currentTimeoutScale() {
        ExecutionTuning value = TUNING.get();
        return value == null ? 1.0 : value.timeoutScale();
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

    /** 为当前请求注入模型路由阶段（如 PLANNING / EXECUTION / REPLAN / VERIFY），供内层记账遥测读取。 */
    public static <T> T withPhase(String phase, Supplier<T> call) {
        ExecutionTuning previous = TUNING.get();
        ExecutionTuning base = previous == null ? ExecutionTuning.DEFAULT : previous;
        TUNING.set(new ExecutionTuning(inherit(phase, base.phase()), base.timeoutScale()));
        try {
            return call.get();
        } finally {
            restoreTuning(previous);
        }
    }

    /** 为超时重试注入单次自适应超时放宽倍率（上限由底层客户端封顶至总超时）。 */
    public static <T> T withTimeoutScale(double scale, Supplier<T> call) {
        ExecutionTuning previous = TUNING.get();
        ExecutionTuning base = previous == null ? ExecutionTuning.DEFAULT : previous;
        double safe = Double.isFinite(scale) && scale > 1.0 ? scale : base.timeoutScale();
        TUNING.set(new ExecutionTuning(base.phase(), safe));
        try {
            return call.get();
        } finally {
            restoreTuning(previous);
        }
    }

    private static void restoreTuning(ExecutionTuning previous) {
        if (previous == null) {
            TUNING.remove();
        } else {
            TUNING.set(previous);
        }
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
        return within(new State(purpose, group, toolsDisabled, sessionId, runId, reasoningEffort), call);
    }

    public static <T> T within(State request, Supplier<T> call) {
        State previous = CURRENT.get();
        State base = current();
        CURRENT.set(new State(inherit(request.purpose(), base.purpose()),
            inherit(request.cacheGroup(), base.cacheGroup()), request.toolsDisabled() || base.toolsDisabled(),
            inherit(request.sessionId(), base.sessionId()), inherit(request.runId(), base.runId()),
            inherit(request.reasoningEffort(), base.reasoningEffort()).strip(),
            base.nativeToolAllowed().and(request.nativeToolAllowed())));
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

    private static String inherit(String requested, String fallback) {
        return requested == null || requested.isBlank() ? fallback : requested;
    }
}
