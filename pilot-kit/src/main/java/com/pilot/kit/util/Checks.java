package com.pilot.kit.util;

import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 统一断言与前置条件护卫工具：收敛高频 {@code if (...) { throw new ...; }} 样板代码。
 *
 * <p>设计约束：
 * <ul>
 *   <li>通过 {@link Supplier} 延迟构造异常与动态文案，条件满足时不触发对象分配与栈追踪捕获（{@code fillInStackTrace}）；</li>
 *   <li>泛型 {@code <E extends Throwable>} 同时支持受检异常（如 {@code IOException}）与非受检异常；</li>
 *   <li>正向断言（{@link #that}、{@link #arg}、{@link #state}）在条件为 {@code false} 时抛出；
 *       反向拒绝（{@link #rejectIf}）在条件为 {@code true} 时抛出，避免复杂否定条件的双重取反。</li>
 * </ul>
 */
public final class Checks {
    private Checks() {
    }

    /** 正向通用断言：当 {@code condition} 为 {@code false} 时延迟创建并抛出指定异常。 */
    public static <E extends Throwable> void that(boolean condition, Supplier<E> error) throws E {
        if (!condition) {
            throw supply(error);
        }
    }

    /** 反向通用护卫：当 {@code invalid} 为 {@code true} 时延迟创建并抛出指定异常（适用于黑名单/拒绝条件）。 */
    public static <E extends Throwable> void rejectIf(boolean invalid, Supplier<E> error) throws E {
        if (invalid) {
            throw supply(error);
        }
    }

    /** 校验参数前置条件；不满足时抛出 {@link IllegalArgumentException}。 */
    public static void arg(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    /** 校验参数前置条件（延迟拼装错误文案）；不满足时抛出 {@link IllegalArgumentException}。 */
    public static void arg(boolean condition, Supplier<String> message) {
        if (!condition) {
            throw new IllegalArgumentException(supplyMessage(message));
        }
    }

    /** 校验对象/流程状态不变量；不满足时抛出 {@link IllegalStateException}。 */
    public static void state(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    /** 校验对象/流程状态不变量（延迟拼装错误文案）；不满足时抛出 {@link IllegalStateException}。 */
    public static void state(boolean condition, Supplier<String> message) {
        if (!condition) {
            throw new IllegalStateException(supplyMessage(message));
        }
    }

    /** 校验非空并返回原值；为 {@code null} 时抛出 {@link IllegalArgumentException}。 */
    public static <T> T notNull(T value, String message) {
        if (value == null) {
            throw new IllegalArgumentException(message);
        }
        return value;
    }

    /** 校验非空并返回原值；为 {@code null} 时延迟抛出自定义异常。 */
    public static <T, E extends Throwable> T notNull(T value, Supplier<E> error) throws E {
        if (value == null) {
            throw supply(error);
        }
        return value;
    }

    /** 校验非空白并返回 {@link String#strip()} 结果；为 {@code null} 或全空白时抛出 {@link IllegalArgumentException}。 */
    public static String notBlank(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return value.strip();
    }

    /** 校验非空白并返回 {@link String#strip()} 结果；为 {@code null} 或全空白时延迟抛出自定义异常。 */
    public static <E extends Throwable> String notBlank(String value, Supplier<E> error) throws E {
        if (value == null || value.isBlank()) {
            throw supply(error);
        }
        return value.strip();
    }

    /** 校验目标已找到并返回原值；为 {@code null} 时抛出 {@link NoSuchElementException}。 */
    public static <T> T found(T value, String message) {
        if (value == null) {
            throw new NoSuchElementException(nonBlankOrDefault(message, "请求的资源不存在"));
        }
        return value;
    }

    /** 校验目标已找到并解包返回；为空或 {@code null} 时抛出 {@link NoSuchElementException}。 */
    public static <T> T found(Optional<T> value, String message) {
        if (value == null || value.isEmpty()) {
            throw new NoSuchElementException(nonBlankOrDefault(message, "请求的资源不存在"));
        }
        return value.get();
    }

    /** 校验整数位于闭区间 {@code [min, max]} 内并返回原值；越界时抛出 {@link IllegalArgumentException}。 */
    public static int inRange(int value, int min, int max, String message) {
        if (min > max) {
            throw new IllegalArgumentException("min must not exceed max");
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(message);
        }
        return value;
    }

    /** 校验长整数位于闭区间 {@code [min, max]} 内并返回原值；越界时抛出 {@link IllegalArgumentException}。 */
    public static long inRange(long value, long min, long max, String message) {
        if (min > max) {
            throw new IllegalArgumentException("min must not exceed max");
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(message);
        }
        return value;
    }

    private static <E extends Throwable> E supply(Supplier<E> error) {
        E thrown = Objects.requireNonNull(error, "error supplier must not be null").get();
        if (thrown == null) {
            throw new IllegalStateException("error supplier returned null");
        }
        return thrown;
    }

    private static String supplyMessage(Supplier<String> message) {
        return message == null ? "" : message.get();
    }

    private static String nonBlankOrDefault(String message, String fallback) {
        return message == null || message.isBlank() ? fallback : message;
    }
}
