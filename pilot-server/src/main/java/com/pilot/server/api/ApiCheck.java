package com.pilot.server.api;

import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ResponseStatusException;

/**
 * HTTP 控制器层断言工具：收敛重复的 {@code if (...) { throw new ResponseStatusException(...); }}，
 * 保留既有状态码与异常类型（兼容直接调用控制器的单元测试与 {@link GlobalApiExceptionHandler}）。
 *
 * <p>极性约定：
 * <ul>
 *   <li>正向断言（条件为 {@code false} 时抛异常）：{@link #require}、{@link #arg}、{@link #state}、
 *       {@link #body}、{@link #notNull}、{@link #notBlank}、{@link #found}；</li>
 *   <li>反向拒绝（条件为 {@code true} 时抛异常）：{@link #rejectIf}、{@link #badRequestIf}、
 *       {@link #conflictIf}、{@link #notFoundIf}。</li>
 * </ul>
 */
public final class ApiCheck {
    private ApiCheck() {
    }

    /** 通用正向断言：条件不成立时抛出指定状态码的 {@link ResponseStatusException}。 */
    public static void require(boolean condition, HttpStatusCode status, String reason) {
        if (!condition) {
            throw new ResponseStatusException(status, reason);
        }
    }

    /** 通用正向断言（延迟拼装文案）：条件不成立时抛出指定状态码的 {@link ResponseStatusException}。 */
    public static void require(boolean condition, HttpStatusCode status, Supplier<String> reason) {
        if (!condition) {
            throw new ResponseStatusException(status, supply(reason));
        }
    }

    /** 通用反向拒绝：条件成立时抛出指定状态码的 {@link ResponseStatusException}。 */
    public static void rejectIf(boolean invalid, HttpStatusCode status, String reason) {
        if (invalid) {
            throw new ResponseStatusException(status, reason);
        }
    }

    /** 通用反向拒绝（延迟拼装文案）：条件成立时抛出指定状态码的 {@link ResponseStatusException}。 */
    public static void rejectIf(boolean invalid, HttpStatusCode status, Supplier<String> reason) {
        if (invalid) {
            throw new ResponseStatusException(status, supply(reason));
        }
    }

    /** 参数前置条件：不成立时抛 400 Bad Request。 */
    public static void arg(boolean valid, String reason) {
        require(valid, HttpStatus.BAD_REQUEST, reason);
    }

    /** 参数前置条件（延迟拼装文案）：不成立时抛 400 Bad Request。 */
    public static void arg(boolean valid, Supplier<String> reason) {
        require(valid, HttpStatus.BAD_REQUEST, reason);
    }

    /** 状态前置条件：不成立时抛 409 Conflict。 */
    public static void state(boolean valid, String reason) {
        require(valid, HttpStatus.CONFLICT, reason);
    }

    /** 状态前置条件（延迟拼装文案）：不成立时抛 409 Conflict。 */
    public static void state(boolean valid, Supplier<String> reason) {
        require(valid, HttpStatus.CONFLICT, reason);
    }

    /** 反向参数拒绝：条件成立时抛 400 Bad Request。 */
    public static void badRequestIf(boolean invalid, String reason) {
        rejectIf(invalid, HttpStatus.BAD_REQUEST, reason);
    }

    /** 反向参数拒绝（延迟拼装文案）：条件成立时抛 400 Bad Request。 */
    public static void badRequestIf(boolean invalid, Supplier<String> reason) {
        rejectIf(invalid, HttpStatus.BAD_REQUEST, reason);
    }

    /** 反向冲突拒绝：条件成立时抛 409 Conflict。 */
    public static void conflictIf(boolean conflict, String reason) {
        rejectIf(conflict, HttpStatus.CONFLICT, reason);
    }

    /** 反向冲突拒绝（延迟拼装文案）：条件成立时抛 409 Conflict。 */
    public static void conflictIf(boolean conflict, Supplier<String> reason) {
        rejectIf(conflict, HttpStatus.CONFLICT, reason);
    }

    /** 反向缺失拒绝：条件成立时抛 404 Not Found。 */
    public static void notFoundIf(boolean missing, String reason) {
        rejectIf(missing, HttpStatus.NOT_FOUND, reason);
    }

    /** 反向缺失拒绝（延迟拼装文案）：条件成立时抛 404 Not Found。 */
    public static void notFoundIf(boolean missing, Supplier<String> reason) {
        rejectIf(missing, HttpStatus.NOT_FOUND, reason);
    }

    /** 校验请求体非空并返回原值；为空时抛 400 Bad Request。 */
    public static <T> T body(T request) {
        return notNull(request, HttpStatus.BAD_REQUEST, "请求体不能为空");
    }

    /** 校验对象非空并返回原值；为空时抛出指定状态码的 {@link ResponseStatusException}。 */
    public static <T> T notNull(T value, HttpStatusCode status, String reason) {
        if (value == null) {
            throw new ResponseStatusException(status, reason);
        }
        return value;
    }

    /** 校验对象非空并返回原值（延迟拼装文案）；为空时抛出指定状态码的 {@link ResponseStatusException}。 */
    public static <T> T notNull(T value, HttpStatusCode status, Supplier<String> reason) {
        if (value == null) {
            throw new ResponseStatusException(status, supply(reason));
        }
        return value;
    }

    /** 校验非空白并返回 {@link String#strip()} 结果；为空或全空白时抛 400 Bad Request。 */
    public static String notBlank(String value, String reason) {
        if (value == null || value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
        }
        return value.strip();
    }

    /** 校验资源存在并返回原值；为 {@code null} 时抛 404 Not Found。 */
    public static <T> T found(T value, String reason) {
        return notNull(value, HttpStatus.NOT_FOUND, reason);
    }

    /** 校验资源存在并返回原值（延迟拼装文案）；为 {@code null} 时抛 404 Not Found。 */
    public static <T> T found(T value, Supplier<String> reason) {
        return notNull(value, HttpStatus.NOT_FOUND, reason);
    }

    /** 校验资源存在并解包；为空或 {@code null} 时抛 404 Not Found。 */
    public static <T> T found(Optional<T> value, String reason) {
        if (value == null || value.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, reason);
        }
        return value.get();
    }

    /** 校验资源存在并解包（延迟拼装文案）；为空或 {@code null} 时抛 404 Not Found。 */
    public static <T> T found(Optional<T> value, Supplier<String> reason) {
        if (value == null || value.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, supply(reason));
        }
        return value.get();
    }

    private static String supply(Supplier<String> reason) {
        return reason == null ? "" : reason.get();
    }
}
