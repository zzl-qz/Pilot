package com.pilot.kit.wire;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明领域异常对应的 HTTP 状态码与空消息兜底文案。
 *
 * <p>放在 {@code pilot-kit} 保持零框架依赖，使 {@code pilot-core} 与 {@code pilot-server}
 * 的领域异常都能原地声明语义状态码，由全局异常处理器统一转成标准 JSON 响应，避免各控制器重复
 * {@code try/catch -> ResponseStatusException} 样板。
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ApiStatus {
    /** HTTP 状态码（例如 400、404、409、413、502）。 */
    int value();

    /** 异常自身消息为空白时的兜底文案；留空则使用状态短语。 */
    String fallback() default "";
}
