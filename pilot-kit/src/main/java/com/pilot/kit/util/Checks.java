package com.pilot.kit.util;

import java.util.function.Supplier;

/**
 * 全仓统一断言校验工具
 */
public final class Checks {

    private Checks() {
    }

    /**
     * 条件不成立时抛出 IllegalArgumentException
     */
    public static void isTrue(boolean condition, String message) {
        isTrue(condition, () -> new IllegalArgumentException(message));
    }

    /**
     * 条件不成立时抛出调用方指定的异常
     */
    public static <E extends Throwable> void isTrue(boolean condition, Supplier<E> error) throws E {
        if (!condition) {
            throw error.get();
        }
    }

    /**
     * 值为 null 时抛出 IllegalArgumentException，否则原样返回
     */
    public static <T> T isNotNull(T value, String message) {
        return isNotNull(value, () -> new IllegalArgumentException(message));
    }

    /**
     * 值为 null 时抛出调用方指定的异常，否则原样返回
     */
    public static <T, E extends Throwable> T isNotNull(T value, Supplier<E> error) throws E {
        if (value == null) {
            throw error.get();
        }
        return value;
    }

    /**
     * 字符串为空或全空白时抛出 IllegalArgumentException，否则返回去首尾空白后的值
     */
    public static String isNotBlank(String value, String message) {
        return isNotBlank(value, () -> new IllegalArgumentException(message));
    }

    /**
     * 字符串为空或全空白时抛出调用方指定的异常，否则返回去首尾空白后的值
     */
    public static <E extends Throwable> String isNotBlank(String value, Supplier<E> error) throws E {
        if (value == null || value.isBlank()) {
            throw error.get();
        }
        return value.strip();
    }
}
