package com.pilot.kit.util;

import java.util.function.Supplier;

/** 只保留三个核心校验；异常类型、错误码、消息全部由调用方决定。 */
public final class Checks {
    private Checks() {
    }

    /** condition 为 false 时，抛出调用方给的异常。 */
    public static <E extends Throwable> void isTrue(boolean condition, Supplier<E> error) throws E {
        if (!condition) {
            throw error.get();
        }
    }

    /** value 为 null 时，抛出调用方给的异常；否则原样返回。 */
    public static <T, E extends Throwable> T isNotNull(T value, Supplier<E> error) throws E {
        if (value == null) {
            throw error.get();
        }
        return value;
    }

    /** value 为 null 或全空白时，抛出调用方给的异常；否则返回 strip 后的值。 */
    public static <E extends Throwable> String isNotBlank(String value, Supplier<E> error) throws E {
        if (value == null || value.isBlank()) {
            throw error.get();
        }
        return value.strip();
    }
}
