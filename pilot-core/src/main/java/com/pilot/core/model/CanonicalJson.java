package com.pilot.core.model;

/**
 * 确定性 JSON 结构整理门面：仅排序对象键而不改变数组、消息与工具结果顺序，统一委托给 pilot-kit 实现
 */
public final class CanonicalJson {

    private CanonicalJson() {
    }

    public static Object ordered(Object value) {
        return com.pilot.kit.wire.CanonicalJson.ordered(value);
    }
}
