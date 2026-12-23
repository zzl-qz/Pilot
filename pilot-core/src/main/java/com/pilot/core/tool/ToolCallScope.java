package com.pilot.core.tool;

import com.pilot.kit.util.Copies;
import lombok.Getter;

/**
 * 当前工具调用线程上下文：保存调用编号与是否经用户本次明确审批，仅对执行线程可见
 */
public final class ToolCallScope {

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>(); // 当前执行线程的调用作用域

    private ToolCallScope() {
    }

    /**
     * 单次工具调用的作用域快照
     */
    @Getter
    private static class Scope {
        private final String callId; // 本次工具调用编号
        private final boolean userApproved; // 本次是否经用户显式批准

        Scope(String callId, boolean userApproved) {
            this.callId = callId;
            this.userApproved = userApproved;
        }
    }

    public static void bind(String callId) {
        bind(callId, false);
    }

    /**
     * 绑定当前工具调用编号及本次审批标记；仅限本次执行周期有效，结束时必须调用 {@link #clear()}
     */
    public static void bind(String callId, boolean userApproved) {
        CURRENT.set(new Scope(callId, userApproved));
    }

    public static void clear() {
        CURRENT.remove();
    }

    public static String callId() {
        Scope scope = CURRENT.get();
        return scope == null ? "" : Copies.text(scope.getCallId());
    }

    /**
     * 本次工具调用是否刚经过用户明确批准（单次有效，不可继承到后续调用）
     */
    public static boolean userApproved() {
        Scope scope = CURRENT.get();
        return scope != null && scope.isUserApproved();
    }
}
