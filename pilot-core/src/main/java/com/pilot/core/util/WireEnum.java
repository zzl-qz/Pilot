package com.pilot.core.util;

import java.util.Optional;

/**
 * 落盘与接口协议中以字符串表示的枚举契约
 * <p>
 * 枚举名即协议值，改名等于改协议；记录字段保留原始字符串，未知旧值照常透传而不抛异常。
 */
public interface WireEnum {

    /**
     * 枚举名，即协议字符串值
     */
    String name();

    /**
     * 与协议字符串精确比较；null 与未知值均返回 false
     */
    default boolean is(String value) {
        return name().equals(value);
    }

    /**
     * 判断协议字符串是否命中候选枚举之一
     */
    static boolean in(String value, WireEnum... candidates) {
        for (WireEnum candidate : candidates) {
            if (candidate.is(value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 将协议字符串解析为枚举项；null 与未知值返回空 Optional
     */
    static <E extends Enum<E> & WireEnum> Optional<E> parse(Class<E> type, String value) {
        for (E candidate : type.getEnumConstants()) {
            if (candidate.is(value)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }
}
