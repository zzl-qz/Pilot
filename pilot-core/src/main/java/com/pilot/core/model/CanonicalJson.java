package com.pilot.core.model;

/** 只排序对象键，绝不改变数组、消息和工具结果的语义顺序；统一委托给 {@code pilot-kit} 实现。 */
public final class CanonicalJson {
    private CanonicalJson() {
    }

    public static Object ordered(Object value) {
        return com.pilot.kit.wire.CanonicalJson.ordered(value);
    }
}
