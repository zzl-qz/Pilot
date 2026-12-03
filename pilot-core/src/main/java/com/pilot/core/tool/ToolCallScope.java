package com.pilot.core.tool;

/** 当前工具调用上下文（调用编号与是否经用户本次明确审批）。只在执行该调用的线程上可见。 */
public final class ToolCallScope {
    private record Scope(String callId, boolean userApproved) {
    }

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    private ToolCallScope() {
    }

    public static void bind(String callId) {
        bind(callId, false);
    }

    /** 绑定当前工具调用编号及本次是否经用户显式审批通过；仅限本次执行周期有效，结束时必须 {@link #clear()}。 */
    public static void bind(String callId, boolean userApproved) {
        CURRENT.set(new Scope(callId, userApproved));
    }

    public static void clear() {
        CURRENT.remove();
    }

    public static String callId() {
        Scope scope = CURRENT.get();
        return scope == null || scope.callId() == null ? "" : scope.callId();
    }

    /** 本次工具调用是否刚经过用户明确点击批准（单次有效，不可继承到后续调用）。 */
    public static boolean userApproved() {
        Scope scope = CURRENT.get();
        return scope != null && scope.userApproved();
    }
}
