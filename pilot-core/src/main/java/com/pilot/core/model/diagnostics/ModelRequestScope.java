package com.pilot.core.model.diagnostics;

import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 仅在当前调用栈传递用途、缓存分组、按轮推理力度与调试追踪上下文，退出恢复，线程池之间不隐式继承
 */
public final class ModelRequestScope {

    /**
     * 当前调用栈的模型请求作用域快照
     */
    @Getter
    @EqualsAndHashCode
    public static class State {
        private final String purpose; // 请求用途（如 main、compaction、subagent）
        private final String cacheGroup; // 提示词缓存分组标识
        private final boolean toolsDisabled; // 是否禁用全部工具调用
        private final String sessionId; // 关联会话标识
        private final String runId; // 关联运行标识
        private final String reasoningEffort; // 本轮推理力度档位
        private final Predicate<String> nativeToolAllowed; // 允许启用的原生工具判定

        public State(String purpose, String cacheGroup, boolean toolsDisabled, String sessionId, String runId,
                String reasoningEffort, Predicate<String> nativeToolAllowed) {
            this.purpose = purpose;
            this.cacheGroup = cacheGroup;
            this.toolsDisabled = toolsDisabled;
            this.sessionId = sessionId;
            this.runId = runId;
            this.reasoningEffort = reasoningEffort;
            this.nativeToolAllowed = nativeToolAllowed;
        }

        // 调用方没单独指定某个内置工具能不能用时，这一层不再按工具名过滤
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

        public String purpose() {
            return purpose;
        }

        public String cacheGroup() {
            return cacheGroup;
        }

        public boolean toolsDisabled() {
            return toolsDisabled;
        }

        public String sessionId() {
            return sessionId;
        }

        public String runId() {
            return runId;
        }

        public String reasoningEffort() {
            return reasoningEffort;
        }

        public Predicate<String> nativeToolAllowed() {
            return nativeToolAllowed;
        }
    }

    @Getter
    private static class ExecutionTuning {
        private static final ExecutionTuning DEFAULT = new ExecutionTuning("", 1.0); // 默认阶段与超时倍率

        private final String phase; // 模型路由阶段标识
        private final double timeoutScale; // 超时自适应放宽倍率

        private ExecutionTuning(String phase, double timeoutScale) {
            this.phase = phase;
            this.timeoutScale = timeoutScale;
        }
    }

    private static final ThreadLocal<State> CURRENT = new ThreadLocal<>(); // 当前线程模型请求作用域
    private static final ThreadLocal<ExecutionTuning> TUNING = new ThreadLocal<>(); // 当前线程阶段与超时调优参数

    private ModelRequestScope() {
    }

    /**
     * 获取当前调用栈的作用域状态，未绑定时返回空默认状态
     */
    public static State current() {
        State value = CURRENT.get();
        return value == null ? new State("", "", false, "", "", "") : value;
    }

    /**
     * 当前调用栈的模型路由阶段（如 PLANNING / EXECUTION / REPLAN / VERIFY），未设置时为空字符串
     */
    public static String currentPhase() {
        ExecutionTuning value = TUNING.get();
        return value == null ? "" : value.getPhase();
    }

    /**
     * 当前调用栈的超时自适应放宽倍率（默认 1.0）
     */
    public static double currentTimeoutScale() {
        ExecutionTuning value = TUNING.get();
        return value == null ? 1.0 : value.getTimeoutScale();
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

    /**
     * 为当前请求注入模型路由阶段（如 PLANNING / EXECUTION / REPLAN / VERIFY），供内层记账遥测读取
     */
    public static <T> T withPhase(String phase, Supplier<T> call) {
        ExecutionTuning previous = TUNING.get();
        ExecutionTuning base = previous == null ? ExecutionTuning.DEFAULT : previous;
        TUNING.set(new ExecutionTuning(inherit(phase, base.getPhase()), base.getTimeoutScale()));
        try {
            return call.get();
        } finally {
            restoreTuning(previous);
        }
    }

    /**
     * 为超时重试注入单次自适应超时放宽倍率（上限由底层客户端封顶至总超时）
     */
    public static <T> T withTimeoutScale(double scale, Supplier<T> call) {
        ExecutionTuning previous = TUNING.get();
        ExecutionTuning base = previous == null ? ExecutionTuning.DEFAULT : previous;
        double safe = Double.isFinite(scale) && scale > 1.0 ? scale : base.getTimeoutScale();
        TUNING.set(new ExecutionTuning(base.getPhase(), safe));
        try {
            return call.get();
        } finally {
            restoreTuning(previous);
        }
    }

    // 退出 withPhase / withTimeoutScale 时还原外层调优参数，最外层时 remove 防止线程复用泄漏
    private static void restoreTuning(ExecutionTuning previous) {
        if (previous == null) {
            TUNING.remove();
        } else {
            TUNING.set(previous);
        }
    }

    /**
     * 将本轮作用域中的推理力度映射到 OpenAI 支持的档位，未指定或非法时回落到客户端默认值
     */
    public static String resolveOpenAiEffort(String scopedEffort, String fallbackEffort, Set<String> validEfforts) {
        // 1. 先把客户端默认档位做一次归一（统一把 max 映成 OpenAI 的 xhigh）并校验是否受模型支持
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

        // 2. 本轮显式要求 off/none 直接关闭推理；其余档位合法就采用，非法回退默认值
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

    /**
     * 在当前线程叠加新的作用域状态执行回调，退出时恢复原有状态
     */
    public static <T> T within(State request, Supplier<T> call) {
        // 叠加内层作用域：未指定的字段沿用外层值，禁用工具取并集、原生工具许可取交集（只收紧不放宽）
        State previous = CURRENT.get();
        State base = current();
        CURRENT.set(new State(inherit(request.getPurpose(), base.getPurpose()),
                inherit(request.getCacheGroup(), base.getCacheGroup()),
                request.isToolsDisabled() || base.isToolsDisabled(),
                inherit(request.getSessionId(), base.getSessionId()),
                inherit(request.getRunId(), base.getRunId()),
                inherit(request.getReasoningEffort(), base.getReasoningEffort()).strip(),
                base.getNativeToolAllowed().and(request.getNativeToolAllowed())));

        // 执行回调并在 finally 精确还原或清理 ThreadLocal，避免污染池化线程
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
